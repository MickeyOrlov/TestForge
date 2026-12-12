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
class NmapAuditAdapterTest {
    @TempDir Path dir;

    private static NmapAuditAdapter adapter(int timeBudgetSeconds) {
        return new NmapAuditAdapter(
                Path.of("/usr/bin/java"),
                List.of(Path.of("/opt/app/lib/module-security-audit.jar")),
                Path.of("/opt/homebrew/bin/nmap"),
                "7.993",
                Set.of(443, 80),
                timeBudgetSeconds);
    }

    private SecurityAuditExecutionContext context(Asset asset, long seconds) {
        return new SecurityAuditExecutionContext(
                asset,
                dir,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds),
                new SecurityAuditCancellation());
    }

    private static Asset host(String location, Layer layer, List<Integer> ports, String credentialRef) {
        return new Asset("edge-host", layer, TargetKind.HOST, location, ports, null, credentialRef);
    }

    @Test
    void preparesTheBridgeForOneLiteralAddressAndItsExplicitPorts() throws Exception {
        var asset = host("192.0.2.10", Layer.NETWORK, List.of(8443, 22, 443), null);
        try (var command = adapter(120).prepare(context(asset, 900))) {
            assertThat(command.executable()).isEqualTo(Path.of("/usr/bin/java"));
            assertThat(command.arguments())
                    .containsExactly(
                            "-Xmx512m", "@" + dir.resolve("bridge.args"), NmapAuditAdapter.BRIDGE);
            assertThat(Files.readString(dir.resolve("bridge.args")))
                    .isEqualTo("-cp \"/opt/app/lib/module-security-audit.jar\"\n");
            assertThat(command.targetAliases()).isEqualTo(Map.of("host", "host"));
            JsonNode job = new ObjectMapper().readTree(command.input());
            assertThat(job.size()).isEqualTo(6);
            assertThat(job.path("address").asText()).isEqualTo("192.0.2.10");
            assertThat(job.path("ports").toString()).isEqualTo("[22,443,8443]");
            assertThat(job.path("exposedPorts").toString()).isEqualTo("[80,443]");
            assertThat(job.path("nmap").asText()).isEqualTo("/opt/homebrew/bin/nmap");
            assertThat(job.path("version").asText()).isEqualTo("7.993");
            assertThat(job.path("timeBudgetSeconds").asInt()).isEqualTo(120);
            assertThat(command.toString()).doesNotContain("192.0.2.10");
        }
        try (var command =
                adapter(120).prepare(context(host("[::1]", Layer.NETWORK, List.of(22), null), 900))) {
            assertThat(new ObjectMapper().readTree(command.input()).path("address").asText())
                    .isEqualTo("0:0:0:0:0:0:0:1");
        }
    }

    @Test
    void theRunBudgetLeavesTimeForCleanup() throws Exception {
        var asset = host("192.0.2.10", Layer.NETWORK, List.of(22), null);
        try (var command = adapter(600).prepare(context(asset, 100))) {
            assertThat(new ObjectMapper().readTree(command.input()).path("timeBudgetSeconds").asInt())
                    .isBetween(68, 70);
        }
        assertThatThrownBy(() -> adapter(600).prepare(context(asset, 20)))
                .hasMessageContaining("does not fit");
    }

    @Test
    void refusesWhatNmapMayNotScan() {
        for (var asset :
                List.of(
                        host("edge.example.test", Layer.NETWORK, List.of(22), null),
                        host("224.0.0.1", Layer.NETWORK, List.of(22), null),
                        host("0.0.0.0", Layer.NETWORK, List.of(22), null),
                        host("255.255.255.255", Layer.NETWORK, List.of(22), null),
                        host("192.0.2.10", Layer.SERVICES, List.of(22), null),
                        host("192.0.2.10", Layer.NETWORK, List.of(), null),
                        host("192.0.2.10", Layer.NETWORK, List.of(22), "edge-secret")))
            assertThatThrownBy(() -> adapter(120).prepare(context(asset, 900)))
                    .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () ->
                                adapter(120)
                                        .prepare(
                                                context(
                                                        host("edge.example.test", Layer.NETWORK, List.of(22), null),
                                                        900)))
                .hasMessageContaining("DNS names are refused");
    }

    @Test
    void validatesTrustedConfiguration() {
        Path java = Path.of("/usr/bin/java"), nmap = Path.of("/opt/homebrew/bin/nmap");
        List<Path> cp = List.of(Path.of("/opt/app/lib/module-security-audit.jar"));
        assertThatThrownBy(() -> new NmapAuditAdapter(java, cp, nmap, "latest", Set.of(), 120))
                .hasMessageContaining("exact release");
        assertThatThrownBy(() -> new NmapAuditAdapter(java, cp, Path.of("nmap"), "7.993", Set.of(), 120))
                .hasMessageContaining("absolute");
        assertThatThrownBy(() -> new NmapAuditAdapter(java, cp, nmap, "7.993", Set.of(0), 120))
                .hasMessageContaining("exposed ports");
        assertThatThrownBy(() -> new NmapAuditAdapter(java, cp, nmap, "7.993", Set.of(), 601))
                .hasMessageContaining("time budget");
        assertThat(new NmapAuditAdapter(java, cp, nmap, "7.993", Set.of(), 120).toString())
                .isEqualTo("NmapAuditAdapter[7.993,redacted]");
    }
}
