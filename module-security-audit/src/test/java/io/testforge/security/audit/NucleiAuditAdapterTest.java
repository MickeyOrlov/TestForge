package io.testforge.security.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.testforge.security.audit.SecurityAuditProfile.Asset;
import io.testforge.security.audit.SecurityAuditProfile.Layer;
import io.testforge.security.audit.SecurityAuditProfile.TargetKind;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Preparation only: the command the executor will launch, never a launch. */
class NucleiAuditAdapterTest {
    private static final Path JAVA = Path.of("/usr/bin/java");
    private static final Path DOCKER = Path.of("/usr/local/bin/docker");
    private static final List<Path> CLASSPATH = List.of(Path.of("/opt/app/lib/module-security.jar"));

    @TempDir Path dir;

    private static NucleiAuditAdapter adapter(Map<String, String> pages, int timeBudgetSeconds) {
        return new NucleiAuditAdapter(
                JAVA, CLASSPATH, DOCKER, "3.11.1", pages, 50, 5, timeBudgetSeconds);
    }

    private static NucleiAuditAdapter adapter() {
        return adapter(Map.of("/health", "health", "/", "home"), 300);
    }

    private SecurityAuditExecutionContext context(Asset asset, long seconds) {
        return new SecurityAuditExecutionContext(
                asset,
                dir,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds),
                new SecurityAuditCancellation());
    }

    private static Asset service(String location, Layer layer, String credentialRef) {
        return new Asset("orders", layer, TargetKind.URL, location, null, null, credentialRef);
    }

    @Test
    void preparesTheBridgeWithSortedPagesAndAnAliasForEveryRowItCanReport() throws Exception {
        var asset = service("https://orders.example.test:8443/api/", Layer.SERVICES, null);
        try (var command = adapter().prepare(context(asset, 900))) {
            assertThat(command.executable()).isEqualTo(JAVA);
            assertThat(command.arguments())
                    .containsExactly(
                            "-Xmx512m", "@" + dir.resolve("bridge.args"), NucleiAuditAdapter.BRIDGE);
            assertThat(Files.readString(dir.resolve("bridge.args")))
                    .isEqualTo("-cp \"/opt/app/lib/module-security.jar\"\n");
            JsonNode job = new ObjectMapper().readTree(command.input());
            assertThat(job.size()).isEqualTo(7);
            assertThat(job.path("target").asText()).isEqualTo("https://orders.example.test:8443/api");
            assertThat(job.path("allowedHost").asText()).isEqualTo("orders.example.test");
            assertThat(job.path("paths").toString()).isEqualTo("[\"/\",\"/health\"]");
            assertThat(job.path("docker").asText()).isEqualTo(DOCKER.toString());
            assertThat(job.path("maxRequests").asInt()).isEqualTo(50);
            assertThat(job.path("maxRequestsPerSecond").asInt()).isEqualTo(5);
            assertThat(job.path("timeBudgetSeconds").asInt()).isEqualTo(300);
            assertThat(command.targetAliases())
                    .hasSize(2 * (1 + NucleiAuditAdapter.MATCHERS.size()))
                    .containsEntry("GET /", "home")
                    .containsEntry("GET /health", "health")
                    .containsEntry("GET /health content-security-policy", "health-content-security-policy")
                    .containsEntry(
                            "GET / content-type-charset-specification",
                            "home-content-type-charset-specification");
            assertThat(command.targetAliases().values())
                    .allSatisfy(SecurityAuditProfile::alias)
                    .doesNotHaveDuplicates();
            assertThat(command.toString()).doesNotContain("orders.example.test");
        }
    }

    @Test
    void theRunBudgetLeavesTimeForCleanup() throws Exception {
        var asset = service("http://orders.example.test", Layer.SERVICES, null);
        try (var command = adapter(Map.of("/", "home"), 600).prepare(context(asset, 200))) {
            assertThat(new ObjectMapper().readTree(command.input()).path("timeBudgetSeconds").asInt())
                    .isBetween(138, 140);
        }
        assertThatThrownBy(() -> adapter().prepare(context(asset, 30)))
                .hasMessageContaining("does not fit");
    }

    @Test
    void refusesWhatTheReviewedPolicyCannotHonestlyCheck() {
        for (var asset :
                List.of(
                        service("http://orders.example.test", Layer.APPLICATION, null),
                        service("http://orders.example.test", Layer.NETWORK, null),
                        // the profile accepts these locations; the runner's literal base path does not
                        service("http://orders.example.test/api;v=1", Layer.SERVICES, null),
                        service("http://orders.example.test/.hidden", Layer.SERVICES, null)))
            assertThatThrownBy(() -> adapter().prepare(context(asset, 900)))
                    .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () ->
                                adapter()
                                        .prepare(
                                                context(
                                                        service(
                                                                "http://orders.example.test",
                                                                Layer.SERVICES,
                                                                "orders-token"),
                                                        900)))
                .hasMessageContaining("credential placement");
    }

    @Test
    void anAssetCredentialTravelsOnlyInThePrivateJobAtTheConfiguredPlacement() throws Exception {
        var adapter =
                new NucleiAuditAdapter(
                        JAVA,
                        CLASSPATH,
                        DOCKER,
                        "3.11.1",
                        Map.of("/", "home"),
                        50,
                        5,
                        300,
                        SecurityAuditCredentials.Placement.cookie());
        try (var context =
                context(service("http://orders.example.test", Layer.SERVICES, "orders-session"), 900)) {
            context.install(
                    "session=synthetic-42".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            try (var command = adapter.prepare(context)) {
                var job = new com.fasterxml.jackson.databind.ObjectMapper().readTree(command.input());
                assertThat(job.path("role").asText()).isEqualTo("orders-session");
                assertThat(job.path("credential").toString())
                        .isEqualTo("{\"kind\":\"cookie\",\"value\":\"session=synthetic-42\"}");
                assertThat(command.arguments()).noneMatch(a -> a.contains("synthetic-42"));
            }
        }
    }

    @Test
    void validatesTrustedConfiguration() {
        assertThatThrownBy(
                        () ->
                                new NucleiAuditAdapter(
                                        JAVA, CLASSPATH, DOCKER, "latest", Map.of("/", "home"), 50, 5, 60))
                .hasMessageContaining("exact release");
        assertThatThrownBy(() -> adapter(Map.of(), 60)).hasMessageContaining("1 to 50 pages");
        for (String page : List.of("health", "/a?b=1", "/a/../b", "/a b", "//evil.test/"))
            assertThatThrownBy(() -> adapter(Map.of(page, "page"), 60))
                    .as(page)
                    .hasMessageContaining("literal GET paths");
        assertThatThrownBy(() -> adapter(Map.of("/", "x".repeat(30)), 60))
                .hasMessageContaining("at most 29");
        assertThatThrownBy(() -> adapter(Map.of("/", "has space"), 60))
                .hasMessageContaining("structural names");
        assertThatThrownBy(() -> adapter(Map.of("/a", "same", "/b", "same"), 60))
                .hasMessageContaining("distinct");
        assertThatThrownBy(() -> adapter(Map.of("/", "home"), 601))
                .hasMessageContaining("bounds");
        assertThatThrownBy(
                        () ->
                                new NucleiAuditAdapter(
                                        JAVA, CLASSPATH, DOCKER, "3.11.1", Map.of("/", "home"), 50, 11, 60))
                .hasMessageContaining("bounds");
        assertThatThrownBy(
                        () ->
                                new NucleiAuditAdapter(
                                        JAVA,
                                        CLASSPATH,
                                        DOCKER,
                                        "3.11.1",
                                        Map.of("/a", "a", "/b", "b"),
                                        1,
                                        5,
                                        60))
                .hasMessageContaining("page count");
        assertThat(adapter().toString()).isEqualTo("NucleiAuditAdapter[3.11.1,redacted]");
    }
}
