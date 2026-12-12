package io.testforge.security.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.testforge.security.audit.SecurityAuditProfile.Engine;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** The bridge against recorded Trivy output (0.77.0 and 0.76.1 print the same shape): no Docker, no Trivy, every report imported. */
class TrivyAuditBridgeTest {
    /** Trimmed from a real `trivy fs` run on a planted repository; the secret is masked by Trivy. */
    private static final String REPOSITORY =
            """
            {"SchemaVersion":2,"Trivy":{"Version":"0.76.1"},"ArtifactName":"/scan",
             "ArtifactType":"filesystem","Results":[
              {"Target":"requirements.txt","Class":"lang-pkgs","Type":"pip","Vulnerabilities":[
                {"VulnerabilityID":"CVE-2019-14234","PkgName":"Django","InstalledVersion":"2.2.0",
                 "FixedVersion":"1.11.23, 2.1.11, 2.2.4","Severity":"CRITICAL","CweIDs":["CWE-89"]},
                {"VulnerabilityID":"CVE-2023-32681","PkgName":"requests","InstalledVersion":"2.19.0",
                 "FixedVersion":"2.31.0","Severity":"MEDIUM","CweIDs":["CWE-200"]}]},
              {"Target":"Dockerfile","Class":"config","Type":"dockerfile",
               "MisconfSummary":{"Successes":25,"Failures":2},"Misconfigurations":[
                {"ID":"DS-0002","Title":"Image user should not be 'root'","Severity":"HIGH","Status":"FAIL"},
                {"ID":"DS-0026","Title":"No HEALTHCHECK defined","Severity":"LOW","Status":"FAIL"}]},
              {"Target":"deploy.sh","Class":"secret","Secrets":[
                {"RuleID":"github-pat","Category":"GitHub","Severity":"CRITICAL","StartLine":1,
                 "Match":"export GITHUB_TOKEN=****************************************"}]}]}
            """;

    private static final String EOSL_IMAGE =
            """
            {"SchemaVersion":2,"Trivy":{"Version":"0.76.1"},"ArtifactName":"/scan/image.tar",
             "ArtifactType":"container_image",
             "Metadata":{"OS":{"Family":"alpine","Name":"3.10.9","EOSL":true}},"Results":[
              {"Target":"/scan/image.tar (alpine 3.10.9)","Class":"os-pkgs","Type":"alpine",
               "Vulnerabilities":[{"VulnerabilityID":"CVE-2021-36159","PkgName":"apk-tools",
                 "InstalledVersion":"2.10.6-r0","Severity":"CRITICAL","CweIDs":["CWE-125"]}]}]}
            """;

    private static final Instant NOW = Instant.parse("2026-12-11T20:00:00Z");
    private static final String IMAGE =
            "ghcr.io/aquasecurity/trivy@sha256:"
                    + "790fd66d1697395d8693d1acaa1ea702406a20f109b6fc7bac8db623eca6c06c";
    private static final String ALPINE =
            "docker.io/library/alpine@sha256:451eee8bedcb2f029756dc3e9d73bab0e7943c1ac55cff3a4861c52a0fdd3e98";

    @TempDir Path dir;
    private Path docker;
    private Path cache;
    private Path repository;
    private final List<List<String>> calls = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        dir = dir.toRealPath();
        docker = Files.createFile(dir.resolve("docker"));
        docker.toFile().setExecutable(true);
        cache = Files.createDirectories(dir.resolve("cache/db")).getParent();
        Files.writeString(cache.resolve("db/trivy.db"), "db");
        database("2026-12-11T13:30:51Z");
        repository = Files.createDirectories(dir.resolve("repo"));
        Files.createDirectories(dir.resolve("work"));
    }

    private void database(String updatedAt) throws Exception {
        Files.writeString(
                cache.resolve("db/metadata.json"),
                "{\"Version\":2,\"UpdatedAt\":\"" + updatedAt + "\"}");
    }

    private String job(String kind, String location) {
        return """
                {"kind":"%s","location":"%s","docker":"%s","image":"%s","version":"0.76.1",
                 "cacheDir":"%s","workDir":"%s","maxDatabaseAgeHours":48,
                 "failOn":["critical","high"],"timeBudgetSeconds":120}
                """
                .formatted(kind, location, docker, IMAGE, cache, dir.resolve("work"));
    }

    /** Runs the bridge; {@code answer} decides each command's result. */
    private Run run(String job, Function<List<String>, TrivyAuditBridge.Result> answer) {
        var out = new ByteArrayOutputStream();
        int exit =
                TrivyAuditBridge.run(
                        new ByteArrayInputStream(job.getBytes(StandardCharsets.UTF_8)),
                        out,
                        (command, timeout) -> {
                            calls.add(command);
                            return answer.apply(command);
                        },
                        Clock.fixed(NOW, ZoneOffset.UTC));
        return new Run(exit, out.toString(StandardCharsets.UTF_8));
    }

    private record Run(int exit, String stdout) {
        JsonNode imported() throws Exception {
            var evidence =
                    new SecurityAuditImports(new SecurityAuditResultsProperties(null, null, null))
                            .normalizedReport(
                                    "service",
                                    Engine.TRIVY,
                                    "0.76.1",
                                    stdout.getBytes(StandardCharsets.UTF_8),
                                    Map.of(TrivyAuditBridge.TARGET, TrivyAuditBridge.TARGET));
            assertThat(evidence.failure()).as("the executor accepts the report").isNull();
            return new ObjectMapper().readTree(stdout);
        }
    }

    private static TrivyAuditBridge.Result scanWith(String json, List<String> command) {
        if (command.contains("run"))
            return new TrivyAuditBridge.Result(0, json.getBytes(StandardCharsets.UTF_8));
        return new TrivyAuditBridge.Result(0, new byte[0]);
    }

    private static List<String> rows(JsonNode report) {
        var rows = new ArrayList<String>();
        report.path("coverage")
                .forEach(r -> rows.add(r.path("check").asText() + " " + r.path("status").asText()));
        return rows;
    }

    private static List<String> findings(JsonNode report) {
        var ids = new ArrayList<String>();
        report.path("findings").forEach(f -> ids.add(f.path("id").asText()));
        return ids;
    }

    private List<String> trivyRun() {
        return calls.stream().filter(c -> c.contains("run")).findFirst().orElseThrow();
    }

    @Test
    void aRepositoryScanBecomesFindingsWithoutPathsOrSecretText() throws Exception {
        Run run = run(job("REPOSITORY", repository.toString()), c -> scanWith(REPOSITORY, c));

        assertThat(run.exit()).isZero();
        JsonNode report = run.imported();
        assertThat(findings(report))
                .containsExactly(
                        "trivy-cve-2019-14234-django artifact",
                        "trivy-secret-github-pat artifact",
                        "trivy-config-ds-0002 artifact",
                        "trivy-cve-2023-32681-requests artifact",
                        "trivy-config-ds-0026 artifact");
        assertThat(report.path("findings").get(0).path("owasp").asText()).isEqualTo("CWE-89");
        assertThat(rows(report))
                .containsExactly(
                        "trivy-vuln measured", "trivy-misconfig measured", "trivy-secret measured");
        assertThat(report.path("complete").asBoolean()).isTrue();
        assertThat(report.path("healthy").asBoolean()).as("critical findings and a secret").isFalse();
        assertThat(report.path("newCounts").path("critical").asInt()).isEqualTo(2);
        assertThat(run.stdout())
                .doesNotContain("requirements.txt", "deploy.sh", "GITHUB_TOKEN", "****", dir.toString());
        // isolated: no network, no pull, nothing writable, the container removed whatever happened
        assertThat(trivyRun())
                .contains("--network", "none", "--pull", "never", "--read-only", "--skip-db-update")
                .contains("vuln,misconfig,secret", IMAGE, "fs", "/scan")
                .contains("type=bind,source=" + repository + ",target=/scan,readonly");
        assertThat(calls.getLast()).containsSequence("rm", "-f");
        assertThat(calls).noneMatch(c -> c.contains("pull"));
    }

    @Test
    void aStaleDatabaseLeavesVulnerabilitiesUnmeasuredAndIsNotUsed() throws Exception {
        database("2026-12-01T00:00:00Z");
        Run run =
                run(
                        job("REPOSITORY", repository.toString()),
                        c ->
                                scanWith(
                                        """
                                        {"SchemaVersion":2,"Trivy":{"Version":"0.76.1"},"Results":[]}
                                        """,
                                        c));

        JsonNode report = run.imported();
        assertThat(trivyRun()).contains("misconfig,secret").doesNotContain("vuln,misconfig,secret");
        assertThat(rows(report))
                .containsExactly(
                        "trivy-vuln not_measured",
                        "trivy-misconfig not_applicable",
                        "trivy-secret measured");
        assertThat(report.path("complete").asBoolean()).isFalse();
        assertThat(report.path("healthy").asBoolean()).isFalse();
    }

    @Test
    void anEmptyRepositoryIsCompleteAndHealthyOnlyForWhatItHolds() throws Exception {
        JsonNode report =
                run(
                                job("REPOSITORY", repository.toString()),
                                c ->
                                        scanWith(
                                                """
                                                {"SchemaVersion":2,"Trivy":{"Version":"0.76.1"}}
                                                """,
                                                c))
                        .imported();

        assertThat(rows(report))
                .containsExactly(
                        "trivy-vuln not_applicable",
                        "trivy-misconfig not_applicable",
                        "trivy-secret measured");
        assertThat(report.path("complete").asBoolean()).isTrue();
        assertThat(report.path("healthy").asBoolean()).isTrue();
    }

    @Test
    void anImageMissingLocallyIsNeverPulledAndNotMeasured() throws Exception {
        Run run =
                run(
                        job("IMAGE", ALPINE),
                        c ->
                                new TrivyAuditBridge.Result(
                                        c.contains("inspect") ? 1 : 0, new byte[0]));

        JsonNode report = run.imported();
        assertThat(calls).hasSize(1);
        assertThat(calls.getFirst()).containsSequence("image", "inspect");
        assertThat(rows(report))
                .containsExactly("trivy-vuln not_measured", "trivy-secret not_measured");
        assertThat(report.path("measured").asBoolean()).isFalse();
    }

    @Test
    void anEndOfLifeImageIsScannedFromItsExportButItsVulnerabilitiesAreIncomplete()
            throws Exception {
        JsonNode report = run(job("IMAGE", ALPINE), c -> scanWith(EOSL_IMAGE, c)).imported();

        assertThat(calls.get(1)).containsSequence("save", "-o").contains(ALPINE);
        assertThat(trivyRun())
                .contains("image", "--input", "/scan/image.tar", "vuln,secret")
                .contains("type=bind,source=" + dir.resolve("work") + ",target=/scan,readonly");
        assertThat(findings(report)).containsExactly("trivy-cve-2021-36159-apk-tools artifact");
        assertThat(rows(report)).containsExactly("trivy-vuln not_measured", "trivy-secret measured");
        assertThat(report.path("complete").asBoolean()).isFalse();
    }

    @Test
    void aFailedTimedOutOrForeignScanIsNeverAPass() throws Exception {
        for (TrivyAuditBridge.Result outcome :
                List.of(
                        new TrivyAuditBridge.Result(-1, new byte[0]),
                        new TrivyAuditBridge.Result(1, new byte[0]),
                        new TrivyAuditBridge.Result(0, "not json".getBytes(StandardCharsets.UTF_8)),
                        new TrivyAuditBridge.Result(
                                0,
                                REPOSITORY
                                        .replace("0.76.1", "0.50.0")
                                        .getBytes(StandardCharsets.UTF_8)))) {
            calls.clear();
            Run run =
                    run(
                            job("REPOSITORY", repository.toString()),
                            c ->
                                    c.contains("run")
                                            ? outcome
                                            : new TrivyAuditBridge.Result(0, new byte[0]));
            JsonNode report = run.imported();
            assertThat(run.exit()).isZero();
            assertThat(findings(report)).isEmpty();
            assertThat(rows(report)).allMatch(r -> r.endsWith(" not_measured"));
            assertThat(report.path("healthy").asBoolean()).isFalse();
            assertThat(calls.getLast()).containsSequence("rm", "-f");
        }
    }

    @Test
    void invalidJobsExitTwoAndPrintNothing() {
        String good = job("REPOSITORY", repository.toString());
        for (String job :
                List.of(
                        "not json",
                        "{}",
                        good.replace("\"REPOSITORY\"", "\"URL\""),
                        good.replace(IMAGE, "aquasec/trivy:latest"),
                        good.replace("\"0.76.1\"", "\"latest\""),
                        good.replace("[\"critical\",\"high\"]", "[\"severe\"]"),
                        good.replace(":48", ":0"),
                        good.replace(repository.toString(), "relative/repo"),
                        good.replace("\"timeBudgetSeconds\"", "\"extra\":1,\"timeBudgetSeconds\""))) {
            calls.clear();
            Run run = run(job, c -> new TrivyAuditBridge.Result(0, new byte[0]));
            assertThat(run.exit()).as(job).isEqualTo(2);
            assertThat(run.stdout()).isEmpty();
            assertThat(calls).isEmpty();
        }
    }

    @Test
    void checksStayWithinTheReportAlphabetAndTheSameAdvisoryIsOneFinding() throws Exception {
        String longName = "trivy-GHSA-xxxx-" + "very-long-package-name-".repeat(6);
        String check = TrivyAuditBridge.check(longName);
        assertThat(check).hasSizeLessThanOrEqualTo(96).matches("[a-z][a-z0-9-]{0,95}");
        assertThat(TrivyAuditBridge.check(longName)).isEqualTo(check);
        assertThat(TrivyAuditBridge.check(longName + "x")).isNotEqualTo(check);

        String twice =
                """
                {"SchemaVersion":2,"Trivy":{"Version":"0.76.1"},"Results":[
                 {"Class":"lang-pkgs","Vulnerabilities":[{"VulnerabilityID":"CVE-1","PkgName":"a",
                   "Severity":"LOW"}]},
                 {"Class":"lang-pkgs","Vulnerabilities":[{"VulnerabilityID":"CVE-1","PkgName":"a",
                   "Severity":"HIGH"}]}]}
                """;
        JsonNode report =
                run(job("REPOSITORY", repository.toString()), c -> scanWith(twice, c)).imported();
        assertThat(findings(report)).containsExactly("trivy-cve-1-a artifact");
        assertThat(report.path("findings").get(0).path("severity").asText()).isEqualTo("high");
    }
}
