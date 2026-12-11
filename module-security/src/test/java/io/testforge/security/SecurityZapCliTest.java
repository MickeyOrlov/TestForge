package io.testforge.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** The process bridge module-security-audit starts for ZAP: one job in, one security v1 report out. */
class SecurityZapCliTest {
    @TempDir Path dir;
    HttpServer server;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                e -> {
                    int status = e.getRequestURI().getPath().equals("/items") ? 200 : 404;
                    e.sendResponseHeaders(status, -1);
                    e.close();
                });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private String job(Map<String, Object> overrides) throws Exception {
        Path openApi = dir.resolve("openapi.json");
        Files.writeString(
                openApi,
                """
                {"openapi":"3.0.3","info":{"title":"bridge fixture","version":"1"},
                 "paths":{"/items":{"get":{"responses":{"200":{"description":"items"}}}},
                          "/gone":{"get":{"responses":{"200":{"description":"gone"}}}}}}
                """);
        var job =
                new java.util.LinkedHashMap<String, Object>(
                        Map.of(
                                "target", "http://127.0.0.1:" + server.getAddress().getPort(),
                                "allowedHost", "127.0.0.1",
                                "openApi", openApi.toString(),
                                "docker", "/bin/sh",
                                "maxRequests", 50,
                                "maxRequestsPerSecond", 10,
                                "timeBudgetSeconds", 30));
        job.putAll(overrides);
        job.values().removeIf(v -> v == null);
        return new ObjectMapper().writeValueAsString(job);
    }

    /** Stands in for the container: visits both operations through the scoped gateway, no alerts. */
    private static final ZapEngine VISITS_BOTH =
            (privateDirectory, properties) -> {
                try {
                    String base = SecurityActiveTest.scannerBase(privateDirectory);
                    SecurityActiveTest.send(base, "GET", "/items");
                    SecurityActiveTest.send(base, "GET", "/gone");
                    return new ZapEngine.Result(
                            true, new ObjectMapper().valueToTree(Map.of("site", List.of())));
                } catch (Exception e) {
                    return new ZapEngine.Result(false, null);
                }
            };

    private int run(String input, ByteArrayOutputStream out, ZapEngine engine) {
        return SecurityZapCli.run(
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                out,
                dir,
                docker -> engine);
    }

    @Test
    void printsOnlyTheSecurityReportWithAnOperationThatNeverAnsweredLeftUnmeasured() throws Exception {
        var out = new ByteArrayOutputStream();
        assertThat(run(job(Map.of()), out, VISITS_BOTH)).isZero();
        JsonNode report = new ObjectMapper().readTree(out.toByteArray());
        assertThat(report.path("formatVersion").intValue()).isEqualTo(1);
        assertThat(report.path("complete").booleanValue()).isFalse();
        assertThat(report.path("coverage").toString())
                .contains("\"target\":\"GET /items\"", "\"status\":\"measured\"")
                .contains("\"target\":\"GET /gone\"", "\"status\":\"not_measured\"");
        assertThat(out.toString(StandardCharsets.UTF_8)).doesNotContain("127.0.0.1", dir.toString());
    }

    @Test
    void aScannerThatFailsIsAnIncompleteReportNotAnEmptyClean() throws Exception {
        var out = new ByteArrayOutputStream();
        assertThat(run(job(Map.of()), out, (d, p) -> new ZapEngine.Result(false, null))).isZero();
        JsonNode report = new ObjectMapper().readTree(out.toByteArray());
        assertThat(report.path("complete").booleanValue()).isFalse();
        assertThat(report.path("healthy").booleanValue()).isFalse();
    }

    @Test
    void invalidJobsPrintNothing() throws Exception {
        Map<String, Object> missing = new java.util.HashMap<>();
        missing.put("docker", null);
        for (String input :
                List.of(
                        "not json",
                        job(missing),
                        job(Map.of("extra", 1)),
                        job(Map.of("openApi", "relative.json")),
                        job(Map.of("allowedHost", "example.org")),
                        job(Map.of("maxRequestsPerSecond", 500)),
                        "{\"target\":\"" + "x".repeat(SecurityZapCli.MAX_INPUT) + "\"}")) {
            var out = new ByteArrayOutputStream();
            assertThat(run(input, out, VISITS_BOTH))
                    .as(input.length() > 80 ? "oversized" : input)
                    .isEqualTo(2);
            assertThat(out.size()).isZero();
        }
    }
}
