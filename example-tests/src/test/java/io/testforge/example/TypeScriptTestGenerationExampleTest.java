package io.testforge.example;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import io.testforge.api.discovery.TestForgeApiDiscoveryAutoConfiguration;
import io.testforge.quality.QualityDimension;
import io.testforge.quality.QualityProperties;
import io.testforge.quality.QualityReport;
import io.testforge.quality.QualityRunner;
import io.testforge.quality.QualityStatus;
import io.testforge.run.TestforgeRun;
import io.testforge.testgen.EmitReport;
import io.testforge.testgen.TestForgeTestgenAutoConfiguration;
import io.testforge.testgen.TestModel;
import io.testforge.testgen.TestModelJson;
import io.testforge.testgen.TestgenReport;
import io.testforge.testgen.TestgenRunner;
import io.testforge.testgen.TypeScriptPlaywrightEmitter;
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
 * E3 of #187: OpenAPI → test model → Playwright Test API tests in TypeScript, with no TestForge code in
 * TypeScript → the target's own check ({@code tsc --noEmit}, {@code playwright test --list}) → run against the
 * generated WireMock mock, offline → run through {@code testforge run} and judged.
 *
 * <p>The live part needs Node.js and a {@code node_modules} with {@code typescript}, {@code @playwright/test}
 * and {@code @types/node}, named by {@code TESTFORGE_NODE_MODULES} and linked into each generated project as
 * {@code npm install} would fill it. Without them it is skipped and says so; the generation still runs, and
 * its report says that the check could not.
 */
class TypeScriptTestGenerationExampleTest {

    private static final Path OUTPUT = Path.of("build/testgen/typescript-example");
    private static final Path SPEC = Path.of("src/test/resources/openapi/write-chain-demo.yaml");
    private static final String PROJECT = "tasks/" + TypeScriptPlaywrightEmitter.TARGET;
    private static final String TEST_FILE = "tests/tasks-lifecycle.spec.ts";
    private static final String OWNER_TOKEN = "example-only-owner-token";

    @BeforeEach
    void clean() throws IOException {
        delete(OUTPUT);
    }

    @Test
    void theGeneratorWritesAPlaywrightProjectAndSaysWhatItChecked() {
        generate(spec -> {
            EmitReport typescript = spec.emit(TypeScriptPlaywrightEmitter.TARGET);
            assertThat(typescript.healthy()).as(String.join("\n", typescript.errors())).isTrue();
            assertThat(typescript.written()).contains("package.json", "tsconfig.json", "playwright.config.ts",
                    "fixtures.ts", TEST_FILE);
            // no TestForge library in the target language: the tests import Playwright and Node only
            assertThat(read(Path.of(typescript.outputDir()).resolve(TEST_FILE)))
                    .doesNotContain("testforge.").contains("from \"../fixtures\"");
            if (typescript.compiled() == null) {
                assertThat(typescript.checkSkipped()).contains("not installed in node_modules");
            }
        });
    }

    @Test
    void aGeneratedSpecFailsOnItsReviewMarkersPassesOnceReviewedAndIsJudgedThroughTestforgeRun() throws Exception {
        assumeTrue(toolchain(), "node, or TESTFORGE_NODE_MODULES with typescript and @playwright/test, is missing");
        install(OUTPUT.resolve(PROJECT));
        Path[] draft = new Path[1];
        generate(spec -> {
            EmitReport typescript = spec.emit(TypeScriptPlaywrightEmitter.TARGET);
            // all of the check ran: the types of every file, then Playwright loading every spec
            assertThat(typescript.compiled()).as(String.join("\n", typescript.errors())).isTrue();
            assertThat(typescript.checks()).contains("playwright test --list");
            draft[0] = Path.of(typescript.outputDir());
        });

        WireMockServer mock = mock(draft[0]);
        try {
            Run unreviewed = playwright(draft[0], mock);

            assertThat(unreviewed.exitCode()).as("a draft never passes").isNotZero();
            assertThat(unreviewed.junitXml()).contains(TypeScriptPlaywrightEmitter.REVIEW_MARKER
                    + " expected status of POST /api/v1/tasks (documented: 201)");
            // the create reached the mock before the marker stopped the test, and the cleanup still ran
            assertThat(unreviewed.calls()).containsExactly("POST /api/v1/tasks", "DELETE /api/v1/tasks/id-1");
            assertThat(unreviewed.junitXml()).contains("the cleanup failed too");

            TestModel reviewed = review(TestModelJson.read(draft[0].resolve("generated/test-model.json")));
            assertThat(reviewed.review().status()).isEqualTo("ready");
            Path reviewedProject = OUTPUT.resolve("reviewed");
            install(reviewedProject);
            EmitReport emitted = new TypeScriptPlaywrightEmitter(true, null).emit(reviewed, reviewedProject);
            assertThat(emitted.compiled()).as(String.join("\n", emitted.errors())).isTrue();
            mock.resetRequests();

            Run passing = playwright(reviewedProject, mock);

            assertThat(passing.exitCode()).as(passing.junitXml()).isZero();
            assertThat(passing.calls()).containsExactly(
                    "POST /api/v1/tasks", "GET /api/v1/tasks/id-1", "DELETE /api/v1/tasks/id-1");
            // the role's token came from the environment, never from a generated file
            assertThat(passing.authorization()).containsOnly("Bearer " + OWNER_TOKEN);
            try (Stream<Path> files = Files.walk(OUTPUT)) {
                for (Path file : files.filter(Files::isRegularFile).toList()) {
                    assertThat(Files.readAllBytes(file)).asString().doesNotContain(OWNER_TOKEN);
                }
            }

            QualityReport judged = judgedRun(reviewed, mock);

            assertThat(judged.dimension(QualityDimension.FUNCTIONAL).orElseThrow().status())
                    .isEqualTo(QualityStatus.PASS);
            // the document's three operations were all called, and every answer held to the document
            assertThat(judged.dimension(QualityDimension.API_COVERAGE).orElseThrow().status())
                    .isEqualTo(QualityStatus.PASS);
            assertThat(judged.dimension(QualityDimension.CONTRACTS).orElseThrow().status())
                    .isEqualTo(QualityStatus.PASS);
            assertThat(judged.dimension(QualityDimension.SECURITY).orElseThrow().status())
                    .isNotEqualTo(QualityStatus.NOT_MEASURED);
        } finally {
            mock.stop();
        }
    }

    private interface SpecCheck {
        void accept(TestgenReport.Spec spec) throws Exception;
    }

    private static void generate(SpecCheck check) {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        TestForgeApiDiscoveryAutoConfiguration.class, TestForgeTestgenAutoConfiguration.class))
                .withPropertyValues(
                        "forge.testgen.enabled=true",
                        "forge.testgen.output-dir=" + OUTPUT,
                        "forge.testgen.targets=typescript-playwright",
                        "forge.testgen.role=owner",
                        "forge.api-discovery.specs.tasks.location=classpath:/openapi/write-chain-demo.yaml")
                .run(context -> {
                    TestgenReport report = context.getBean(TestgenRunner.class).assertGenerated();
                    TestgenReport.Spec spec = report.specs().getFirst();
                    assertThat(spec.review()).isEqualTo("needs_review");
                    assertThat(spec.emit(TypeScriptPlaywrightEmitter.TARGET)).isNotNull();
                    check.accept(spec);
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

    /**
     * The reviewed chain as a team runs it: a job of the project's testforge.yml, through the recording proxy to
     * the one allowlisted upstream, then judged by the quality gate from the run directory.
     */
    private static QualityReport judgedRun(TestModel reviewed, WireMockServer upstream) throws Exception {
        // no role here: the job inherits this JVM's environment, and a token never goes into testforge.yml
        ObjectNode tree = (ObjectNode) TestModelJson.tree(reviewed);
        tree.putArray("roles");
        tree.withArray("chains").forEach(chain -> ((ObjectNode) chain).remove("role"));
        Path project = OUTPUT.resolve("judged").toAbsolutePath();
        install(project);
        EmitReport emitted = new TypeScriptPlaywrightEmitter(true, null).emit(TestModelJson.read(tree), project);
        assertThat(emitted.compiled()).as(String.join("\n", emitted.errors())).isTrue();
        String url = "http://127.0.0.1:" + upstream.port();
        Files.writeString(project.resolve("testforge.yml"), """
                jobs:
                  tasks-playwright:
                    title: Generated Playwright tests of the task API
                    kind: command
                    traffic: active
                    targets: ["%s"]
                    command: ["node", "node_modules/@playwright/test/cli.js", "test"]
                    timeout: 3m
                    run:
                      upstream: %s
                      junit: [build/test-results]
                      settings: testforge-run.yml
                """.formatted(url, url));
        Files.writeString(project.resolve("testforge-run.yml"), """
                forge:
                  api-discovery.specs.tasks.location: %s
                  contract-guard.enabled: true
                  security.passive.enabled: true
                """.formatted(SPEC.toAbsolutePath()));
        Path artifacts = Files.createDirectories(OUTPUT.resolve("artifacts")).toAbsolutePath();
        TestforgeRun.Result run = new TestforgeRun(project, artifacts, System.out).run("tasks-playwright", "playwright");
        assertThat(run.exitCode()).as("the reviewed chain passes through the proxy").isZero();
        assertThat(run.exchanges()).isEqualTo(3);
        assertThat(run.junitFiles()).isEqualTo(1);
        return new QualityRunner(new QualityProperties(true, List.of(run.junitDirectory().toString()),
                artifacts.toString(), run.runId(), OUTPUT.resolve("quality").toString(), null, null, null, null, null),
                new ObjectMapper(), null).run();
    }

    private record Run(int exitCode, String junitXml, List<String> calls, List<String> authorization) {
    }

    private static WireMockServer mock(Path project) {
        WireMockServer mock = new WireMockServer(WireMockConfiguration.options()
                .dynamicPort()
                .bindAddress("127.0.0.1")
                .usingFilesUnderDirectory(project.resolve("generated/wiremock").toString()));
        mock.start();
        return mock;
    }

    /** Playwright Test in its own process, as a team's CI starts it: target, run id and token from the environment. */
    private static Run playwright(Path project, WireMockServer mock) throws Exception {
        Path build = Files.createDirectories(project.resolve("build"));
        Path xml = build.resolve("test-results/playwright.xml");
        ProcessBuilder process = new ProcessBuilder("node", "node_modules/@playwright/test/cli.js", "test")
                .directory(project.toFile())
                .redirectErrorStream(true)
                .redirectOutput(build.resolve("run.log").toFile());
        process.environment().put("TESTFORGE_BASE_URL", "http://127.0.0.1:" + mock.port());
        process.environment().put("TESTFORGE_RUN_ID", "testgen-typescript-example");
        process.environment().put("TESTFORGE_ROLE_OWNER_TOKEN", OWNER_TOKEN);
        process.environment().put("NO_COLOR", "1");
        Process started = process.start();
        if (!started.waitFor(180, TimeUnit.SECONDS)) {
            started.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            throw new AssertionError("playwright did not finish within 180 s; see " + build.resolve("run.log"));
        }
        assertThat(xml).as("JUnit XML of the run; see " + build.resolve("run.log")).exists();
        // WireMock lists the newest first
        List<ServeEvent> events = new ArrayList<>(mock.getAllServeEvents());
        Collections.reverse(events);
        return new Run(started.exitValue(), Files.readString(xml),
                events.stream().map(e -> e.getRequest().getMethod() + " " + e.getRequest().getUrl()).toList(),
                events.stream().map(e -> e.getRequest().getHeader("Authorization")).toList());
    }

    /** {@code TESTFORGE_NODE_MODULES} when it holds typescript and {@code @playwright/test}, else {@code null}. */
    static Path nodeModules() {
        String configured = System.getenv("TESTFORGE_NODE_MODULES");
        if (configured == null || configured.isBlank()) {
            return null;
        }
        Path modules = Path.of(configured).toAbsolutePath();
        return Files.isRegularFile(modules.resolve("typescript/bin/tsc"))
                && Files.isRegularFile(modules.resolve("@playwright/test/cli.js")) ? modules : null;
    }

    static boolean toolchain() {
        if (nodeModules() == null) {
            return false;
        }
        try {
            Process process = new ProcessBuilder("node", "--version").redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            return process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    /** Links the prepared node_modules into a project, as {@code npm install} would have filled it. */
    static void install(Path project) throws IOException {
        Files.createDirectories(project);
        Files.createSymbolicLink(project.resolve("node_modules"), nodeModules());
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** Deletes the output; a node_modules link is removed as a link, never followed. */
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
