package io.testforge.example;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.testforge.security.audit.NmapAuditAdapter;
import io.testforge.security.audit.SecurityAuditExecution;
import io.testforge.security.audit.SecurityAuditExecutor;
import io.testforge.security.audit.SecurityAuditProfile.Engine;
import io.testforge.security.audit.SecurityAuditProfiles;
import io.testforge.security.audit.TestForgeSecurityAuditAutoConfiguration;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.File;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Stage 6b acceptance: the real native Nmap at the pinned release, started by the audit executor
 * through {@link NmapAuditAdapter}, against owned loopback ports. One listener is declared exposed, a
 * second is not, a third port has nothing listening; a separate asset names its host by DNS and must
 * be refused rather than resolved.
 *
 * <p>The Nmap executable comes from {@code -PnmapExecutable}, else the usual install locations.
 */
@Tag("nmap")
class SecurityAuditNmapIT {
    private static final String VERSION = "7.993";
    private static final String LOOPBACK = "127.0.0.1";

    @TempDir Path temp;

    @Test
    void theRealNmapReportsDeclaredAndUndeclaredExposureAndRefusesANamedHost() throws Exception {
        Path dir = temp.toRealPath();
        InetAddress loopback = InetAddress.getByName(LOOPBACK);
        try (var declared = new ServerSocket(0, 50, loopback);
                var undeclared = new ServerSocket(0, 50, loopback)) {
            int closed;
            try (var socket = new ServerSocket(0, 50, loopback)) {
                closed = socket.getLocalPort();
            }
            int open = declared.getLocalPort(), stray = undeclared.getLocalPort();
            var profile =
                    SecurityAuditProfiles.parse(
                            """
                            {"id":"nmap-acceptance","environment":"LOCAL",
                             "allowedHosts":["%s","localhost"],
                             "assets":[
                              {"id":"loopback","layer":"NETWORK","kind":"HOST","location":"%s",
                               "ports":[%d,%d,%d]},
                              {"id":"named","layer":"NETWORK","kind":"HOST","location":"localhost",
                               "ports":[%d]}],
                             "engines":[{"engine":"NMAP","enabled":true,"version":"%s"}],
                             "budget":{"maxRequests":100,"timeoutSeconds":300,"maxConcurrent":1}}
                            """
                                    .formatted(
                                            LOOPBACK, LOOPBACK, open, stray, closed, open, VERSION));
            var adapter =
                    new NmapAuditAdapter(
                            Path.of(System.getProperty("java.home"), "bin", "java").toRealPath(),
                            Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                                    .map(p -> Path.of(p).toAbsolutePath())
                                    .toList(),
                            nmap(),
                            VERSION,
                            Set.of(open),
                            60);
            new ApplicationContextRunner()
                    .withConfiguration(
                            AutoConfigurations.of(TestForgeSecurityAuditAutoConfiguration.class))
                    .withBean("nmapAdapter", NmapAuditAdapter.class, () -> adapter)
                    .withPropertyValues(
                            "forge.security-audit.enabled=true",
                            "forge.security-audit.execution.enabled=true",
                            "forge.security-audit.timeout-seconds=300",
                            "forge.security-audit.execution.work-dir=" + dir.resolve("work"),
                            "forge.security-audit.results.output-dir=" + dir.resolve("reports"))
                    .run(
                            c -> {
                                assertThat(c).hasNotFailed();
                                SecurityAuditExecution receipt =
                                        c.getBean(SecurityAuditExecutor.class).run(profile);
                                JsonNode report = new ObjectMapper().valueToTree(receipt);
                                Path evidence = Path.of("build/security-audit-nmap-it.json");
                                Files.createDirectories(evidence.getParent());
                                Files.writeString(evidence, report.toPrettyString());
                                assertThat(receipt.attempts())
                                        .allSatisfy(
                                                a -> {
                                                    assertThat(a.engine()).isEqualTo(Engine.NMAP);
                                                    assertThat(a.cleanupComplete()).isTrue();
                                                });
                                Map<String, JsonNode> jobs = new LinkedHashMap<>();
                                report.path("assessment").path("jobs").forEach(job -> {
                                    if (job.path("engine").asText().equals("NMAP"))
                                        jobs.put(job.path("asset").asText(), job);
                                });
                                JsonNode scanned = jobs.get("loopback");
                                assertThat(scanned.path("status").asText()).isEqualTo("MEASURED");
                                assertThat(coverage(scanned))
                                        .containsExactlyInAnyOrder(
                                                "nmap-tcp-" + open + " host measured",
                                                "nmap-tcp-" + stray + " host measured",
                                                "nmap-tcp-" + closed + " host measured");
                                assertThat(findings(scanned))
                                        .containsExactlyInAnyOrder(
                                                "nmap-open-tcp-" + open + " info",
                                                "nmap-open-tcp-" + stray + " medium");
                                // a DNS name is refused, never resolved and scanned
                                JsonNode named = jobs.get("named");
                                assertThat(named.path("status").asText()).isNotEqualTo("MEASURED");
                                assertThat(findings(named)).isEmpty();
                                assertThat(receipt.assessment().complete()).isFalse();
                                assertThat(report.toString())
                                        .as("Nmap's command line and paths stay out")
                                        .doesNotContain(
                                                "--unprivileged",
                                                "syn-ack",
                                                "conn-refused",
                                                nmap().toString(),
                                                dir.toString());
                            });
        }
    }

    private static List<String> findings(JsonNode job) {
        var ids = new ArrayList<String>();
        job.path("security")
                .path("findings")
                .forEach(f -> ids.add(f.path("check").asText() + " " + f.path("severity").asText()));
        return ids;
    }

    private static List<String> coverage(JsonNode job) {
        var rows = new ArrayList<String>();
        job.path("security")
                .path("coverage")
                .forEach(
                        r ->
                                rows.add(
                                        r.path("check").asText()
                                                + " "
                                                + r.path("target").asText()
                                                + " "
                                                + r.path("status").asText()));
        return rows;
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
