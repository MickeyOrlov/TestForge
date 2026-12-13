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

    private static Map<String, Object> credential(String role, Map<String, Object> credential) {
        var fields = new java.util.LinkedHashMap<String, Object>();
        fields.put("role", role);
        fields.put("credential", credential);
        return fields;
    }

    private static int sendAs(String base, String path, String authorization) throws Exception {
        return java.net.http.HttpClient.newHttpClient()
                .send(
                        java.net.http.HttpRequest.newBuilder(
                                        java.net.URI.create(
                                                base.replace("host.docker.internal", "127.0.0.1")
                                                        + path))
                                .header("Authorization", authorization)
                                .GET()
                                .build(),
                        java.net.http.HttpResponse.BodyHandlers.discarding())
                .statusCode();
    }

    @Test
    void aJobCredentialReachesOnlyTheServiceNeverTheScannerOrTheReport() throws Exception {
        var seen = new java.util.concurrent.CopyOnWriteArrayList<String>();
        server.removeContext("/");
        server.createContext(
                "/",
                e -> {
                    String auth = e.getRequestHeaders().getFirst("Authorization");
                    seen.add(String.valueOf(auth));
                    int status =
                            !"Bearer job-secret-7".equals(auth)
                                    ? 401
                                    : e.getRequestURI().getPath().equals("/items") ? 200 : 404;
                    e.sendResponseHeaders(status, -1);
                    e.close();
                });
        var scannerFiles = new java.util.concurrent.atomic.AtomicBoolean(true);
        // the scanner forges its own Authorization header; the gateway must replace it
        ZapEngine forging =
                (privateDirectory, properties) -> {
                    try (var files = Files.walk(privateDirectory)) {
                        for (Path file : files.filter(Files::isRegularFile).toList())
                            if (Files.readString(file).contains("job-secret-7"))
                                scannerFiles.set(false);
                        String base = SecurityActiveTest.scannerBase(privateDirectory);
                        sendAs(base, "/items", "Bearer forged");
                        sendAs(base, "/gone", "Bearer forged");
                        return new ZapEngine.Result(
                                true, new ObjectMapper().valueToTree(Map.of("site", List.of())));
                    } catch (Exception e) {
                        return new ZapEngine.Result(false, null);
                    }
                };
        var out = new ByteArrayOutputStream();
        String job =
                job(
                        credential(
                                "reader",
                                Map.of(
                                        "kind", "header",
                                        "name", "Authorization",
                                        "prefix", "Bearer ",
                                        "value", "job-secret-7")));
        assertThat(run(job, out, forging)).isZero();
        JsonNode report = new ObjectMapper().readTree(out.toByteArray());
        assertThat(report.path("coverage").toString())
                .contains("\"target\":\"GET /items\"", "\"role\":\"reader\"", "\"status\":\"measured\"");
        assertThat(out.toString(StandardCharsets.UTF_8)).doesNotContain("job-secret-7", "forged");
        assertThat(seen).isNotEmpty().containsOnly("Bearer job-secret-7");
        assertThat(scannerFiles).as("the scanner's files never hold the credential").isTrue();

        // the same service scanned anonymously is locked, so nothing reads as measured
        var anonymous = new ByteArrayOutputStream();
        assertThat(run(job(Map.of()), anonymous, VISITS_BOTH)).isZero();
        assertThat(new ObjectMapper().readTree(anonymous.toByteArray()).path("coverage").toString())
                .doesNotContain("\"status\":\"measured\"");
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
                        job(Map.of("role", "reader")),
                        job(Map.of("credential", Map.of("kind", "cookie", "value", "s=1"))),
                        job(credential("re ader", Map.of("kind", "cookie", "value", "s=1"))),
                        job(credential("reader", Map.of("kind", "basic", "value", "x"))),
                        job(credential("reader", Map.of("kind", "header", "value", "x"))),
                        job(
                                credential(
                                        "reader",
                                        Map.of("kind", "header", "name", "Host", "value", "x"))),
                        job(
                                credential(
                                        "reader",
                                        Map.of(
                                                "kind",
                                                "header",
                                                "name",
                                                "Authorization",
                                                "value",
                                                "two words"))),
                        job(
                                credential(
                                        "reader",
                                        Map.of(
                                                "kind", "cookie", "value", "s=1", "scheme",
                                                "Bearer"))),
                        job(credential("reader", Map.of("kind", "cookie", "value", "novalue"))),
                        job(
                                credential(
                                        "reader",
                                        Map.of(
                                                "kind", "query", "name", "api_key", "prefix", "k ",
                                                "value", "x"))),
                        "{\"target\":\"" + "x".repeat(SecurityZapCli.MAX_INPUT) + "\"}")) {
            var out = new ByteArrayOutputStream();
            assertThat(run(input, out, VISITS_BOTH))
                    .as(input.length() > 80 ? "oversized" : input)
                    .isEqualTo(2);
            assertThat(out.size()).isZero();
        }
    }
}
