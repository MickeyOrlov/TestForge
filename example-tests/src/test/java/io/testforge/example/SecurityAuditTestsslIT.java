package io.testforge.example;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;

import io.testforge.security.audit.SecurityAuditExecution;
import io.testforge.security.audit.SecurityAuditExecutor;
import io.testforge.security.audit.SecurityAuditProfile.Engine;
import io.testforge.security.audit.SecurityAuditProfiles;
import io.testforge.security.audit.TestForgeSecurityAuditAutoConfiguration;
import io.testforge.security.audit.TestsslAuditAdapter;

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
import java.security.KeyStore;
import java.security.Security;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * Stage 6a acceptance: the real pinned testssl.sh, through module-security's reviewed TLS assessment
 * started as a process by the audit executor, against owned endpoints on loopback. The broken one still
 * offers TLS 1.0/1.1 and only RSA key exchange (no forward secrecy); the fixed one offers TLS 1.2/1.3 with ECDHE alone; the
 * third port has nothing listening. Both servers present the same self-signed certificate, so the
 * certificate findings are shared and only the planted protocol defects tell them apart.
 *
 * <p>The task maps tls.testforge.test to 127.0.0.1 for this JVM and runs each class in its own JVM: the
 * broken server needs the JDK's legacy protocols re-enabled, which must not leak into other tests.
 * Needs Docker and the pinned image already pulled ({@code --pull=never}).
 */
@Tag("testssl")
class SecurityAuditTestsslIT {
    private static final String HOST = "tls.testforge.test";
    private static final String VERSION = "3.2.5";

    static {
        // The JDK default also disables TLSv1 and TLSv1.1; the broken fixture must offer them.
        Security.setProperty(
                "jdk.tls.disabledAlgorithms",
                "SSLv3, DTLSv1.0, RC4, DES, MD5withRSA, DH keySize < 1024, EC keySize < 224,"
                        + " 3DES_EDE_CBC, anon, NULL, ECDH");
    }

    @TempDir Path temp;

    private SSLContext selfSigned() throws Exception {
        String password = UUID.randomUUID().toString();
        Path store = temp.resolve("tls.p12");
        Process keytool =
                new ProcessBuilder(
                                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                                "-genkeypair", "-alias", "tls", "-keyalg", "RSA", "-keysize", "2048",
                                "-dname", "CN=" + HOST, "-ext", "SAN=dns:" + HOST, "-validity", "300",
                                "-storetype", "PKCS12", "-keystore", store.toString(),
                                "-storepass", password, "-keypass", password, "-noprompt")
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
        assertThat(keytool.waitFor(30, TimeUnit.SECONDS)).isTrue();
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(store)) {
            keys.load(in, password.toCharArray());
        }
        var km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        km.init(keys, password.toCharArray());
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(km.getKeyManagers(), null, null);
        return tls;
    }

    private record Endpoint(HttpsServer server, ExecutorService executor) {
        void stop() {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    private static Endpoint serve(SSLContext tls, String[] protocols, String[] suites)
            throws Exception {
        var server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 50);
        server.setHttpsConfigurator(
                new HttpsConfigurator(tls) {
                    @Override
                    public void configure(HttpsParameters params) {
                        var ssl = tls.getDefaultSSLParameters();
                        ssl.setProtocols(protocols);
                        ssl.setCipherSuites(suites);
                        ssl.setUseCipherSuitesOrder(true);
                        params.setSSLParameters(ssl);
                    }
                });
        server.createContext(
                "/",
                e -> {
                    byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
                    e.sendResponseHeaders(200, body.length);
                    e.getResponseBody().write(body);
                    e.close();
                });
        var executor = Executors.newFixedThreadPool(8);
        server.setExecutor(executor);
        server.start();
        return new Endpoint(server, executor);
    }

    @Test
    void theRealTestsslTellsTheLegacyEndpointFromTheFixedOneAndNeverPassesAClosedPort()
            throws Exception {
        Path dir = temp.toRealPath();
        SSLContext tls = selfSigned();
        var endpoints = new LinkedHashMap<String, Endpoint>();
        try {
            endpoints.put(
                    "broken",
                    serve(
                            tls,
                            new String[] {"TLSv1", "TLSv1.1", "TLSv1.2"},
                            new String[] {
                                "TLS_RSA_WITH_AES_128_CBC_SHA", "TLS_RSA_WITH_AES_256_CBC_SHA"
                            }));
            endpoints.put(
                    "fixed",
                    serve(
                            tls,
                            new String[] {"TLSv1.3", "TLSv1.2"},
                            new String[] {
                                "TLS_AES_256_GCM_SHA384",
                                "TLS_AES_128_GCM_SHA256",
                                "TLS_CHACHA20_POLY1305_SHA256",
                                "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
                                "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256"
                            }));
            int closed;
            try (var socket = new ServerSocket(0)) {
                closed = socket.getLocalPort();
            }
            var ports = new LinkedHashMap<String, Integer>();
            endpoints.forEach((id, e) -> ports.put(id, e.server().getAddress().getPort()));
            ports.put("closed", closed);
            var assets = new ArrayList<String>();
            ports.forEach(
                    (id, port) ->
                            assets.add(
                                    """
                                    {"id":"%s","layer":"NETWORK","kind":"URL",
                                     "location":"https://%s:%d"}
                                    """
                                            .formatted(id, HOST, port)));
            var profile =
                    SecurityAuditProfiles.parse(
                            """
                            {"id":"testssl-acceptance","environment":"LOCAL","allowedHosts":["%s"],
                             "assets":[%s],
                             "engines":[{"engine":"TESTSSL","enabled":true,"version":"%s"}],
                             "budget":{"maxRequests":1000,"timeoutSeconds":2400,"maxConcurrent":1}}
                            """
                                    .formatted(HOST, String.join(",", assets), VERSION));
            var adapter =
                    new TestsslAuditAdapter(
                            Path.of(System.getProperty("java.home"), "bin", "java").toRealPath(),
                            Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                                    .map(p -> Path.of(p).toAbsolutePath())
                                    .toList(),
                            docker(),
                            VERSION,
                            Set.of(HOST),
                            600);
            new ApplicationContextRunner()
                    .withConfiguration(
                            AutoConfigurations.of(TestForgeSecurityAuditAutoConfiguration.class))
                    .withBean("testsslAdapter", TestsslAuditAdapter.class, () -> adapter)
                    .withPropertyValues(
                            "forge.security-audit.enabled=true",
                            "forge.security-audit.execution.enabled=true",
                            "forge.security-audit.timeout-seconds=2400",
                            "forge.security-audit.execution.work-dir=" + dir.resolve("work"),
                            "forge.security-audit.results.output-dir=" + dir.resolve("reports"))
                    .run(
                            c -> {
                                assertThat(c).hasNotFailed();
                                SecurityAuditExecution receipt =
                                        c.getBean(SecurityAuditExecutor.class).run(profile);
                                JsonNode report = new ObjectMapper().valueToTree(receipt);
                                Path evidence = Path.of("build/security-audit-testssl-it.json");
                                Files.createDirectories(evidence.getParent());
                                Files.writeString(evidence, report.toPrettyString());
                                assertThat(receipt.attempts())
                                        .hasSize(3)
                                        .allSatisfy(
                                                a -> {
                                                    assertThat(a.engine()).isEqualTo(Engine.TESTSSL);
                                                    assertThat(a.cleanupComplete()).isTrue();
                                                });
                                Map<String, JsonNode> jobs = new LinkedHashMap<>();
                                report.path("assessment").path("jobs").forEach(job -> {
                                    if (job.path("engine").asText().equals("TESTSSL"))
                                        jobs.put(job.path("asset").asText(), job);
                                });
                                for (String id : List.of("broken", "fixed")) {
                                    assertThat(coverage(jobs.get(id)))
                                            .as(id)
                                            .contains(
                                                    "testssl-tls1 endpoint measured",
                                                    "testssl-tls1-1 endpoint measured",
                                                    "testssl-heartbleed endpoint measured");
                                    // the shared self-signed certificate is rated on both
                                    assertThat(findings(jobs.get(id)))
                                            .contains("testssl-cert-chain-of-trust endpoint");
                                }
                                // broken and fixed differ by the planted protocol and key-exchange
                                // defects
                                List<String> legacy =
                                        List.of(
                                                "testssl-tls1 endpoint",
                                                "testssl-tls1-1 endpoint",
                                                "testssl-fs endpoint");
                                assertThat(findings(jobs.get("broken"))).containsAll(legacy);
                                assertThat(findings(jobs.get("fixed")))
                                        .doesNotContainAnyElementsOf(legacy);
                                assertThat(jobs.get("fixed").path("status").asText())
                                        .isEqualTo("MEASURED");
                                assertThat(coverage(jobs.get("fixed")))
                                        .contains("tls-testssl endpoint measured");
                                // testssl.sh cannot run its downgrade (fallback SCSV) probe against
                                // the legacy server: the findings stay, the run reads incomplete
                                assertThat(jobs.get("broken").path("status").asText())
                                        .isEqualTo("INCOMPLETE");
                                assertThat(coverage(jobs.get("broken")))
                                        .contains(
                                                "testssl-fallback-scsv endpoint not_measured",
                                                "tls-testssl endpoint not_measured");
                                // nothing listening is no clean result
                                JsonNode closedJob = jobs.get("closed");
                                assertThat(closedJob.path("status").asText()).isEqualTo("INCOMPLETE");
                                assertThat(findings(closedJob)).isEmpty();
                                assertThat(coverage(closedJob))
                                        .contains("tls-testssl endpoint not_measured");
                                assertThat(receipt.assessment().complete()).isFalse();
                                assertThat(report.toString())
                                        .as("testssl.sh observed values stay out")
                                        .doesNotContain(
                                                "TLS_RSA_WITH",
                                                "AES128-SHA",
                                                "ECDHE-RSA",
                                                "self signed",
                                                "CN=" + HOST,
                                                dir.toString());
                            });
        } finally {
            endpoints.values().forEach(Endpoint::stop);
        }
        assertThat(leftoverContainers()).as("every testssl.sh container is removed").isEmpty();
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

    private static String leftoverContainers() throws Exception {
        Process ps =
                new ProcessBuilder(
                                docker().toString(),
                                "ps",
                                "-a",
                                "--filter",
                                "name=testforge-testssl",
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
