package io.testforge.example;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import io.testforge.security.audit.SecurityAuditExecution;
import io.testforge.security.audit.SecurityAuditExecutor;
import io.testforge.security.audit.SecurityAuditProfile.Engine;
import io.testforge.security.audit.SecurityAuditProfiles;
import io.testforge.security.audit.TestForgeSecurityAuditAutoConfiguration;
import io.testforge.security.audit.ZapAuditAdapter;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.File;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Stage 4 acceptance: the real pinned ZAP, through module-security's reviewed scan started as a process
 * by the audit executor, against three owned local APIs. The broken one reflects a query parameter into
 * HTML; the fixed one escapes it; the locked one answers every request with 401. Nothing else is
 * contacted. Needs Docker and the pinned image already pulled ({@code --pull=never}).
 */
@Tag("containers")
class SecurityAuditZapIT {
    private static final String OPENAPI =
            """
            {"openapi":"3.0.3","info":{"title":"Owned audit fixture","version":"1"},
             "paths":{
              "/search":{"get":{"operationId":"search",
                "parameters":[{"name":"q","in":"query","schema":{"type":"string"}}],
                "responses":{"200":{"description":"results page"}}}},
              "/gone":{"get":{"operationId":"gone",
                "responses":{"200":{"description":"never answers successfully"}}}}}}
            """;

    private final AtomicInteger writes = new AtomicInteger();

    private HttpServer server(String mode) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    if (!List.of("GET", "HEAD", "OPTIONS").contains(exchange.getRequestMethod()))
                        writes.incrementAndGet();
                    String path = exchange.getRequestURI().getPath();
                    int status;
                    String body;
                    if (mode.equals("locked")) {
                        status = 401;
                        body = "{\"error\":\"unauthorized\"}";
                    } else if (!path.equals("/search")) {
                        status = 404;
                        body = "{\"error\":\"not found\"}";
                    } else {
                        String raw = exchange.getRequestURI().getRawQuery();
                        String q =
                                raw == null || !raw.startsWith("q=")
                                        ? ""
                                        : URLDecoder.decode(raw.substring(2), StandardCharsets.UTF_8);
                        status = 200;
                        body =
                                "<html><body><p>Results for "
                                        + (mode.equals("broken") ? q : escape(q))
                                        + "</p></body></html>";
                    }
                    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders()
                            .add(
                                    "Content-Type",
                                    status == 200 ? "text/html; charset=utf-8" : "application/json");
                    boolean head = exchange.getRequestMethod().equals("HEAD");
                    exchange.sendResponseHeaders(status, head ? -1 : bytes.length);
                    if (!head) exchange.getResponseBody().write(bytes);
                    exchange.close();
                });
        server.start();
        return server;
    }

    private static String escape(String value) {
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    @Test
    void theRealZapTellsTheBrokenApiFromTheFixedOneAndNeverPassesALockedOne(@TempDir Path temporary)
            throws Exception {
        Path dir = temporary.toRealPath();
        Path openApi = dir.resolve("openapi.json");
        Files.writeString(openApi, OPENAPI);
        var servers = new LinkedHashMap<String, HttpServer>();
        try {
            for (String mode : List.of("broken", "fixed", "locked")) servers.put(mode, server(mode));
            var assets = new ArrayList<String>();
            servers.forEach(
                    (id, server) ->
                            assets.add(
                                    """
                                    {"id":"%s","layer":"APPLICATION","kind":"URL",
                                     "location":"http://127.0.0.1:%d","openApi":"%s"}
                                    """
                                            .formatted(id, server.getAddress().getPort(), openApi)));
            var profile =
                    SecurityAuditProfiles.parse(
                            """
                            {"id":"zap-acceptance","environment":"LOCAL","allowedHosts":["127.0.0.1"],
                             "assets":[%s],
                             "engines":[{"engine":"ZAP","enabled":true,"version":"2.17.0"}],
                             "budget":{"maxRequests":1000,"timeoutSeconds":1500,"maxConcurrent":1}}
                            """
                                    .formatted(String.join(",", assets)));
            var adapter =
                    new ZapAuditAdapter(
                            Path.of(System.getProperty("java.home"), "bin", "java").toRealPath(),
                            Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                                    .map(p -> Path.of(p).toAbsolutePath())
                                    .toList(),
                            docker(),
                            "2.17.0",
                            Map.of("GET /search", "search", "GET /gone", "gone"),
                            300,
                            10,
                            240);
            new ApplicationContextRunner()
                    .withConfiguration(
                            AutoConfigurations.of(TestForgeSecurityAuditAutoConfiguration.class))
                    .withBean("zapAdapter", ZapAuditAdapter.class, () -> adapter)
                    .withPropertyValues(
                            "forge.security-audit.enabled=true",
                            "forge.security-audit.execution.enabled=true",
                            "forge.security-audit.timeout-seconds=1500",
                            "forge.security-audit.execution.work-dir=" + dir.resolve("work"),
                            "forge.security-audit.results.output-dir=" + dir.resolve("reports"))
                    .run(
                            c -> {
                                assertThat(c).hasNotFailed();
                                SecurityAuditExecution receipt =
                                        c.getBean(SecurityAuditExecutor.class).run(profile);
                                JsonNode report = new ObjectMapper().valueToTree(receipt);
                                Path evidence = Path.of("build/security-audit-zap-it.json");
                                Files.createDirectories(evidence.getParent());
                                Files.writeString(evidence, report.toPrettyString());
                                assertThat(receipt.attempts())
                                        .hasSize(3)
                                        .allSatisfy(
                                                a -> {
                                                    assertThat(a.engine()).isEqualTo(Engine.ZAP);
                                                    assertThat(a.outcome())
                                                            .isEqualTo(
                                                                    SecurityAuditExecution.Outcome
                                                                            .SUCCESS);
                                                    assertThat(a.cleanupComplete()).isTrue();
                                                });
                                Map<String, JsonNode> jobs = new LinkedHashMap<>();
                                report.path("assessment").path("jobs").forEach(job -> {
                                    if (job.path("engine").asText().equals("ZAP"))
                                        jobs.put(job.path("asset").asText(), job);
                                });
                                // broken and fixed differ by exactly the planted defect
                                assertThat(findings(jobs.get("broken")))
                                        .contains("zap-40012 search");
                                assertThat(findings(jobs.get("fixed")))
                                        .doesNotContain("zap-40012 search");
                                // an operation that never answered successfully is not measured,
                                // so neither scan may read as complete
                                for (String id : List.of("broken", "fixed")) {
                                    assertThat(jobs.get(id).path("status").asText())
                                            .isEqualTo("INCOMPLETE");
                                    assertThat(coverage(jobs.get(id)))
                                            .contains("zap-scan gone not_measured",
                                                    "zap-scan search measured");
                                }
                                // a locked API is no clean result: nothing measured, nothing found
                                JsonNode lockedJob = jobs.get("locked");
                                assertThat(lockedJob.path("status").asText()).isEqualTo("INCOMPLETE");
                                assertThat(findings(lockedJob)).isEmpty();
                                assertThat(coverage(lockedJob))
                                        .contains("zap-scan scan-run not_measured")
                                        .noneMatch(row -> row.endsWith(" measured"));
                                assertThat(receipt.assessment().complete()).isFalse();
                                assertThat(receipt.assessment().healthy()).isFalse();
                                assertThat(writes).as("the scan never wrote").hasValue(0);
                            });
        } finally {
            servers.values().forEach(s -> s.stop(0));
        }
    }

    private static List<String> findings(JsonNode job) {
        var ids = new ArrayList<String>();
        job.path("security").path("findings").forEach(f -> ids.add(f.path("id").asText()));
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

    private static Path docker() {
        for (String candidate :
                List.of("/usr/local/bin/docker", "/usr/bin/docker", "/opt/homebrew/bin/docker"))
            if (Files.isExecutable(Path.of(candidate))) return Path.of(candidate);
        throw new IllegalStateException("Docker CLI not found");
    }
}
