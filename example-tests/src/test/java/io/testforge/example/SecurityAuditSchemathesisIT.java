package io.testforge.example;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import io.testforge.security.audit.SchemathesisAuditAdapter;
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
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.Executors;

/**
 * Stage 7b acceptance: the real Schemathesis CLI, through module-api-fuzz's fuzz run started as a process
 * by the audit executor, against owned services on loopback. Both serve the same two-operation API; the
 * broken one answers {@code /api/report} with a server error, the fixed one answers everything as the
 * document says; the third port has nothing listening. Needs the Schemathesis CLI installed separately
 * ({@code uv tool install schemathesis==4.24.3}); pass its path with {@code -PschemathesisExecutable}.
 */
@Tag("schemathesis")
class SecurityAuditSchemathesisIT {
    private static final String VERSION = "4.24.3";
    private static final String OPENAPI =
            """
            openapi: 3.0.3
            info: {title: Audit fuzz fixture, version: 1.0.0}
            paths:
              /api/items:
                get:
                  operationId: listItems
                  parameters:
                    - {name: query, in: query, required: false, schema: {type: string}}
                  responses:
                    '200':
                      description: items
                      content:
                        application/json:
                          schema: {type: object, properties: {status: {type: string}}, required: [status]}
              /api/report:
                get:
                  operationId: getReport
                  parameters:
                    - {name: query, in: query, required: false, schema: {type: string}}
                  responses:
                    '200':
                      description: report
                      content:
                        application/json:
                          schema: {type: object, properties: {status: {type: string}}, required: [status]}
            """;

    @TempDir Path temp;

    private static HttpServer serve(boolean broken, Set<String> methods) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext(
                "/",
                exchange -> {
                    methods.add(exchange.getRequestMethod());
                    boolean fail = broken && exchange.getRequestURI().getPath().equals("/api/report");
                    byte[] body =
                            (fail ? "{\"error\":\"stack trace do-not-record\"}" : "{\"status\":\"ok\"}")
                                    .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(fail ? 500 : 200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        server.start();
        return server;
    }

    @Test
    void theRealSchemathesisTellsTheBrokenServiceFromTheFixedOneAndNeverPassesAClosedPort()
            throws Exception {
        Path dir = temp.toRealPath();
        Path openApi = Files.writeString(dir.resolve("openapi.yaml"), OPENAPI);
        Set<String> methods = new CopyOnWriteArraySet<>();
        HttpServer broken = serve(true, methods), fixed = serve(false, methods);
        try {
            int closed;
            try (var socket = new ServerSocket(0)) {
                closed = socket.getLocalPort();
            }
            var ports =
                    Map.of(
                            "broken", broken.getAddress().getPort(),
                            "fixed", fixed.getAddress().getPort(),
                            "closed", closed);
            var assets = new ArrayList<String>();
            ports.forEach(
                    (id, port) ->
                            assets.add(
                                    """
                                    {"id":"%s","layer":"APPLICATION","kind":"URL",
                                     "location":"http://127.0.0.1:%d","openApi":"%s"}
                                    """
                                            .formatted(id, port, openApi)));
            var profile =
                    SecurityAuditProfiles.parse(
                            """
                            {"id":"schemathesis-acceptance","environment":"LOCAL","allowedHosts":["127.0.0.1"],
                             "assets":[%s],
                             "engines":[{"engine":"SCHEMATHESIS","enabled":true,"version":"%s"}],
                             "budget":{"maxRequests":1000,"timeoutSeconds":900,"maxConcurrent":1}}
                            """
                                    .formatted(String.join(",", assets), VERSION));
            var adapter =
                    new SchemathesisAuditAdapter(
                            Path.of(System.getProperty("java.home"), "bin", "java").toRealPath(),
                            Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                                    .map(p -> Path.of(p).toAbsolutePath())
                                    .toList(),
                            schemathesis(),
                            VERSION,
                            Map.of("GET /api/items", "items", "GET /api/report", "report"),
                            10,
                            424242,
                            120);
            new ApplicationContextRunner()
                    .withConfiguration(
                            AutoConfigurations.of(TestForgeSecurityAuditAutoConfiguration.class))
                    .withBean("schemathesisAdapter", SchemathesisAuditAdapter.class, () -> adapter)
                    .withPropertyValues(
                            "forge.security-audit.enabled=true",
                            "forge.security-audit.execution.enabled=true",
                            "forge.security-audit.timeout-seconds=900",
                            "forge.security-audit.execution.work-dir=" + dir.resolve("work"),
                            "forge.security-audit.results.output-dir=" + dir.resolve("reports"))
                    .run(
                            c -> {
                                assertThat(c).hasNotFailed();
                                SecurityAuditExecution receipt =
                                        c.getBean(SecurityAuditExecutor.class).run(profile);
                                JsonNode report = new ObjectMapper().valueToTree(receipt);
                                Path evidence = Path.of("build/security-audit-schemathesis-it.json");
                                Files.createDirectories(evidence.getParent());
                                Files.writeString(evidence, report.toPrettyString());
                                assertThat(receipt.attempts())
                                        .hasSize(3)
                                        .allSatisfy(
                                                a -> {
                                                    assertThat(a.engine()).isEqualTo(Engine.SCHEMATHESIS);
                                                    assertThat(a.cleanupComplete()).isTrue();
                                                });
                                Map<String, JsonNode> jobs = new LinkedHashMap<>();
                                report.path("assessment").path("jobs").forEach(job -> {
                                    if (job.path("engine").asText().equals("SCHEMATHESIS"))
                                        jobs.put(job.path("asset").asText(), job);
                                });
                                for (String id : List.of("broken", "fixed"))
                                    assertThat(coverage(jobs.get(id)))
                                            .as(id)
                                            .containsExactlyInAnyOrder(
                                                    "schemathesis-api-fuzz items measured",
                                                    "schemathesis-api-fuzz report measured");
                                assertThat(findings(jobs.get("broken")))
                                        .contains("schemathesis-not-a-server-error report low")
                                        .noneMatch(f -> f.contains(" items "));
                                assertThat(findings(jobs.get("fixed"))).isEmpty();
                                assertThat(jobs.get("fixed").path("status").asText()).isEqualTo("MEASURED");
                                JsonNode closedJob = jobs.get("closed");
                                assertThat(closedJob.path("status").asText()).isEqualTo("INCOMPLETE");
                                assertThat(findings(closedJob)).isEmpty();
                                assertThat(coverage(closedJob))
                                        .containsExactlyInAnyOrder(
                                                "schemathesis-api-fuzz items not_measured",
                                                "schemathesis-api-fuzz report not_measured");
                                assertThat(receipt.assessment().complete()).isFalse();
                                assertThat(report.toString())
                                        .as("response bodies and private paths stay out")
                                        .doesNotContain("do-not-record", "stack trace", dir.toString());
                            });
        } finally {
            broken.stop(0);
            fixed.stop(0);
        }
        assertThat(methods)
                .as("only read-only methods reach the services")
                .isNotEmpty()
                .isSubsetOf("GET", "HEAD", "OPTIONS");
    }

    private static List<String> findings(JsonNode job) {
        var ids = new ArrayList<String>();
        job.path("security")
                .path("findings")
                .forEach(
                        f ->
                                ids.add(
                                        f.path("id").asText()
                                                + " "
                                                + f.path("severity").asText().toLowerCase()));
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

    private static Path schemathesis() {
        String configured = System.getProperty("testforge.schemathesis");
        var candidates = new ArrayList<String>();
        if (configured != null) candidates.add(configured);
        candidates.add(System.getProperty("user.home") + "/.local/bin/st");
        candidates.addAll(List.of("/opt/homebrew/bin/st", "/usr/local/bin/st"));
        for (String candidate : candidates)
            if (Files.isExecutable(Path.of(candidate))) return Path.of(candidate).toAbsolutePath();
        throw new IllegalStateException("Schemathesis CLI not found; pass -PschemathesisExecutable");
    }
}
