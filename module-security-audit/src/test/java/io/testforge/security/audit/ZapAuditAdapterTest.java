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
class ZapAuditAdapterTest {
    @TempDir Path dir;

    private ZapAuditAdapter adapter(int timeBudgetSeconds) {
        return new ZapAuditAdapter(
                Path.of("/usr/bin/java"),
                List.of(Path.of("/opt/app/lib/module-security.jar"), Path.of("/opt/app/classes")),
                Path.of("/usr/local/bin/docker"),
                "2.17.0",
                Map.of("GET /owners/{id}", "owner-read", "GET /search", "search"),
                300,
                10,
                timeBudgetSeconds);
    }

    private static ZapAuditAdapter configured(Path java, String version, Map<String, String> aliases) {
        return new ZapAuditAdapter(
                java,
                List.of(Path.of("/a.jar")),
                Path.of("/usr/local/bin/docker"),
                version,
                aliases,
                1,
                1,
                1);
    }

    private SecurityAuditExecutionContext context(Asset asset, long seconds) {
        return new SecurityAuditExecutionContext(
                asset,
                dir,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds),
                new SecurityAuditCancellation());
    }

    private Asset asset(String credentialRef) throws Exception {
        Path openApi = dir.resolve("openapi.json");
        Files.writeString(openApi, "{}");
        return new Asset(
                "api",
                Layer.APPLICATION,
                TargetKind.URL,
                "http://127.0.0.1:8080/",
                null,
                openApi.toString(),
                credentialRef);
    }

    @Test
    void preparesModuleSecuritysScanAsAProcessWithThePrivateJobOnStdin() throws Exception {
        try (var context = context(asset(null), 1200);
                var command = adapter(240).prepare(context)) {
            assertThat(command.executable()).isEqualTo(Path.of("/usr/bin/java"));
            assertThat(command.arguments())
                    .containsExactly(
                            "-Xmx512m", "@" + dir.resolve("bridge.args"), ZapAuditAdapter.BRIDGE)
                    .noneMatch(a -> a.contains("127.0.0.1"));
            assertThat(Files.readString(dir.resolve("bridge.args")))
                    .isEqualTo("-cp \"/opt/app/lib/module-security.jar:/opt/app/classes\"\n");
            JsonNode job = new ObjectMapper().readTree(command.input());
            assertThat(job.path("target").asText()).isEqualTo("http://127.0.0.1:8080");
            assertThat(job.path("allowedHost").asText()).isEqualTo("127.0.0.1");
            assertThat(job.path("docker").asText()).isEqualTo("/usr/local/bin/docker");
            assertThat(job.path("timeBudgetSeconds").intValue()).isEqualTo(240);
            assertThat(command.successExitCodes()).containsExactly(0);
            assertThat(command.targetAliases())
                    .containsEntry("GET /owners/{id}", "owner-read")
                    .containsEntry("outside-declared-scope", ZapAuditAdapter.OUTSIDE_SCOPE)
                    .containsEntry("run", ZapAuditAdapter.SCAN_RUN);
        }
    }

    @Test
    void theScanBudgetLeavesTheRunTimeToCleanUp() throws Exception {
        try (var context = context(asset(null), 200);
                var command = adapter(3600).prepare(context)) {
            assertThat(new ObjectMapper().readTree(command.input()).path("timeBudgetSeconds").intValue())
                    .isBetween(138, 140);
        }
        try (var context = context(asset(null), 30)) {
            assertThatThrownBy(() -> adapter(240).prepare(context))
                    .hasMessageContaining("does not fit");
        }
    }

    @Test
    void refusesWhatVersionOneCannotScanHonestly() throws Exception {
        try (var context = context(asset("api-token"), 1200)) {
            assertThatThrownBy(() -> adapter(240).prepare(context))
                    .as("never silently anonymous")
                    .hasMessageContaining("credential placement");
        }
        var host =
                new Asset("db", Layer.NETWORK, TargetKind.HOST, "127.0.0.1", List.of(5432), null, null);
        try (var context = context(host, 1200)) {
            assertThatThrownBy(() -> adapter(240).prepare(context))
                    .hasMessageContaining("application URLs");
        }
    }

    @Test
    void anAssetCredentialTravelsOnlyInThePrivateJobAtTheConfiguredPlacement() throws Exception {
        var adapter =
                new ZapAuditAdapter(
                        Path.of("/usr/bin/java"),
                        List.of(Path.of("/opt/app/lib/module-security.jar")),
                        Path.of("/usr/local/bin/docker"),
                        "2.17.0",
                        Map.of("GET /search", "search"),
                        300,
                        10,
                        240,
                        SecurityAuditCredentials.Placement.header("Authorization", "Bearer"));
        try (var context = context(asset("api-token"), 1200)) {
            context.install("synthetic-token-42".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            try (var command = adapter.prepare(context)) {
                JsonNode job = new ObjectMapper().readTree(command.input());
                assertThat(job.path("role").asText()).isEqualTo("api-token");
                assertThat(job.path("credential").path("kind").asText()).isEqualTo("header");
                assertThat(job.path("credential").path("name").asText()).isEqualTo("Authorization");
                assertThat(job.path("credential").path("prefix").asText()).isEqualTo("Bearer ");
                assertThat(job.path("credential").path("value").asText())
                        .isEqualTo("synthetic-token-42");
                assertThat(command.arguments()).noneMatch(a -> a.contains("synthetic-token-42"));
                assertThat(Files.readString(dir.resolve("bridge.args")))
                        .doesNotContain("synthetic-token-42");
                assertThat(command.toString()).doesNotContain("synthetic-token-42");
            }
        }
        // an asset without a reference stays anonymous even when a placement is configured
        try (var context = context(asset(null), 1200);
                var command = adapter.prepare(context)) {
            JsonNode job = new ObjectMapper().readTree(command.input());
            assertThat(job.has("role")).isFalse();
            assertThat(job.has("credential")).isFalse();
        }
    }

    @Test
    void configurationIsTrustedAndExplicit() {
        assertThatThrownBy(() -> configured(Path.of("java"), "2.17.0", Map.of("GET /a", "a")))
                .hasMessageContaining("absolute");
        assertThatThrownBy(
                        () -> configured(Path.of("/usr/bin/java"), "2.17.0", Map.of("POST /o", "o")))
                .hasMessageContaining("read-only");
        assertThatThrownBy(
                        () ->
                                configured(
                                        Path.of("/usr/bin/java"),
                                        "2.17.0",
                                        Map.of("GET /a", ZapAuditAdapter.SCAN_RUN)))
                .hasMessageContaining("distinct");
        assertThatThrownBy(() -> configured(Path.of("/usr/bin/java"), "latest", Map.of("GET /a", "a")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(adapter(10).toString()).doesNotContain("/opt/app", "docker");
    }
}
