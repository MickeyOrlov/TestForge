package io.testforge.example;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.testforge.security.audit.NmapAuditAdapter;
import io.testforge.security.audit.NucleiAuditAdapter;
import io.testforge.security.audit.SecurityAuditAdapter;
import io.testforge.security.audit.SecurityAuditDefectDojo;
import io.testforge.security.audit.SecurityAuditExecution;
import io.testforge.security.audit.SecurityAuditExecutor;
import io.testforge.security.audit.SecurityAuditGate;
import io.testforge.security.audit.SecurityAuditHistory;
import io.testforge.security.audit.SecurityAuditProfiles;
import io.testforge.security.audit.TestForgeSecurityAuditAutoConfiguration;
import io.testforge.security.audit.ZapAuditAdapter;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Stage 9 pilot: the audit against two independently configured public systems whose owners invite
 * scanning — Invicti's vulnerable REST API (rest.vulnweb.com: ZAP API scan, Nuclei page checks) and
 * the Nmap project's scanme.nmap.org (Nmap on declared ports). Not part of any build: it reaches the
 * internet and is started only by {@code securityAuditPilot}.
 *
 * <p>The targets are not owned, so nothing is asserted about what they contain. The test asserts the
 * audit's own guarantees — bounded runs that clean up, nothing local leaking into reports, no job read
 * as clean without measurement — and writes each system's report, ledger, gate verdict, DefectDojo
 * export and duration to {@code build/security-audit-pilot/} for the pilot record.
 */
@Tag("pilot")
class SecurityAuditPilotIT {
    private static final String ZAP = "2.17.0";
    private static final String NUCLEI = "3.11.1";
    private static final String NMAP = "7.993";
    /** scanme.nmap.org; the Nmap adapter accepts literal addresses only and never resolves names. */
    private static final String SCANME = "45.33.32.156";

    private static final Path OUT = Path.of("build/security-audit-pilot");

    @TempDir Path temp;

    @Test
    void restVulnwebWithZapAndNuclei() throws Exception {
        Path dir = temp.toRealPath();
        Path openApi = dir.resolve("rest-vulnweb-openapi.json");
        try (var in = getClass().getResourceAsStream("/pilot/rest-vulnweb-openapi.json")) {
            Files.copy(in, openApi);
        }
        var profile =
                """
                {"id":"pilot-rest-vulnweb","environment":"TEST","allowedHosts":["rest.vulnweb.com"],
                 "assets":[
                  {"id":"rest-api","layer":"APPLICATION","kind":"URL",
                   "location":"http://rest.vulnweb.com","openApi":"%s"},
                  {"id":"rest-site","layer":"SERVICES","kind":"URL","location":"http://rest.vulnweb.com"}],
                 "engines":[{"engine":"ZAP","enabled":true,"version":"%s"},
                            {"engine":"NUCLEI","enabled":true,"version":"%s"}],
                 "budget":{"maxRequests":1000,"timeoutSeconds":1500,"maxConcurrent":1}}
                """
                        .formatted(openApi, ZAP, NUCLEI);
        var zap =
                new ZapAuditAdapter(
                        java(),
                        classpath(),
                        docker(),
                        ZAP,
                        Map.of(
                                "GET /basic_authentication/api/comments", "comments",
                                "GET /basic_authentication/api/comments/{comment_id}", "comment",
                                "GET /basic_authentication/api/posts", "posts",
                                "GET /basic_authentication/api/posts/{post_id}", "post",
                                "GET /basic_authentication/api/posts/{post_id}/comments", "post-comments",
                                "GET /basic_authentication/api/users", "users",
                                "GET /basic_authentication/api/users/{username}", "user",
                                "GET /basic_authentication/api/users/{username}/posts", "user-posts"),
                        300,
                        5,
                        600);
        var nuclei =
                new NucleiAuditAdapter(
                        java(), classpath(), docker(), NUCLEI, Map.of("/", "home", "/docs/", "docs"), 20, 2, 180);
        pilot("rest-vulnweb", profile, List.of(zap, nuclei), dir);
    }

    @Test
    void scanmeWithNmap() throws Exception {
        Path dir = temp.toRealPath();
        var profile =
                """
                {"id":"pilot-scanme","environment":"TEST","allowedHosts":["%s"],
                 "assets":[{"id":"scanme","layer":"NETWORK","kind":"HOST","location":"%s",
                            "ports":[22,80,9929,31337]}],
                 "engines":[{"engine":"NMAP","enabled":true,"version":"%s"}],
                 "budget":{"maxRequests":100,"timeoutSeconds":300,"maxConcurrent":1}}
                """
                        .formatted(SCANME, SCANME, NMAP);
        // declared exposure: SSH and the web page; anything else open is undeclared
        var nmap = new NmapAuditAdapter(java(), classpath(), nmap(), NMAP, Set.of(22, 80), 120);
        pilot("scanme", profile, List.of(nmap), dir);
    }

    private void pilot(String system, String json, List<SecurityAuditAdapter> adapters, Path dir)
            throws Exception {
        var profile = SecurityAuditProfiles.parse(json);
        var runner =
                new ApplicationContextRunner()
                        .withConfiguration(
                                AutoConfigurations.of(TestForgeSecurityAuditAutoConfiguration.class));
        for (int i = 0; i < adapters.size(); i++) {
            SecurityAuditAdapter adapter = adapters.get(i);
            @SuppressWarnings("unchecked")
            Class<SecurityAuditAdapter> type = (Class<SecurityAuditAdapter>) adapter.getClass();
            runner = runner.withBean("adapter" + i, type, () -> adapter);
        }
        runner.withPropertyValues(
                        "forge.security-audit.enabled=true",
                        "forge.security-audit.execution.enabled=true",
                        "forge.security-audit.timeout-seconds=1500",
                        "forge.security-audit.execution.work-dir=" + dir.resolve("work"),
                        "forge.security-audit.results.output-dir=" + dir.resolve("reports"))
                .run(
                        c -> {
                            assertThat(c).hasNotFailed();
                            Instant started = Instant.now();
                            SecurityAuditExecution receipt =
                                    c.getBean(SecurityAuditExecutor.class).run(profile);
                            Duration took = Duration.between(started, Instant.now());
                            ObjectMapper mapper = new ObjectMapper();
                            JsonNode report = mapper.valueToTree(receipt);

                            assertThat(receipt.attempts())
                                    .isNotEmpty()
                                    .allSatisfy(a -> assertThat(a.cleanupComplete()).isTrue());
                            assertThat(report.toString())
                                    .as("local paths stay out of the report")
                                    .doesNotContain(dir.toString(), docker().toString());
                            for (JsonNode job : report.path("assessment").path("jobs"))
                                if (job.path("status").asText().equals("MEASURED"))
                                    assertThat(job.path("security").path("coverage"))
                                            .as("a measured job has measured coverage")
                                            .isNotEmpty()
                                            .allSatisfy(
                                                    r -> assertThat(r.path("status").asText())
                                                            .isNotEqualTo("not_measured"));

                            Instant now = Instant.now();
                            LocalDate today = now.atZone(ZoneOffset.UTC).toLocalDate();
                            var ledger =
                                    SecurityAuditHistory.update(
                                            SecurityAuditHistory.Ledger.empty(profile.id()),
                                            receipt.assessment(),
                                            now);
                            var verdict =
                                    new SecurityAuditGate(Set.of("critical", "high", "medium"), false)
                                            .evaluate(
                                                    ledger,
                                                    SecurityAuditGate.Triage.none(),
                                                    receipt.assessment(),
                                                    today);

                            Path out = OUT.resolve(system);
                            Files.createDirectories(out);
                            Files.writeString(out.resolve("report.json"), report.toPrettyString());
                            SecurityAuditHistory.write(ledger, out.toAbsolutePath().resolve("history.json"));
                            Files.writeString(
                                    out.resolve("gate.json"),
                                    mapper.writerWithDefaultPrettyPrinter().writeValueAsString(verdict));
                            Files.writeString(
                                    out.resolve("defectdojo-findings.json"),
                                    SecurityAuditDefectDojo.export(
                                                    ledger, SecurityAuditGate.Triage.none(), today)
                                            .toPrettyString());
                            ObjectNode summary = mapper.createObjectNode();
                            summary.put("system", system);
                            summary.put("durationSeconds", took.toSeconds());
                            summary.put("complete", receipt.assessment().complete());
                            summary.put("healthy", receipt.assessment().healthy());
                            summary.put("gatePassed", verdict.passed());
                            var jobs = summary.putArray("jobs");
                            for (JsonNode job : report.path("assessment").path("jobs")) {
                                if (List.of("NOT_APPLICABLE", "DISABLED")
                                        .contains(job.path("status").asText())) continue;
                                ObjectNode row = jobs.addObject();
                                row.put("asset", job.path("asset").asText());
                                row.put("engine", job.path("engine").asText());
                                row.put("status", job.path("status").asText());
                                row.put("reason", job.path("reason").asText());
                                row.put("findings", job.path("security").path("findings").size());
                                long measured = 0, total = 0;
                                for (JsonNode r : job.path("security").path("coverage")) {
                                    total++;
                                    if (r.path("status").asText().equals("measured")) measured++;
                                }
                                row.put("coverage", measured + "/" + total);
                            }
                            Files.writeString(out.resolve("summary.json"), summary.toPrettyString());
                        });
    }

    private static Path java() throws Exception {
        return Path.of(System.getProperty("java.home"), "bin", "java").toRealPath();
    }

    private static List<Path> classpath() {
        return Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .map(p -> Path.of(p).toAbsolutePath())
                .toList();
    }

    private static Path docker() {
        for (String candidate :
                List.of("/usr/local/bin/docker", "/usr/bin/docker", "/opt/homebrew/bin/docker"))
            if (Files.isExecutable(Path.of(candidate))) return Path.of(candidate);
        throw new IllegalStateException("Docker CLI not found");
    }

    private static Path nmap() {
        String configured = System.getProperty("testforge.nmap");
        if (configured != null && !configured.isBlank()) return Path.of(configured);
        for (String candidate :
                List.of("/opt/homebrew/bin/nmap", "/usr/local/bin/nmap", "/usr/bin/nmap"))
            if (Files.isExecutable(Path.of(candidate))) return Path.of(candidate);
        throw new IllegalStateException("Nmap not found; pass -PnmapExecutable=/absolute/path");
    }
}
