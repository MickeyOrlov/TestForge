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
class TrivyAuditAdapterTest {
    private static final String IMAGE =
            "ghcr.io/aquasecurity/trivy@sha256:"
                    + "790fd66d1697395d8693d1acaa1ea702406a20f109b6fc7bac8db623eca6c06c";
    private static final String ALPINE =
            "docker.io/library/alpine@sha256:451eee8bedcb2f029756dc3e9d73bab0e7943c1ac55cff3a4861c52a0fdd3e98";

    @TempDir Path dir;

    private static TrivyAuditAdapter adapter(int timeBudgetSeconds) {
        return new TrivyAuditAdapter(
                Path.of("/usr/bin/java"),
                List.of(Path.of("/opt/app/lib/module-security-audit.jar")),
                Path.of("/usr/local/bin/docker"),
                IMAGE,
                "0.76.1",
                Path.of("/var/cache/trivy"),
                48,
                Set.of("high", "critical"),
                timeBudgetSeconds);
    }

    private SecurityAuditExecutionContext context(Asset asset, long seconds) {
        return new SecurityAuditExecutionContext(
                asset,
                dir,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds),
                new SecurityAuditCancellation());
    }

    private Asset repository(String credentialRef) throws Exception {
        Path repo = Files.createDirectories(dir.resolve("repo"));
        return new Asset(
                "service-repo",
                Layer.SERVICES,
                TargetKind.REPOSITORY,
                repo.toString(),
                null,
                null,
                credentialRef);
    }

    @Test
    void preparesTheBridgeWithAJobAndASingleTarget() throws Exception {
        try (var command = adapter(300).prepare(context(repository(null), 600))) {
            assertThat(command.executable()).isEqualTo(Path.of("/usr/bin/java"));
            assertThat(command.arguments())
                    .containsExactly(
                            "-Xmx512m", "@" + dir.resolve("bridge.args"), TrivyAuditAdapter.BRIDGE);
            assertThat(Files.readString(dir.resolve("bridge.args")))
                    .isEqualTo("-cp \"/opt/app/lib/module-security-audit.jar\"\n");
            assertThat(command.targetAliases()).isEqualTo(Map.of("artifact", "artifact"));
            JsonNode job = new ObjectMapper().readTree(command.input());
            assertThat(job.path("kind").asText()).isEqualTo("REPOSITORY");
            assertThat(job.path("location").asText()).isEqualTo(dir.resolve("repo").toString());
            assertThat(job.path("image").asText()).isEqualTo(IMAGE);
            assertThat(job.path("version").asText()).isEqualTo("0.76.1");
            assertThat(job.path("cacheDir").asText()).isEqualTo("/var/cache/trivy");
            assertThat(job.path("workDir").asText()).isEqualTo(dir.toString());
            assertThat(job.path("failOn").toString()).isEqualTo("[\"critical\",\"high\"]");
            assertThat(job.path("timeBudgetSeconds").asInt()).isEqualTo(300);
            assertThat(command.toString()).doesNotContain("repo");
        }
    }

    @Test
    void theScanBudgetLeavesTimeForCleanup() throws Exception {
        try (var command = adapter(300).prepare(context(repository(null), 200))) {
            assertThat(new ObjectMapper().readTree(command.input()).path("timeBudgetSeconds").asInt())
                    .isBetween(138, 140);
        }
        assertThatThrownBy(() -> adapter(300).prepare(context(repository(null), 30)))
                .hasMessageContaining("does not fit");
    }

    @Test
    void imagesPassTheirDigestReference() throws Exception {
        var image =
                new Asset("service-image", Layer.SERVICES, TargetKind.IMAGE, ALPINE, null, null, null);
        try (var command = adapter(60).prepare(context(image, 600))) {
            JsonNode job = new ObjectMapper().readTree(command.input());
            assertThat(job.path("kind").asText()).isEqualTo("IMAGE");
            assertThat(job.path("location").asText()).isEqualTo(ALPINE);
        }
    }

    @Test
    void refusesWhatItCannotScanHonestly() throws Exception {
        var url =
                new Asset(
                        "web", Layer.SERVICES, TargetKind.URL, "https://example.test", null, null, null);
        assertThatThrownBy(() -> adapter(60).prepare(context(url, 600)))
                .hasMessageContaining("images and repositories");
        assertThatThrownBy(() -> adapter(60).prepare(context(repository("registry-token"), 600)))
                .hasMessageContaining("credentials");
        var missing =
                new Asset(
                        "gone",
                        Layer.SERVICES,
                        TargetKind.REPOSITORY,
                        dir.resolve("absent").toString(),
                        null,
                        null,
                        null);
        assertThatThrownBy(() -> adapter(60).prepare(context(missing, 600)))
                .hasMessageContaining("not a local directory");
    }

    @Test
    void configurationIsValidated() {
        Path java = Path.of("/usr/bin/java"), docker = Path.of("/usr/local/bin/docker");
        List<Path> cp = List.of(Path.of("/a.jar"));
        Path db = Path.of("/var/cache/trivy");
        Set<String> failOn = Set.of("critical");
        assertThatThrownBy(
                        () ->
                                new TrivyAuditAdapter(
                                        java, cp, docker, "aquasec/trivy:latest", "0.76.1", db, 48,
                                        failOn, 60))
                .hasMessageContaining("pinned by digest");
        assertThatThrownBy(
                        () ->
                                new TrivyAuditAdapter(
                                        java, cp, docker, IMAGE, "latest", db, 48, failOn, 60))
                .hasMessageContaining("exact release");
        assertThatThrownBy(
                        () ->
                                new TrivyAuditAdapter(
                                        java, cp, docker, IMAGE, "0.76.1", Path.of("cache"), 48,
                                        failOn, 60))
                .hasMessageContaining("absolute plain path");
        assertThatThrownBy(
                        () ->
                                new TrivyAuditAdapter(
                                        java, cp, docker, IMAGE, "0.76.1", db, 0, failOn, 60))
                .hasMessageContaining("age limit");
        assertThatThrownBy(
                        () ->
                                new TrivyAuditAdapter(
                                        java, cp, docker, IMAGE, "0.76.1", db, 48,
                                        Set.of("severe"), 60))
                .hasMessageContaining("severities");
        assertThatThrownBy(
                        () ->
                                new TrivyAuditAdapter(
                                        Path.of("java"), cp, docker, IMAGE, "0.76.1", db, 48,
                                        failOn, 60))
                .hasMessageContaining("absolute paths");
        assertThat(adapter(60).toString()).isEqualTo("TrivyAuditAdapter[0.76.1,redacted]");
    }
}
