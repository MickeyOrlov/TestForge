package io.testforge.example;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import io.testforge.api.discovery.TestForgeApiDiscoveryAutoConfiguration;
import io.testforge.testgen.EmitReport;
import io.testforge.testgen.JavaJunitEmitter;
import io.testforge.testgen.TestForgeTestgenAutoConfiguration;
import io.testforge.testgen.TestModel;
import io.testforge.testgen.TestModelJson;
import io.testforge.testgen.TestgenReport;
import io.testforge.testgen.TestgenRunner;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * OpenAPI → test model → a JUnit test over the TestForge modules → compiled →
 * run in its own JVM against the generated WireMock mock, offline.
 *
 * <p>Generated is not verified: the first run fails on its review markers. A
 * person then fills in what the document cannot say — the statuses the system
 * must answer, and that the task read back is the one created — and the same
 * chain passes.
 */
class TestGenerationExampleTest {

    private static final Path OUTPUT = Path.of("build/testgen/example");
    private static final String PACKAGE = "io.testforge.generated.tests";
    private static final String TEST_CLASS = PACKAGE + ".TasksLifecycleTest";
    private static final String OWNER_TOKEN = "example-only-owner-token";

    @BeforeEach
    void clean() throws IOException {
        delete(OUTPUT);
    }

    @Test
    void aGeneratedTestCompilesFailsOnItsReviewMarkersAndPassesOnceReviewed() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        TestForgeApiDiscoveryAutoConfiguration.class, TestForgeTestgenAutoConfiguration.class))
                .withPropertyValues(
                        "forge.testgen.enabled=true",
                        "forge.testgen.output-dir=" + OUTPUT,
                        "forge.testgen.base-package=" + PACKAGE,
                        "forge.testgen.role=owner",
                        "forge.api-discovery.specs.tasks.location=classpath:/openapi/write-chain-demo.yaml")
                .run(context -> {
                    TestgenReport report = context.getBean(TestgenRunner.class).assertGenerated();
                    TestgenReport.Spec spec = report.specs().getFirst();
                    // the target's own check ran: javac compiled the generated sources
                    assertThat(spec.emit().compiled()).isTrue();
                    assertThat(spec.review()).isEqualTo("needs_review");

                    Run unreviewed = run(Path.of(spec.emit().outputDir()), Path.of(spec.emit().classesDir()));

                    assertThat(unreviewed.exitCode()).as("a draft never passes").isNotZero();
                    assertThat(unreviewed.junitXml()).contains(JavaJunitEmitter.REVIEW_MARKER
                            + " expected status of POST /api/v1/tasks (documented: 201)");
                    // the create reached the mock before the marker stopped the test, and the cleanup still ran
                    assertThat(unreviewed.calls()).containsExactly("POST /api/v1/tasks", "DELETE /api/v1/tasks/id-1");

                    TestModel reviewed = review(TestModelJson.read(Path.of(spec.model())));
                    assertThat(reviewed.review().status()).isEqualTo("ready");
                    EmitReport emitted = new JavaJunitEmitter(PACKAGE).emit(reviewed, OUTPUT.resolve("reviewed"));
                    assertThat(emitted.compiled()).as(String.join("\n", emitted.errors())).isTrue();

                    Run passing = run(Path.of(emitted.outputDir()), Path.of(emitted.classesDir()));

                    assertThat(passing.exitCode()).as(passing.junitXml()).isZero();
                    assertThat(passing.calls()).containsExactly(
                            "POST /api/v1/tasks", "GET /api/v1/tasks/id-1", "DELETE /api/v1/tasks/id-1");
                    // the role's token came from the environment, never from a generated file
                    assertThat(passing.authorization()).containsOnly("Bearer " + OWNER_TOKEN);
                    try (Stream<Path> files = Files.walk(OUTPUT)) {
                        for (Path file : files.filter(Files::isRegularFile)
                                .filter(f -> !f.toString().endsWith(".log")).toList()) {
                            assertThat(Files.readAllBytes(file)).asString().doesNotContain(OWNER_TOKEN);
                        }
                    }
                });
    }

    /** What a reviewer supplies: the documented statuses become expectations, and the read returns the created id. */
    private static TestModel review(TestModel draft) {
        ObjectNode tree = (ObjectNode) TestModelJson.tree(draft);
        for (JsonNode check : tree.withArray("checks")) {
            var expected = ((ObjectNode) check).putArray("expectedStatuses");
            check.path("documentedStatuses").forEach(status -> expected.add(status.asInt()));
            if (check.path("step").asText().endsWith(".1")) {
                ((ObjectNode) check).putArray("invariants").addObject()
                        .put("pointer", "/id").put("equalsCapture", "taskId");
            }
        }
        return TestModelJson.read(tree).reassessed();
    }

    private record Run(int exitCode, String junitXml, List<String> calls, List<String> authorization) {
    }

    /** The generated test in its own JVM, as a team's build starts it: target, run id and token from the environment. */
    private static Run run(Path project, Path classes) throws Exception {
        WireMockServer mock = new WireMockServer(WireMockConfiguration.options()
                .dynamicPort()
                .bindAddress("127.0.0.1")
                .usingFilesUnderDirectory(project.resolve("generated/wiremock").toString()));
        mock.start();
        try {
            Path build = Files.createDirectories(project.resolve("build"));
            Path reports = build.resolve("test-results");
            String classpath = String.join(File.pathSeparator, classes.toAbsolutePath().toString(),
                    project.resolve("src/test/resources").toAbsolutePath().toString(),
                    System.getProperty("java.class.path"));
            ProcessBuilder process = new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", classpath,
                    "org.junit.platform.console.ConsoleLauncher", "execute",
                    "--select-class", TEST_CLASS,
                    "--reports-dir", reports.toAbsolutePath().toString(),
                    "--disable-banner", "--details=none")
                    // anything a listener on the classpath writes stays inside the generated project
                    .directory(project.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(build.resolve("run.log").toFile());
            process.environment().put("TESTFORGE_BASE_URL", "http://127.0.0.1:" + mock.port());
            process.environment().put("TESTFORGE_RUN_ID", "testgen-example");
            process.environment().put("TESTFORGE_ROLE_OWNER_TOKEN", OWNER_TOKEN);
            Process started = process.start();
            if (!started.waitFor(120, TimeUnit.SECONDS)) {
                started.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
                throw new AssertionError("the generated test did not finish within 120 s; see "
                        + build.resolve("run.log"));
            }
            StringBuilder xml = new StringBuilder();
            try (Stream<Path> files = Files.list(reports)) {
                for (Path file : files.filter(f -> f.getFileName().toString().endsWith(".xml")).toList()) {
                    xml.append(Files.readString(file));
                }
            }
            assertThat(xml).as("JUnit XML of the run; see " + build.resolve("run.log")).isNotEmpty();
            // WireMock lists the newest first
            List<ServeEvent> events = new ArrayList<>(mock.getAllServeEvents());
            Collections.reverse(events);
            return new Run(started.exitValue(), xml.toString(),
                    events.stream().map(e -> e.getRequest().getMethod() + " " + e.getRequest().getUrl()).toList(),
                    events.stream().map(e -> e.getRequest().getHeader("Authorization")).toList());
        } finally {
            mock.stop();
        }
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
