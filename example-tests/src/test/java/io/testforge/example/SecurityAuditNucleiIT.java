package io.testforge.example;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import io.testforge.security.audit.NucleiAuditAdapter;
import io.testforge.security.audit.SecurityAuditCredentials;
import io.testforge.security.audit.SecurityAuditExecution;
import io.testforge.security.audit.SecurityAuditExecutionContext;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * Stage 7a acceptance: the real pinned Nuclei image, through module-security's reviewed header scan
 * started as a process by the audit executor, against owned services on loopback. The bare service
 * answers without security headers, the hardened one sends the full reviewed set, and the third port has
 * nothing listening. Needs Docker and the pinned image already pulled ({@code --pull=never}).
 */
@Tag("nuclei")
class SecurityAuditNucleiIT {
    private static final String VERSION = "3.11.1";

    @TempDir Path temp;

    private static HttpServer serve(boolean hardened, List<String> requests) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    requests.add(
                            (hardened ? "hardened " : "bare ")
                                    + exchange.getRequestMethod()
                                    + " "
                                    + exchange.getRequestURI());
                    var headers = exchange.getResponseHeaders();
                    headers.set("Content-Type", "text/html; charset=utf-8");
                    headers.set("Set-Cookie", "fixture-cookie=do-not-record");
                    if (hardened) {
                        headers.set("Strict-Transport-Security", "max-age=3600");
                        headers.set("Content-Security-Policy", "default-src 'none'");
                        headers.set("Permissions-Policy", "geolocation=()");
                        headers.set("X-Frame-Options", "DENY");
                        headers.set("X-Content-Type-Options", "nosniff");
                        headers.set("X-Permitted-Cross-Domain-Policies", "none");
                        headers.set("Referrer-Policy", "no-referrer");
                        headers.set("Cross-Origin-Embedder-Policy", "require-corp");
                        headers.set("Cross-Origin-Opener-Policy", "same-origin");
                        headers.set("Cross-Origin-Resource-Policy", "same-origin");
                    }
                    exchange.sendResponseHeaders(200, -1);
                    exchange.close();
                });
        server.start();
        return server;
    }

    @Test
    void theRealNucleiTellsTheBareServiceFromTheHardenedOneAndNeverPassesAClosedPort()
            throws Exception {
        Path dir = temp.toRealPath();
        var requests = new CopyOnWriteArrayList<String>();
        HttpServer bare = serve(false, requests), hardened = serve(true, requests);
        try {
            int closed;
            try (var socket = new ServerSocket(0)) {
                closed = socket.getLocalPort();
            }
            var ports =
                    Map.of(
                            "bare", bare.getAddress().getPort(),
                            "hardened", hardened.getAddress().getPort(),
                            "closed", closed);
            var assets = new ArrayList<String>();
            ports.forEach(
                    (id, port) ->
                            assets.add(
                                    """
                                    {"id":"%s","layer":"SERVICES","kind":"URL",
                                     "location":"http://127.0.0.1:%d"}
                                    """
                                            .formatted(id, port)));
            var profile =
                    SecurityAuditProfiles.parse(
                            """
                            {"id":"nuclei-acceptance","environment":"LOCAL","allowedHosts":["127.0.0.1"],
                             "assets":[%s],
                             "engines":[{"engine":"NUCLEI","enabled":true,"version":"%s"}],
                             "budget":{"maxRequests":1000,"timeoutSeconds":900,"maxConcurrent":1}}
                            """
                                    .formatted(String.join(",", assets), VERSION));
            var adapter =
                    new NucleiAuditAdapter(
                            Path.of(System.getProperty("java.home"), "bin", "java").toRealPath(),
                            Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                                    .map(p -> Path.of(p).toAbsolutePath())
                                    .toList(),
                            docker(),
                            VERSION,
                            Map.of("/", "home", "/health", "health"),
                            20,
                            5,
                            120);
            new ApplicationContextRunner()
                    .withConfiguration(
                            AutoConfigurations.of(TestForgeSecurityAuditAutoConfiguration.class))
                    .withBean("nucleiAdapter", NucleiAuditAdapter.class, () -> adapter)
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
                                Path evidence = Path.of("build/security-audit-nuclei-it.json");
                                Files.createDirectories(evidence.getParent());
                                Files.writeString(evidence, report.toPrettyString());
                                assertThat(receipt.attempts())
                                        .hasSize(3)
                                        .allSatisfy(
                                                a -> {
                                                    assertThat(a.engine()).isEqualTo(Engine.NUCLEI);
                                                    assertThat(a.cleanupComplete()).isTrue();
                                                });
                                Map<String, JsonNode> jobs = new LinkedHashMap<>();
                                report.path("assessment").path("jobs").forEach(job -> {
                                    if (job.path("engine").asText().equals("NUCLEI"))
                                        jobs.put(job.path("asset").asText(), job);
                                });
                                for (String id : List.of("bare", "hardened")) {
                                    assertThat(jobs.get(id).path("status").asText())
                                            .as(id)
                                            .isEqualTo("MEASURED");
                                    assertThat(coverage(jobs.get(id)))
                                            .as(id)
                                            .containsExactlyInAnyOrder(
                                                    "nuclei-headers-v1 home measured",
                                                    "nuclei-headers-v1 health measured");
                                }
                                assertThat(findings(jobs.get("bare")))
                                        .contains(
                                                "nuclei-headers-v1 home-content-security-policy info",
                                                "nuclei-headers-v1 health-content-security-policy info",
                                                "nuclei-headers-v1 home-strict-transport-security info")
                                        .allMatch(f -> f.endsWith(" info"));
                                assertThat(findings(jobs.get("hardened"))).isEmpty();
                                JsonNode closedJob = jobs.get("closed");
                                assertThat(closedJob.path("status").asText()).isEqualTo("INCOMPLETE");
                                assertThat(findings(closedJob)).isEmpty();
                                assertThat(coverage(closedJob))
                                        .containsExactlyInAnyOrder(
                                                "nuclei-headers-v1 home not_measured",
                                                "nuclei-headers-v1 health not_measured");
                                assertThat(receipt.assessment().complete()).isFalse();
                                assertThat(report.toString())
                                        .as("gateway URLs, cookies and private paths stay out")
                                        .doesNotContain(
                                                "do-not-record",
                                                "host.docker.internal",
                                                "security-scope-",
                                                dir.toString());
                            });
        } finally {
            bare.stop(0);
            hardened.stop(0);
        }
        assertThat(requests)
                .as("only the configured anonymous GET pages reach the services")
                .allMatch(r -> r.matches("(bare|hardened) GET /(health)?"));
        assertThat(leftoverContainers()).as("every Nuclei container is removed").isEmpty();
    }

    @Test
    void withAnAssetCredentialTheRealNucleiChecksPagesBehindASessionCookie() throws Exception {
        Path dir = temp.toRealPath();
        String session = "session=synthetic-audit-session-42";
        var cookies = new CopyOnWriteArrayList<String>();
        var guarded = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        guarded.createContext(
                "/",
                exchange -> {
                    String cookie = String.valueOf(exchange.getRequestHeaders().getFirst("Cookie"));
                    cookies.add(cookie);
                    exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
                    exchange.sendResponseHeaders(cookie.equals(session) ? 200 : 401, -1);
                    exchange.close();
                });
        guarded.start();
        try {
            int port = guarded.getAddress().getPort();
            var profile =
                    SecurityAuditProfiles.parse(
                            """
                            {"id":"nuclei-auth-acceptance","environment":"LOCAL","allowedHosts":["127.0.0.1"],
                             "assets":[
                              {"id":"signed-in","layer":"SERVICES","kind":"URL",
                               "location":"http://127.0.0.1:%1$d","credentialRef":"web-session"},
                              {"id":"anonymous","layer":"SERVICES","kind":"URL",
                               "location":"http://127.0.0.1:%1$d"}],
                             "engines":[{"engine":"NUCLEI","enabled":true,"version":"%2$s"}],
                             "budget":{"maxRequests":1000,"timeoutSeconds":900,"maxConcurrent":1}}
                            """
                                    .formatted(port, VERSION));
            var adapter =
                    new NucleiAuditAdapter(
                            Path.of(System.getProperty("java.home"), "bin", "java").toRealPath(),
                            Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                                    .map(p -> Path.of(p).toAbsolutePath())
                                    .toList(),
                            docker(),
                            VERSION,
                            Map.of("/", "home", "/account", "account"),
                            20,
                            5,
                            120,
                            SecurityAuditCredentials.Placement.cookie());
            SecurityAuditExecutionContext.Secrets secrets =
                    reference -> session.getBytes(StandardCharsets.UTF_8);
            new ApplicationContextRunner()
                    .withConfiguration(
                            AutoConfigurations.of(TestForgeSecurityAuditAutoConfiguration.class))
                    .withBean("nucleiAdapter", NucleiAuditAdapter.class, () -> adapter)
                    .withBean(SecurityAuditExecutionContext.Secrets.class, () -> secrets)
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
                                Path evidence = Path.of("build/security-audit-nuclei-auth-it.json");
                                Files.createDirectories(evidence.getParent());
                                Files.writeString(evidence, report.toPrettyString());
                                assertThat(receipt.attempts())
                                        .hasSize(2)
                                        .allSatisfy(a -> assertThat(a.cleanupComplete()).isTrue());
                                Map<String, JsonNode> jobs = new LinkedHashMap<>();
                                report.path("assessment").path("jobs").forEach(job -> {
                                    if (job.path("engine").asText().equals("NUCLEI"))
                                        jobs.put(job.path("asset").asText(), job);
                                });
                                JsonNode signedIn = jobs.get("signed-in");
                                assertThat(signedIn.path("status").asText()).isEqualTo("MEASURED");
                                assertThat(coverage(signedIn))
                                        .containsExactlyInAnyOrder(
                                                "nuclei-headers-v1 home measured",
                                                "nuclei-headers-v1 account measured");
                                assertThat(findings(signedIn))
                                        .contains(
                                                "nuclei-headers-v1 account-content-security-policy"
                                                        + " info");
                                JsonNode anonymous = jobs.get("anonymous");
                                assertThat(anonymous.path("status").asText()).isEqualTo("INCOMPLETE");
                                assertThat(findings(anonymous)).isEmpty();
                                assertThat(report.toString()).doesNotContain("synthetic-audit-session");
                            });
        } finally {
            guarded.stop(0);
        }
        assertThat(cookies)
                .as("the service saw only the real session or none")
                .isNotEmpty()
                .allMatch(c -> c.equals(session) || c.equals("null"))
                .contains(session, "null");
        assertThat(leftoverContainers()).as("every Nuclei container is removed").isEmpty();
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

    private static String leftoverContainers() throws Exception {
        Process ps =
                new ProcessBuilder(
                                docker().toString(),
                                "ps",
                                "-a",
                                "--filter",
                                "name=testforge-nuclei",
                                "--format",
                                "{{.Names}}")
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
        String names = new String(ps.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(ps.waitFor(30, TimeUnit.SECONDS)).isTrue();
        return names.strip();
    }

    private static Path docker() {
        for (String candidate :
                List.of("/usr/local/bin/docker", "/usr/bin/docker", "/opt/homebrew/bin/docker"))
            if (Files.isExecutable(Path.of(candidate))) return Path.of(candidate);
        throw new IllegalStateException("Docker CLI not found");
    }
}
