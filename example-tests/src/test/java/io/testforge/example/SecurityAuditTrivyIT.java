package io.testforge.example;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.testforge.security.audit.SecurityAuditExecution;
import io.testforge.security.audit.SecurityAuditExecutor;
import io.testforge.security.audit.SecurityAuditProfile.Engine;
import io.testforge.security.audit.SecurityAuditProfiles;
import io.testforge.security.audit.TestForgeSecurityAuditAutoConfiguration;
import io.testforge.security.audit.TrivyAuditAdapter;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Stage 5 acceptance: the real pinned Trivy, started by the audit executor through the bridge, on
 * owned fixtures only. Two repositories differ by a planted defect of each kind (a vulnerable
 * dependency, a root Dockerfile, a token in a script); three images are scanned from the local
 * daemon: a current one, an end-of-life one and one that is not there. Needs Docker and the pinned
 * Trivy image already pulled. The test fills {@code build/trivy-cache} with the vulnerability
 * database once (about 2 GB) and pulls the two public alpine fixtures by digest; the adapter itself
 * never touches the network.
 */
@Tag("trivy")
class SecurityAuditTrivyIT {
    private static final String TRIVY =
            "ghcr.io/aquasecurity/trivy@sha256:"
                    + "790fd66d1697395d8693d1acaa1ea702406a20f109b6fc7bac8db623eca6c06c";
    private static final String CURRENT =
            "docker.io/library/alpine@sha256:469c9ea410b9215eaee7976ba6c0639039b444be8e5d638f7abbada189971eb2";
    private static final String END_OF_LIFE =
            "docker.io/library/alpine@sha256:451eee8bedcb2f029756dc3e9d73bab0e7943c1ac55cff3a4861c52a0fdd3e98";
    private static final String ABSENT = "docker.io/library/alpine@sha256:" + "0".repeat(64);
    /** Shaped like a GitHub token so Trivy's rule matches; it is not a credential of anything. */
    private static final String PLANTED_TOKEN = "ghp_" + "a1B2c3D4e5F6g7H8i9J0k1L2m3N4o5P6q7R8";

    @Test
    void theRealTrivyTellsBrokenFromFixedAndNeverPassesWhatItCouldNotJudge(
            @TempDir Path temporary) throws Exception {
        Path dir = temporary.toRealPath();
        Path cache = Path.of("build/trivy-cache").toAbsolutePath().normalize();
        prepareFixtures(cache);
        Path broken = repository(dir.resolve("broken"), true);
        Path fixed = repository(dir.resolve("fixed"), false);
        var assets = new ArrayList<String>();
        assets.add(asset("repo-broken", "REPOSITORY", broken.toString()));
        assets.add(asset("repo-fixed", "REPOSITORY", fixed.toString()));
        assets.add(asset("image-current", "IMAGE", CURRENT));
        assets.add(asset("image-eol", "IMAGE", END_OF_LIFE));
        assets.add(asset("image-absent", "IMAGE", ABSENT));
        var profile =
                SecurityAuditProfiles.parse(
                        """
                        {"id":"trivy-acceptance","environment":"LOCAL","allowedHosts":["docker.io"],
                         "assets":[%s],
                         "engines":[{"engine":"TRIVY","enabled":true,"version":"0.76.1"}],
                         "budget":{"maxRequests":1,"timeoutSeconds":1500,"maxConcurrent":1}}
                        """
                                .formatted(String.join(",", assets)));
        var adapter =
                new TrivyAuditAdapter(
                        Path.of(System.getProperty("java.home"), "bin", "java").toRealPath(),
                        Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                                .map(p -> Path.of(p).toAbsolutePath())
                                .toList(),
                        docker(),
                        TRIVY,
                        "0.76.1",
                        cache,
                        72,
                        Set.of("critical", "high"),
                        240);
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TestForgeSecurityAuditAutoConfiguration.class))
                .withBean("trivyAdapter", TrivyAuditAdapter.class, () -> adapter)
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
                            String text = report.toString();
                            Path evidence = Path.of("build/security-audit-trivy-it.json");
                            Files.createDirectories(evidence.getParent());
                            Files.writeString(evidence, report.toPrettyString());
                            assertThat(receipt.attempts())
                                    .hasSize(5)
                                    .allSatisfy(
                                            a -> {
                                                assertThat(a.engine()).isEqualTo(Engine.TRIVY);
                                                assertThat(a.outcome())
                                                        .isEqualTo(
                                                                SecurityAuditExecution.Outcome.SUCCESS);
                                                assertThat(a.cleanupComplete()).isTrue();
                                            });
                            Map<String, JsonNode> jobs = new LinkedHashMap<>();
                            report.path("assessment")
                                    .path("jobs")
                                    .forEach(
                                            j -> {
                                                if (j.path("engine").asText().equals("TRIVY"))
                                                    jobs.put(j.path("asset").asText(), j);
                                            });

                            // the repositories differ by exactly the planted defects
                            List<String> planted =
                                    List.of(
                                            "trivy-cve-2019-14234-django artifact",
                                            "trivy-config-ds-0002 artifact",
                                            "trivy-secret-github-pat artifact");
                            assertThat(findings(jobs.get("repo-broken"))).containsAll(planted);
                            assertThat(findings(jobs.get("repo-fixed")))
                                    .doesNotContainAnyElementsOf(planted)
                                    .noneMatch(f -> f.startsWith("trivy-secret-"));
                            for (String id : List.of("repo-broken", "repo-fixed")) {
                                assertThat(jobs.get(id).path("status").asText()).isEqualTo("MEASURED");
                                assertThat(coverage(jobs.get(id)))
                                        .containsExactly(
                                                "trivy-vuln measured",
                                                "trivy-misconfig measured",
                                                "trivy-secret measured");
                            }
                            assertThat(jobs.get("repo-broken").path("security").path("healthy").asBoolean())
                                    .isFalse();

                            // a current image is measured; an end-of-life one is not, whatever it shows
                            assertThat(coverage(jobs.get("image-current")))
                                    .containsExactly("trivy-vuln measured", "trivy-secret measured");
                            assertThat(jobs.get("image-eol").path("status").asText())
                                    .isEqualTo("INCOMPLETE");
                            assertThat(coverage(jobs.get("image-eol")))
                                    .contains("trivy-vuln not_measured");

                            // an image that is not there is not pulled and not passed
                            assertThat(jobs.get("image-absent").path("status").asText())
                                    .isEqualTo("INCOMPLETE");
                            assertThat(findings(jobs.get("image-absent"))).isEmpty();
                            assertThat(coverage(jobs.get("image-absent")))
                                    .allMatch(r -> r.endsWith(" not_measured"));
                            assertThat(run(List.of(docker().toString(), "image", "inspect", ABSENT)))
                                    .as("never pulled")
                                    .isNotZero();

                            assertThat(receipt.assessment().complete()).isFalse();
                            assertThat(text)
                                    .doesNotContain(PLANTED_TOKEN)
                                    .doesNotContain("deploy.sh")
                                    .doesNotContain(dir.toString());
                        });
        assertThat(
                        output(
                                List.of(
                                        docker().toString(),
                                        "ps",
                                        "-aq",
                                        "--filter",
                                        "name=testforge-trivy")))
                .as("no scan container is left behind")
                .isBlank();
    }

    private static String asset(String id, String kind, String location) {
        return """
                {"id":"%s","layer":"SERVICES","kind":"%s","location":"%s"}
                """
                .formatted(id, kind, location);
    }

    private static Path repository(Path root, boolean broken) throws Exception {
        Files.createDirectories(root);
        Files.writeString(
                root.resolve("requirements.txt"),
                broken ? "Django==2.2.0\nrequests==2.19.0\n" : "Django==5.2.9\nrequests==2.32.5\n");
        Files.writeString(
                root.resolve("Dockerfile"),
                broken
                        ? "FROM alpine:3.20\nRUN echo hi\n"
                        : "FROM alpine:3.20\nRUN adduser -D app\nUSER app\nHEALTHCHECK CMD true\n");
        Files.writeString(
                root.resolve("deploy.sh"),
                broken
                        ? "export GITHUB_TOKEN=" + PLANTED_TOKEN + "\n"
                        : "export GITHUB_TOKEN=\"$(cat /run/secrets/token)\"\n");
        return root;
    }

    /** Test setup, not the adapter: the database download and the two public image fixtures. */
    private static void prepareFixtures(Path cache) throws Exception {
        String docker = docker().toString();
        assertThat(run(List.of(docker, "image", "inspect", TRIVY)))
                .as("pull %s first", TRIVY)
                .isZero();
        if (!Files.isRegularFile(cache.resolve("db/trivy.db"))) {
            Files.createDirectories(cache);
            assertThat(
                            run(
                                    List.of(
                                            docker, "run", "--rm", "--pull", "never",
                                            "--mount", "type=bind,source=" + cache + ",target=/cache",
                                            TRIVY, "--cache-dir", "/cache", "image",
                                            "--download-db-only", "--quiet")))
                    .isZero();
        }
        for (String image : List.of(CURRENT, END_OF_LIFE))
            if (run(List.of(docker, "image", "inspect", image)) != 0)
                assertThat(run(List.of(docker, "pull", "-q", image))).isZero();
    }

    private static int run(List<String> command) throws Exception {
        Process process =
                new ProcessBuilder(command)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
        if (!process.waitFor(15, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            return -1;
        }
        return process.exitValue();
    }

    private static String output(List<String> command) throws Exception {
        Process process =
                new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        process.waitFor(1, TimeUnit.MINUTES);
        return out;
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
                .forEach(r -> rows.add(r.path("check").asText() + " " + r.path("status").asText()));
        return rows;
    }

    private static Path docker() {
        for (String candidate :
                List.of("/usr/local/bin/docker", "/usr/bin/docker", "/opt/homebrew/bin/docker"))
            if (Files.isExecutable(Path.of(candidate))) return Path.of(candidate);
        throw new IllegalStateException("Docker CLI not found");
    }
}
