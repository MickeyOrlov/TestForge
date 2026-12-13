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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The process bridge module-security-audit starts for Nuclei: one job in, one security v1 report out. */
class SecurityNucleiCliTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    @TempDir Path dir;
    HttpServer server;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                e -> {
                    e.getResponseHeaders().set("Set-Cookie", "fixture-secret=do-not-record");
                    int status = e.getRequestURI().getPath().equals("/gone") ? 404 : 200;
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
        var job =
                new LinkedHashMap<String, Object>(
                        Map.of(
                                "target", "http://127.0.0.1:" + server.getAddress().getPort(),
                                "allowedHost", "127.0.0.1",
                                "paths", List.of("/", "/health"),
                                "docker", "/bin/sh",
                                "maxRequests", 50,
                                "maxRequestsPerSecond", 5,
                                "timeBudgetSeconds", 30));
        job.putAll(overrides);
        job.values().removeIf(v -> v == null);
        return MAPPER.writeValueAsString(job);
    }

    /**
     * Stands in for the container: requests every page through the scoped gateway, then reports the
     * given header rule as missing on the first page.
     */
    private static NucleiEngine visitsAll(String matcher) {
        return (privateDirectory, targets, properties) -> {
            try (var client = HttpClient.newHttpClient()) {
                for (String target : targets) {
                    URI uri = URI.create(target);
                    client.send(
                            HttpRequest.newBuilder(
                                            URI.create(
                                                    "http://127.0.0.1:"
                                                            + uri.getPort()
                                                            + uri.getRawPath()))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.discarding());
                }
                var matches = MAPPER.createArrayNode();
                if (matcher != null)
                    matches.addObject()
                            .put("template-id", DockerNucleiEngine.TEMPLATE)
                            .put("type", "http")
                            .put("matcher-name", matcher)
                            .put("matched-at", targets.get(0))
                            .putObject("info")
                            .put("severity", "info");
                return new NucleiEngine.Result(NucleiEngine.Phase.COMPLETE, matches);
            } catch (Exception e) {
                return new NucleiEngine.Result(NucleiEngine.Phase.EXECUTION, null);
            }
        };
    }

    private int run(String input, ByteArrayOutputStream out, NucleiEngine engine) {
        return SecurityNucleiCli.run(
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                out,
                dir,
                docker -> engine);
    }

    @Test
    void printsOnlyTheSecurityReportWithPageRowsAndHeaderFindings() throws Exception {
        var out = new ByteArrayOutputStream();
        assertThat(run(job(Map.of()), out, visitsAll("content-security-policy"))).isZero();
        JsonNode report = MAPPER.readTree(out.toByteArray());
        assertThat(report.path("formatVersion").intValue()).isEqualTo(1);
        assertThat(report.path("complete").booleanValue()).isTrue();
        assertThat(report.path("coverage").toString())
                .contains("\"check\":\"nuclei-headers-v1\"")
                .contains("\"target\":\"GET /\"", "\"target\":\"GET /health\"")
                .doesNotContain("not_measured");
        assertThat(report.path("findings")).hasSize(1);
        assertThat(report.path("findings").get(0).path("target").asText())
                .isEqualTo("GET / content-security-policy");
        assertThat(report.path("findings").get(0).path("severity").asText())
                .isEqualToIgnoringCase("info");
        assertThat(out.toString(StandardCharsets.UTF_8))
                .doesNotContain("127.0.0.1", "do-not-record", dir.toString(), "host.docker.internal");
    }

    @Test
    void aPageThatDoesNotAnswerOrAFailedScannerIsIncompleteNotClean() throws Exception {
        var out = new ByteArrayOutputStream();
        assertThat(run(job(Map.of("paths", List.of("/", "/gone"))), out, visitsAll(null))).isZero();
        JsonNode report = MAPPER.readTree(out.toByteArray());
        assertThat(report.path("complete").booleanValue()).isFalse();
        assertThat(report.path("findings")).isEmpty();
        assertThat(report.path("coverage").findValuesAsText("status")).containsOnly("not_measured");

        var failed = new ByteArrayOutputStream();
        assertThat(
                        run(
                                job(Map.of()),
                                failed,
                                (d, t, p) -> new NucleiEngine.Result(NucleiEngine.Phase.TIMEOUT, null)))
                .isZero();
        JsonNode timedOut = MAPPER.readTree(failed.toByteArray());
        assertThat(timedOut.path("complete").booleanValue()).isFalse();
        assertThat(timedOut.path("healthy").booleanValue()).isFalse();
    }

    @Test
    void aJobCookieOrQueryCredentialReachesOnlyTheService() throws Exception {
        var seen = new java.util.concurrent.CopyOnWriteArrayList<String>();
        server.removeContext("/");
        server.createContext(
                "/",
                e -> {
                    String cookie = String.valueOf(e.getRequestHeaders().getFirst("Cookie"));
                    String query = String.valueOf(e.getRequestURI().getRawQuery());
                    seen.add(cookie + " " + query);
                    boolean allowed =
                            cookie.equals("session=page-secret-9")
                                    || query.equals("api_key=page-secret-9");
                    e.sendResponseHeaders(allowed ? 200 : 401, -1);
                    e.close();
                });
        for (Map<String, Object> credential :
                List.<Map<String, Object>>of(
                        Map.of("kind", "cookie", "value", "session=page-secret-9"),
                        Map.of("kind", "query", "name", "api_key", "value", "page-secret-9"))) {
            var out = new ByteArrayOutputStream();
            var fields = new LinkedHashMap<String, Object>();
            fields.put("role", "visitor");
            fields.put("credential", credential);
            assertThat(run(job(fields), out, visitsAll(null))).isZero();
            JsonNode report = MAPPER.readTree(out.toByteArray());
            assertThat(report.path("complete").booleanValue()).as(String.valueOf(credential.get("kind"))).isTrue();
            assertThat(report.path("coverage").findValuesAsText("status")).containsOnly("measured");
            assertThat(report.path("coverage").findValuesAsText("role")).containsOnly("visitor");
            assertThat(out.toString(StandardCharsets.UTF_8)).doesNotContain("page-secret-9");
        }
        assertThat(seen).hasSize(4);

        // without the credential the same pages are locked: not measured, never clean
        var anonymous = new ByteArrayOutputStream();
        assertThat(run(job(Map.of()), anonymous, visitsAll(null))).isZero();
        assertThat(MAPPER.readTree(anonymous.toByteArray()).path("coverage").findValuesAsText("status"))
                .containsOnly("not_measured");
    }

    @Test
    void invalidJobsPrintNothing() throws Exception {
        Map<String, Object> missing = new HashMap<>();
        missing.put("docker", null);
        for (String input :
                List.of(
                        "not json",
                        job(missing),
                        job(Map.of("extra", 1)),
                        job(Map.of("docker", "relative/docker")),
                        job(Map.of("allowedHost", "example.org")),
                        job(Map.of("paths", "/")),
                        job(Map.of("paths", List.of())),
                        job(Map.of("paths", List.of("/a?b=1"))),
                        job(Map.of("paths", List.of("/../etc"))),
                        job(Map.of("target", "http://127.0.0.1:1/api?x=1")),
                        job(Map.of("maxRequestsPerSecond", 500)),
                        job(Map.of("timeBudgetSeconds", "30")),
                        job(Map.of("role", "visitor")),
                        job(Map.of("credential", Map.of("kind", "cookie", "value", "s=1"))),
                        "{\"target\":\"" + "x".repeat(SecurityNucleiCli.MAX_INPUT) + "\"}")) {
            var out = new ByteArrayOutputStream();
            assertThat(run(input, out, visitsAll(null)))
                    .as(input.length() > 80 ? "oversized" : input)
                    .isEqualTo(2);
            assertThat(out.size()).isZero();
        }
    }
}
