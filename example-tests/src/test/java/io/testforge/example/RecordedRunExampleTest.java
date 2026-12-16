package io.testforge.example;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import io.testforge.quality.QualityDimension;
import io.testforge.quality.QualityProperties;
import io.testforge.quality.QualityReport;
import io.testforge.quality.QualityRunner;
import io.testforge.quality.QualityStatus;
import io.testforge.run.TestforgeRun;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;

/**
 * R1 of #187: the same four API tests, once as a Java suite on the modules and once with no TestForge code at all,
 * run through {@code testforge run} and its recording proxy, are judged with the same numbers.
 *
 * <p>The service is a WireMock stub with the faults a gate should see: a response without a documented required
 * field (contracts), a 500 the test expects (reliability), a stack trace in an error body and no nosniff header
 * (security), an operation no test calls (api-coverage), and a test that fails (functional).
 */
class RecordedRunExampleTest {

    private static final Path WORK = Path.of("build/recorded-run");
    private static final Path RESOURCES = Path.of("src/test/resources/recorded-run");
    private static final Path SPEC = Path.of("src/test/resources/openapi/write-chain-demo.yaml");
    /** What the recording proxy turns into reports: these are judged the same way in both runs. */
    private static final List<String> TRAFFIC = List.of(QualityDimension.RELIABILITY, QualityDimension.CONTRACTS,
            QualityDimension.API_COVERAGE, QualityDimension.SECURITY);

    @Test
    void aSuiteWithoutTestForgeIsJudgedWithTheSameNumbersAsTheJavaRunOfTheSameTests() throws Exception {
        delete(WORK);
        Path artifacts = Files.createDirectories(WORK.resolve("artifacts")).toAbsolutePath();
        WireMockServer service = service();
        try {
            Path javaResults = javaRun(service, artifacts);
            TestforgeRun.Result recorded = recordedRun(service, artifacts);

            assertThat(recorded.exitCode()).as("one of the four tests fails").isEqualTo(1);
            assertThat(recorded.exchanges()).isEqualTo(4);
            assertThat(recorded.measured())
                    .containsExactly("http-summary", "contract-guard", "api-coverage", "security", "junit");

            QualityReport java = judge(javaResults, artifacts, "java");
            QualityReport foreign = judge(recorded.junitDirectory(), artifacts, recorded.runId());

            assertThat(verdicts(foreign)).as("every dimension, status and score")
                    .isEqualTo(verdicts(java));
            for (String dimension : TRAFFIC) {
                assertThat(foreign.dimension(dimension).orElseThrow().issues()).as(dimension)
                        .isEqualTo(java.dimension(dimension).orElseThrow().issues())
                        .isNotEmpty();
            }
            assertThat(foreign.dimension(QualityDimension.FUNCTIONAL).orElseThrow().status())
                    .isEqualTo(QualityStatus.FAIL);
            assertThat(foreign.dimension(QualityDimension.API_COVERAGE).orElseThrow().issues())
                    .containsExactly("tasks DELETE /api/v1/tasks/{taskId}");
        } finally {
            service.stop();
        }
    }

    private static WireMockServer service() {
        WireMockServer service = new WireMockServer(WireMockConfiguration.options().dynamicPort()
                .bindAddress("127.0.0.1"));
        service.start();
        service.stubFor(post(urlPathEqualTo("/api/v1/tasks")).willReturn(aResponse().withStatus(201)
                .withHeader("Content-Type", "application/json").withBody("{\"id\":\"t-1\",\"title\":\"write\"}")));
        // the document says a task has a title
        service.stubFor(get(urlPathEqualTo("/api/v1/tasks/t-1")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("{\"id\":\"t-1\"}")));
        service.stubFor(get(urlPathEqualTo("/api/v1/tasks/missing")).willReturn(aResponse().withStatus(404)));
        service.stubFor(get(urlPathEqualTo("/api/v1/tasks/boom")).willReturn(aResponse().withStatus(500)
                .withHeader("Content-Type", "text/plain")
                .withBody("java.lang.IllegalStateException: boom\n\tat io.acme.Tasks.boom(Tasks.java:12)")));
        return service;
    }

    /** The Java suite, compiled from its source and started in its own JVM, as a team's build would. */
    private static Path javaRun(WireMockServer service, Path artifacts) throws Exception {
        Path work = Files.createDirectories(WORK.resolve("java")).toAbsolutePath();
        Path classes = Files.createDirectories(work.resolve("classes"));
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        int compiled = javac.run(null, null, null, "-d", classes.toString(), "-cp",
                System.getProperty("java.class.path"), "-proc:none", "-parameters",
                RESOURCES.resolve("java/TasksJavaTests.java").toString());
        assertThat(compiled).as("the Java suite compiles").isZero();
        Path results = work.resolve("test-results");
        ProcessBuilder process = new ProcessBuilder(java(), "-cp",
                classes + File.pathSeparator + System.getProperty("java.class.path"),
                "org.junit.platform.console.ConsoleLauncher", "execute",
                "--select-class", "recorded.TasksJavaTests",
                "--reports-dir", results.toString(), "--disable-banner", "--details=none")
                .directory(work.toFile())
                .redirectErrorStream(true)
                .redirectOutput(work.resolve("run.log").toFile());
        process.environment().putAll(Map.of(
                "TESTFORGE_BASE_URL", "http://127.0.0.1:" + service.port(),
                "TESTFORGE_RUN_ID", "java",
                "TESTFORGE_ARTIFACTS", artifacts.toString(),
                "TESTFORGE_SPEC", SPEC.toAbsolutePath().toString()));
        Process started = process.start();
        if (!started.waitFor(180, TimeUnit.SECONDS)) {
            started.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            throw new AssertionError("the Java suite did not finish within 180 s; see " + work.resolve("run.log"));
        }
        assertThat(started.exitValue()).as("one test fails; see " + work.resolve("run.log")).isEqualTo(1);
        assertThat(artifacts.resolve("java/manifest.json")).as("the Java run's index").exists();
        return results;
    }

    /** The same tests with no TestForge code, through testforge run: a job of the project's testforge.yml. */
    private static TestforgeRun.Result recordedRun(WireMockServer service, Path artifacts) throws Exception {
        Path project = Files.createDirectories(WORK.resolve("project")).toAbsolutePath();
        Files.copy(RESOURCES.resolve("foreign/TasksTests.java"), project.resolve("TasksTests.java"));
        String upstream = "http://127.0.0.1:" + service.port();
        Files.writeString(project.resolve("testforge.yml"), """
                jobs:
                  tasks:
                    title: Task API tests without TestForge
                    kind: command
                    traffic: active
                    targets: ["%s"]
                    command: ["%s", "TasksTests.java"]
                    timeout: 3m
                    run:
                      upstream: %s
                      junit: [build/test-results]
                      settings: testforge-run.yml
                """.formatted(upstream, java(), upstream));
        // the same forge.* keys the Java suite sets
        Files.writeString(project.resolve("testforge-run.yml"), """
                forge:
                  api-discovery.specs.tasks.location: %s
                  contract-guard.enabled: true
                  security.passive.enabled: true
                """.formatted(SPEC.toAbsolutePath()));
        return new TestforgeRun(project, artifacts, System.out).run("tasks", "recorded");
    }

    private static QualityReport judge(Path junit, Path artifacts, String runId) {
        return new QualityRunner(new QualityProperties(true, List.of(junit.toString()), artifacts.toString(), runId,
                WORK.resolve("quality-" + runId).toString(), null, null, null, null, null), new ObjectMapper(), null)
                .run();
    }

    /** Dimension → status and score: what the gate decides on. */
    private static Map<String, String> verdicts(QualityReport report) {
        Map<String, String> verdicts = new TreeMap<>();
        report.dimensions().forEach(d -> verdicts.put(d.name(), d.status() + " " + d.score()));
        return verdicts;
    }

    private static String java() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    private static void delete(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(path)) {
            for (Path file : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }
}
