package io.testforge.security;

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
import java.util.concurrent.atomic.AtomicReference;

/** The process bridge module-security-audit starts for testssl.sh: one job in, one security v1 report out. */
class SecurityTestsslCliTest {
    private static final String TARGET = "https://tls.testforge.test:18443";

    @TempDir Path dir;

    private static JsonNode recorded() throws Exception {
        try (var in =
                SecurityTestsslCliTest.class.getResourceAsStream(
                        "/testssl/testssl-3.2.5-self-signed.json")) {
            return new ObjectMapper().readTree(in);
        }
    }

    private static String job(Map<String, Object> overrides) throws Exception {
        var job =
                new LinkedHashMap<String, Object>(
                        Map.of(
                                "target", TARGET,
                                "docker", "/bin/sh",
                                "hostAliases", List.of("tls.testforge.test"),
                                "timeBudgetSeconds", 600));
        job.putAll(overrides);
        job.values().removeIf(v -> v == null);
        return new ObjectMapper().writeValueAsString(job);
    }

    private int run(String input, ByteArrayOutputStream out, TestsslEngine engine) {
        return SecurityTestsslCli.run(
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                out,
                dir,
                docker -> engine);
    }

    @Test
    void runsTheReviewedAssessmentAndPrintsOnlyIdentifiers() throws Exception {
        var seen = new AtomicReference<String>();
        var scratch = new AtomicReference<Path>();
        var settings = new AtomicReference<SecurityTransportProperties.Testssl>();
        JsonNode recorded = recorded();
        TestsslEngine engine =
                (privateDirectory, hostPort, p) -> {
                    seen.set(hostPort);
                    scratch.set(privateDirectory);
                    settings.set(p);
                    return new TestsslEngine.Result(recorded, TestsslEngine.Phase.READY, 0);
                };
        var out = new ByteArrayOutputStream();
        assertThat(run(job(Map.of()), out, engine)).isZero();
        assertThat(seen.get()).isEqualTo("tls.testforge.test:18443");
        assertThat(settings.get().image()).isEqualTo(SecurityTransportProperties.Testssl.IMAGE);
        assertThat(settings.get().hostAliases()).containsExactly("tls.testforge.test");
        assertThat(settings.get().timeBudget().toSeconds()).isEqualTo(600);
        assertThat(scratch.get()).as("raw testssl.sh output is deleted").doesNotExist();

        JsonNode report = new ObjectMapper().readTree(out.toByteArray());
        assertThat(report.path("formatVersion").intValue()).isEqualTo(1);
        assertThat(report.path("complete").booleanValue()).isTrue();
        var findings = new ArrayList<String>();
        report.path("findings")
                .forEach(
                        f -> {
                            assertThat(f.path("target").asText()).isEqualTo(TARGET);
                            findings.add(f.path("check").asText() + " " + f.path("severity").asText());
                        });
        assertThat(findings)
                .contains(
                        "testssl-cert-chain-of-trust critical",
                        "testssl-cipherlist-obsoleted low",
                        "testssl-lucky13 low");
        assertThat(findings).allMatch(f -> f.matches("[a-z][a-z0-9-]{0,95} [a-z]+"));
        assertThat(report.path("coverage").toString())
                .contains("\"check\":\"tls-testssl\"", "\"status\":\"measured\"");
        assertThat(out.toString(StandardCharsets.UTF_8))
                .as("observed values stay out")
                .doesNotContain("192.168.65.254", "self signed", "ECDHE-RSA", dir.toString());
    }

    @Test
    void aRunThatDidNotCompleteIsAnIncompleteReportNotAnEmptyClean() throws Exception {
        for (TestsslEngine engine :
                List.<TestsslEngine>of(
                        (d, h, p) -> new TestsslEngine.Result(null, TestsslEngine.Phase.TIMEOUT, -1),
                        (d, h, p) -> {
                            throw new IllegalStateException("docker vanished");
                        })) {
            var out = new ByteArrayOutputStream();
            Path work = Files.createTempDirectory(dir, "run");
            assertThat(
                            SecurityTestsslCli.run(
                                    new ByteArrayInputStream(
                                            job(Map.of()).getBytes(StandardCharsets.UTF_8)),
                                    out,
                                    work,
                                    docker -> engine))
                    .isZero();
            JsonNode report = new ObjectMapper().readTree(out.toByteArray());
            assertThat(report.path("complete").booleanValue()).isFalse();
            assertThat(report.path("healthy").booleanValue()).isFalse();
            assertThat(report.path("findings")).isEmpty();
            assertThat(report.path("coverage").toString())
                    .contains("\"check\":\"tls-testssl\"", "\"status\":\"not_measured\"");
        }
    }

    @Test
    void invalidJobsPrintNothingAndNeverStartTheEngine() throws Exception {
        Map<String, Object> missing = new HashMap<>();
        missing.put("docker", null);
        TestsslEngine engine =
                (d, h, p) -> {
                    throw new AssertionError("engine started for an invalid job");
                };
        for (String input :
                List.of(
                        "not json",
                        job(missing),
                        job(Map.of("extra", 1)),
                        job(Map.of("docker", "docker")),
                        job(Map.of("target", "http://tls.testforge.test:80")),
                        job(Map.of("target", "https://tls.testforge.test")),
                        job(Map.of("target", "https://tls.testforge.test:443/admin")),
                        job(Map.of("target", "https://user@tls.testforge.test:443")),
                        job(Map.of("target", "https://tls.testforge.test:443?x=1")),
                        job(Map.of("hostAliases", List.of("bad host"))),
                        job(Map.of("hostAliases", "tls.testforge.test")),
                        job(Map.of("timeBudgetSeconds", 7200)),
                        job(Map.of("timeBudgetSeconds", "600")),
                        "{\"target\":\"" + "x".repeat(SecurityTestsslCli.MAX_INPUT) + "\"}")) {
            var out = new ByteArrayOutputStream();
            assertThat(run(input, out, engine))
                    .as(input.length() > 80 ? "oversized" : input)
                    .isEqualTo(2);
            assertThat(out.size()).isZero();
        }
    }
}
