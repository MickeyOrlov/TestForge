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
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Preparation only: the command the executor will launch, never a launch. */
class TestsslAuditAdapterTest {
    @TempDir Path dir;

    private static TestsslAuditAdapter adapter(int timeBudgetSeconds) {
        return new TestsslAuditAdapter(
                Path.of("/usr/bin/java"),
                List.of(Path.of("/opt/app/lib/module-security.jar")),
                Path.of("/usr/local/bin/docker"),
                "3.2.5",
                Set.of("TLS.TestForge.test"),
                timeBudgetSeconds);
    }

    private SecurityAuditExecutionContext context(Asset asset, long seconds) {
        return new SecurityAuditExecutionContext(
                asset,
                dir,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds),
                new SecurityAuditCancellation());
    }

    private static Asset endpoint(String location, Layer layer, String credentialRef) {
        return new Asset("edge-tls", layer, TargetKind.URL, location, null, null, credentialRef);
    }

    @Test
    void preparesTheBridgeForTheBareEndpointOnly() throws Exception {
        var asset = endpoint("https://TLS.testforge.test:18443/admin/login", Layer.NETWORK, null);
        try (var command = adapter(600).prepare(context(asset, 900))) {
            assertThat(command.executable()).isEqualTo(Path.of("/usr/bin/java"));
            assertThat(command.arguments())
                    .containsExactly(
                            "-Xmx512m", "@" + dir.resolve("bridge.args"), TestsslAuditAdapter.BRIDGE);
            assertThat(Files.readString(dir.resolve("bridge.args")))
                    .isEqualTo("-cp \"/opt/app/lib/module-security.jar\"\n");
            assertThat(command.targetAliases())
                    .isEqualTo(Map.of("https://tls.testforge.test:18443", "endpoint"));
            JsonNode job = new ObjectMapper().readTree(command.input());
            assertThat(job.size()).isEqualTo(4);
            assertThat(job.path("target").asText()).isEqualTo("https://tls.testforge.test:18443");
            assertThat(job.path("docker").asText()).isEqualTo("/usr/local/bin/docker");
            assertThat(job.path("hostAliases").toString()).isEqualTo("[\"tls.testforge.test\"]");
            assertThat(job.path("timeBudgetSeconds").asInt()).isEqualTo(600);
            assertThat(new String(command.input())).doesNotContain("admin");
            assertThat(command.toString()).doesNotContain("tls.testforge.test");
        }
        try (var command =
                adapter(600).prepare(context(endpoint("https://edge.example.test", Layer.NETWORK, null), 900))) {
            assertThat(command.targetAliases())
                    .as("the default HTTPS port is explicit")
                    .containsOnlyKeys("https://edge.example.test:443");
        }
    }

    @Test
    void theRunBudgetLeavesTimeForCleanup() throws Exception {
        var asset = endpoint("https://edge.example.test", Layer.NETWORK, null);
        try (var command = adapter(1800).prepare(context(asset, 200))) {
            assertThat(new ObjectMapper().readTree(command.input()).path("timeBudgetSeconds").asInt())
                    .isBetween(138, 140);
        }
        assertThatThrownBy(() -> adapter(600).prepare(context(asset, 30)))
                .hasMessageContaining("does not fit");
    }

    @Test
    void refusesWhatTestsslCannotHonestlyCheck() {
        for (var asset :
                List.of(
                        endpoint("https://edge.example.test", Layer.APPLICATION, null),
                        endpoint("http://edge.example.test", Layer.NETWORK, null),
                        endpoint("https://edge.example.test", Layer.NETWORK, "edge-secret")))
            assertThatThrownBy(() -> adapter(600).prepare(context(asset, 900)))
                    .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () ->
                                adapter(600)
                                        .prepare(
                                                context(
                                                        endpoint(
                                                                "https://edge.example.test",
                                                                Layer.NETWORK,
                                                                "edge-secret"),
                                                        900)))
                .hasMessageContaining("credentials");
    }

    @Test
    void validatesTrustedConfiguration() {
        Path java = Path.of("/usr/bin/java"), docker = Path.of("/usr/local/bin/docker");
        List<Path> cp = List.of(Path.of("/opt/app/lib/module-security.jar"));
        assertThatThrownBy(() -> new TestsslAuditAdapter(java, cp, docker, "latest", Set.of(), 600))
                .hasMessageContaining("exact release");
        assertThatThrownBy(
                        () -> new TestsslAuditAdapter(Path.of("java"), cp, docker, "3.2.5", Set.of(), 600))
                .hasMessageContaining("absolute");
        assertThatThrownBy(
                        () ->
                                new TestsslAuditAdapter(
                                        java, cp, docker, "3.2.5", Set.of("bad host"), 600))
                .hasMessageContaining("host names");
        assertThatThrownBy(() -> new TestsslAuditAdapter(java, cp, docker, "3.2.5", Set.of(), 3600))
                .hasMessageContaining("time budget");
        assertThat(new TestsslAuditAdapter(java, cp, docker, "3.2.5", Set.of(), 600).toString())
                .isEqualTo("TestsslAuditAdapter[3.2.5,redacted]");
    }
}
