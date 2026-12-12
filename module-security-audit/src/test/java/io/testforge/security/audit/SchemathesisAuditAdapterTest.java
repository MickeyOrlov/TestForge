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
class SchemathesisAuditAdapterTest {
    private static final Path JAVA = Path.of("/usr/bin/java");
    private static final Path ST = Path.of("/opt/tools/bin/st");
    private static final List<Path> CLASSPATH = List.of(Path.of("/opt/app/lib/module-api-fuzz.jar"));
    private static final Map<String, String> OPERATIONS =
            Map.of("GET /items/{id}", "item-read", "GET /health", "health", "HEAD /items", "items-head");

    @TempDir Path dir;

    private static SchemathesisAuditAdapter adapter(int timeBudgetSeconds) {
        return new SchemathesisAuditAdapter(JAVA, CLASSPATH, ST, "4.24.3", OPERATIONS, 25, 42, timeBudgetSeconds);
    }

    private SecurityAuditExecutionContext context(Asset asset, long seconds) {
        return new SecurityAuditExecutionContext(
                asset, dir, System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds), new SecurityAuditCancellation());
    }

    private Asset api(String location, Layer layer, String openApi, String credentialRef) {
        return new Asset("orders-api", layer, TargetKind.URL, location, null, openApi, credentialRef);
    }

    private String openApi() throws Exception {
        Path file = dir.resolve("openapi.yaml");
        if (!Files.exists(file)) Files.writeString(file, "openapi: 3.0.3\n");
        return file.toString();
    }

    @Test
    void preparesTheBridgeWithSortedOperationsAndTheirAliases() throws Exception {
        var asset = api("http://orders.example.test:8080/api/", Layer.APPLICATION, openApi(), null);
        try (var command = adapter(600).prepare(context(asset, 900))) {
            assertThat(command.executable()).isEqualTo(JAVA);
            assertThat(command.arguments())
                    .containsExactly("-Xmx512m", "@" + dir.resolve("bridge.args"), SchemathesisAuditAdapter.BRIDGE);
            assertThat(Files.readString(dir.resolve("bridge.args")))
                    .isEqualTo("-cp \"/opt/app/lib/module-api-fuzz.jar\"\n");
            assertThat(command.targetAliases()).isEqualTo(OPERATIONS);
            JsonNode job = new ObjectMapper().readTree(command.input());
            assertThat(job.size()).isEqualTo(8);
            assertThat(job.path("target").asText()).isEqualTo("http://orders.example.test:8080/api");
            assertThat(job.path("openApi").asText()).isEqualTo(openApi());
            assertThat(job.path("schemathesis").asText()).isEqualTo(ST.toString());
            assertThat(job.path("version").asText()).isEqualTo("4.24.3");
            assertThat(job.path("operations").toString())
                    .isEqualTo("[\"GET /health\",\"GET /items/{id}\",\"HEAD /items\"]");
            assertThat(job.path("maxExamples").asInt()).isEqualTo(25);
            assertThat(job.path("seed").asLong()).isEqualTo(42);
            assertThat(job.path("timeoutSeconds").asInt()).isEqualTo(600);
            assertThat(command.toString()).doesNotContain("orders.example.test");
        }
    }

    @Test
    void theRunBudgetLeavesTimeForCleanup() throws Exception {
        var asset = api("http://orders.example.test", Layer.APPLICATION, openApi(), null);
        try (var command = adapter(3600).prepare(context(asset, 200))) {
            assertThat(new ObjectMapper().readTree(command.input()).path("timeoutSeconds").asInt())
                    .isBetween(168, 170);
        }
        assertThatThrownBy(() -> adapter(600).prepare(context(asset, 20))).hasMessageContaining("does not fit");
    }

    @Test
    void refusesWhatItCannotHonestlyFuzz() throws Exception {
        String doc = openApi();
        for (var asset :
                List.of(
                        api("http://orders.example.test", Layer.SERVICES, doc, null),
                        api("http://orders.example.test", Layer.APPLICATION, null, null),
                        api("http://orders.example.test", Layer.APPLICATION, dir.resolve("absent.yaml").toString(), null)))
            assertThatThrownBy(() -> adapter(600).prepare(context(asset, 900)))
                    .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () -> adapter(600).prepare(context(api("http://orders.example.test", Layer.APPLICATION, doc, "orders-token"), 900)))
                .hasMessageContaining("credentials");
    }

    @Test
    void validatesTrustedConfiguration() {
        assertThatThrownBy(() -> new SchemathesisAuditAdapter(JAVA, CLASSPATH, ST, "latest", OPERATIONS, 25, 42, 60))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SchemathesisAuditAdapter(JAVA, CLASSPATH, Path.of("st"), "4.24.3", OPERATIONS, 25, 42, 60))
                .hasMessageContaining("absolute");
        assertThatThrownBy(() -> new SchemathesisAuditAdapter(JAVA, CLASSPATH, ST, "4.24.3", Map.of(), 25, 42, 60))
                .hasMessageContaining("alias per fuzzed operation");
        assertThatThrownBy(
                        () -> new SchemathesisAuditAdapter(
                                JAVA, CLASSPATH, ST, "4.24.3", Map.of("POST /items", "create"), 25, 42, 60))
                .hasMessageContaining("read-only");
        assertThatThrownBy(
                        () -> new SchemathesisAuditAdapter(
                                JAVA, CLASSPATH, ST, "4.24.3", Map.of("GET /a", "same", "GET /b", "same"), 25, 42, 60))
                .hasMessageContaining("distinct");
        for (int[] bad : new int[][] {{0, 60}, {1001, 60}, {25, 0}, {25, 3601}})
            assertThatThrownBy(() -> new SchemathesisAuditAdapter(JAVA, CLASSPATH, ST, "4.24.3", OPERATIONS, bad[0], 42, bad[1]))
                    .hasMessageContaining("bounds");
        assertThatThrownBy(() -> new SchemathesisAuditAdapter(JAVA, CLASSPATH, ST, "4.24.3", OPERATIONS, 25, -1, 60))
                .hasMessageContaining("bounds");
        assertThat(adapter(60).toString()).isEqualTo("SchemathesisAuditAdapter[4.24.3,redacted]");
    }
}
