package io.testforge.api.fuzz;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The process bridge module-security-audit starts for Schemathesis: one job in, one security v1 report out. */
class ApiFuzzAuditCliTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** GET /items/{id} fails one check twice and another once; GET /health passes; HEAD /items never ran. */
    private static final String NDJSON =
            """
            {"Initialize": {"schemathesis_version": "4.24.3", "seed": 7}}
            {"ScenarioFinished": {"status": "failure", "phase": "Fuzzing", "recorder": {"label": "GET /items/{id}", "cases": {"a": {"value": {"method": "GET", "path": "/items/secret-token-1"}}}, "checks": {"a": [{"name": "not_a_server_error", "status": "failure", "failure_info": {"failure": {"message": "Server error: Traceback do-not-record"}}}]}}}}
            {"ScenarioFinished": {"status": "failure", "phase": "Coverage", "recorder": {"label": "GET /items/{id}", "cases": {"b": {"value": {"method": "GET", "path": "/items/2"}}}, "checks": {"b": [{"name": "not_a_server_error", "status": "failure", "failure_info": {"failure": {"message": "Server error"}}}, {"name": "response_schema_conformance", "status": "failure", "failure_info": {"failure": {"message": "schema"}}}]}}}}
            {"ScenarioFinished": {"status": "success", "phase": "Fuzzing", "recorder": {"label": "GET /health", "cases": {}, "checks": {}}}}
            {"EngineFinished": {"running_time": 1.5}}
            """;

    @TempDir Path dir;

    private Path work() throws Exception {
        return Files.createDirectories(dir.resolve("work"));
    }

    private String job(Map<String, Object> overrides) throws Exception {
        Path openApi = dir.resolve("openapi.yaml");
        if (!Files.exists(openApi)) Files.writeString(openApi, "openapi: 3.0.3\n");
        var job =
                new LinkedHashMap<String, Object>(
                        Map.of(
                                "target", "http://127.0.0.1:18080/",
                                "openApi", openApi.toString(),
                                "schemathesis", "/bin/sh",
                                "version", "4.24.3",
                                "operations", List.of("GET /items/{id}", "GET /health", "HEAD /items"),
                                "maxExamples", 20,
                                "seed", 7,
                                "timeoutSeconds", 60));
        job.putAll(overrides);
        job.values().removeIf(v -> v == null);
        return MAPPER.writeValueAsString(job);
    }

    private JsonNode run(String input, ApiFuzzRunnerTest.FakeProcessRunner process, int expectedExit)
            throws Exception {
        var out = new ByteArrayOutputStream();
        int exit =
                ApiFuzzAuditCli.run(
                        new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                        out,
                        work(),
                        () -> process);
        assertThat(exit).isEqualTo(expectedExit);
        return expectedExit == 0 ? MAPPER.readTree(out.toByteArray()) : null;
    }

    private static List<String> rows(JsonNode report) {
        var rows = new ArrayList<String>();
        report.path("coverage")
                .forEach(r -> rows.add(r.path("target").asText() + " " + r.path("status").asText()));
        return rows;
    }

    private static List<String> findings(JsonNode report) {
        var ids = new ArrayList<String>();
        report.path("findings")
                .forEach(f -> ids.add(f.path("id").asText() + " " + f.path("severity").asText()));
        return ids;
    }

    @Test
    void findingsPerCheckAndOperationAndCoverageOnlyForOperationsThatRan() throws Exception {
        var process =
                new ApiFuzzRunnerTest.FakeProcessRunner()
                        .withRunResult(new ProcessResult(1, "", "", false))
                        .withNdjson(dir.resolve("work/api-fuzz/audit"), NDJSON);
        JsonNode report = run(job(Map.of()), process, 0);
        assertThat(report.path("formatVersion").intValue()).isEqualTo(1);
        assertThat(rows(report))
                .containsExactlyInAnyOrder(
                        "GET /items/{id} measured", "GET /health measured", "HEAD /items not_measured");
        assertThat(findings(report))
                .containsExactlyInAnyOrder(
                        "schemathesis-not-a-server-error GET /items/{id} low",
                        "schemathesis-response-schema-conformance GET /items/{id} low");
        assertThat(report.path("measured").booleanValue()).isTrue();
        assertThat(report.path("complete").booleanValue()).isFalse();
        assertThat(report.path("healthy").booleanValue()).isFalse();
        assertThat(report.path("newCounts").path("low").intValue()).isEqualTo(2);
        assertThat(report.toString())
                .as("messages, concrete requests, the target and private paths stay out")
                .doesNotContain("do-not-record", "Traceback", "secret-token", "127.0.0.1", dir.toString());
        // the module's own safety policy and the pinned seed reached the command line
        List<String> command = process.executedCommands().getLast();
        assertThat(command).contains("--seed", "7", "-n", "20", "-u", "http://127.0.0.1:18080");
        assertThat(String.join(" ", command)).doesNotContain("POST", "PUT", "DELETE", "PATCH");
        assertThat(Files.readString(dir.resolve("work/api-fuzz/audit/schemathesis.toml")))
                .contains("unexpected-methods = []");
    }

    @Test
    void aCleanRunOverEveryOperationIsCompleteAndHealthy() throws Exception {
        var process =
                new ApiFuzzRunnerTest.FakeProcessRunner()
                        .withNdjson(
                                dir.resolve("work/api-fuzz/audit"),
                                """
                                {"Initialize": {"schemathesis_version": "4.24.3", "seed": 7}}
                                {"ScenarioFinished": {"status": "success", "recorder": {"label": "GET /health", "cases": {}, "checks": {}}}}
                                """);
        JsonNode report = run(job(Map.of("operations", List.of("GET /health"))), process, 0);
        assertThat(rows(report)).containsExactly("GET /health measured");
        assertThat(report.path("findings")).isEmpty();
        assertThat(report.path("complete").booleanValue()).isTrue();
        assertThat(report.path("healthy").booleanValue()).isTrue();
    }

    @Test
    void anythingButACompletedRunOfThePinnedReleaseLeavesEveryOperationUnmeasured() throws Exception {
        var cases = new LinkedHashMap<String, ApiFuzzRunnerTest.FakeProcessRunner>();
        cases.put(
                "another release",
                new ApiFuzzRunnerTest.FakeProcessRunner()
                        .withVersionResult(new ProcessResult(0, "st, version 4.25.0\n", "", false)));
        cases.put(
                "missing CLI",
                new ApiFuzzRunnerTest.FakeProcessRunner()
                        .withVersionException(
                                new ApiFuzzException("missing", new java.io.IOException("none"))));
        cases.put(
                "timed out",
                new ApiFuzzRunnerTest.FakeProcessRunner()
                        .withRunResult(new ProcessResult(-1, "", "", true)));
        cases.put("no report", new ApiFuzzRunnerTest.FakeProcessRunner());
        cases.put(
                "configuration error",
                new ApiFuzzRunnerTest.FakeProcessRunner()
                        .withRunResult(new ProcessResult(2, "", "bad", false)));
        cases.put(
                "undeclared operation",
                new ApiFuzzRunnerTest.FakeProcessRunner()
                        .withRunResult(new ProcessResult(1, "", "", false))
                        .withNdjson(
                                dir.resolve("work/api-fuzz/audit"),
                                NDJSON.replace("GET /items/{id}", "GET /admin")));
        for (var entry : cases.entrySet()) {
            Path work = dir.resolve("work");
            if (Files.exists(work))
                try (var files = Files.walk(work)) {
                    files.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
                }
            JsonNode report = run(job(Map.of()), entry.getValue(), 0);
            assertThat(rows(report))
                    .as(entry.getKey())
                    .containsOnly(
                            "GET /items/{id} not_measured",
                            "GET /health not_measured",
                            "HEAD /items not_measured");
            assertThat(report.path("findings")).as(entry.getKey()).isEmpty();
            assertThat(report.path("measured").booleanValue()).as(entry.getKey()).isFalse();
            assertThat(report.path("healthy").booleanValue()).as(entry.getKey()).isFalse();
        }
    }

    @Test
    void invalidJobsPrintNothingAndRunNothing() throws Exception {
        Map<String, Object> missing = new HashMap<>();
        missing.put("seed", null);
        for (String input :
                List.of(
                        "not json",
                        job(missing),
                        job(Map.of("extra", 1)),
                        job(Map.of("target", "ftp://127.0.0.1")),
                        job(Map.of("target", "http://user:pw@127.0.0.1")),
                        job(Map.of("target", "http://127.0.0.1/?token=x")),
                        job(Map.of("openApi", "relative.yaml")),
                        job(Map.of("openApi", dir.resolve("absent.yaml").toString())),
                        job(Map.of("schemathesis", "st")),
                        job(Map.of("version", "latest")),
                        job(Map.of("operations", List.of())),
                        job(Map.of("operations", List.of("POST /items"))),
                        job(Map.of("operations", List.of("GET /a", "GET /a"))),
                        job(Map.of("maxExamples", 0)),
                        job(Map.of("seed", -1)),
                        job(Map.of("timeoutSeconds", 7200)),
                        "{\"target\":\"" + "x".repeat(ApiFuzzAuditCli.MAX_INPUT) + "\"}")) {
            var process = new ApiFuzzRunnerTest.FakeProcessRunner();
            var out = new ByteArrayOutputStream();
            assertThat(
                            ApiFuzzAuditCli.run(
                                    new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                                    out,
                                    work(),
                                    () -> process))
                    .as(input.length() > 80 ? "oversized" : input)
                    .isEqualTo(2);
            assertThat(out.size()).isZero();
            assertThat(process.executedCommands()).isEmpty();
        }
    }

    @Test
    void checkNamesBecomeAuditChecks() {
        assertThat(ApiFuzzAuditCli.check("not_a_server_error")).isEqualTo("schemathesis-not-a-server-error");
        assertThat(ApiFuzzAuditCli.check("Status-Code-Conformance"))
                .isEqualTo("schemathesis-status-code-conformance");
    }
}
