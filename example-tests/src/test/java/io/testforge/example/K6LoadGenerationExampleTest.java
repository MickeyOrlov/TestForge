package io.testforge.example;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import io.testforge.api.discovery.TestForgeApiDiscoveryAutoConfiguration;
import io.testforge.artifact.ArtifactSink;
import io.testforge.load.LoadReport;
import io.testforge.load.LoadRunner;
import io.testforge.load.TestForgeLoadAutoConfiguration;
import io.testforge.quality.QualityDimension;
import io.testforge.quality.QualityReport;
import io.testforge.quality.QualityRunner;
import io.testforge.quality.QualityStatus;
import io.testforge.quality.TestForgeQualityAutoConfiguration;
import io.testforge.testgen.EmitReport;
import io.testforge.testgen.K6LoadEmitter;
import io.testforge.testgen.TestForgeTestgenAutoConfiguration;
import io.testforge.testgen.TestModel;
import io.testforge.testgen.TestModelJson;
import io.testforge.testgen.TestgenReport;
import io.testforge.testgen.TestgenRunner;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.FileSystemResource;

/**
 * E4 of #187: OpenAPI → test model with a {@code load} section → a k6 script in TypeScript and the
 * {@code forge.load} settings that run it → {@code k6 inspect} → module-load runs the staircase against the
 * generated WireMock mock, offline → module-quality judges the load dimension. k6 makes the load; TestForge only
 * writes the script and runs it through module-load.
 *
 * <p>The live part needs a k6 2.3.0: {@code TESTFORGE_K6} names one (any executable that behaves as k6), else
 * {@code k6} on the PATH. Without it the live part is skipped and says so; the generation still runs.
 */
class K6LoadGenerationExampleTest {

    private static final Path OUTPUT = Path.of("build/testgen/k6-example");
    private static final String CHAIN = ".tasks-lifecycle";

    @BeforeEach
    void clean() throws IOException {
        delete(OUTPUT);
    }

    @Test
    void theGeneratorOffersOnlyReadingChainsSoAWritingApiGetsNoScriptUntilAPersonAddsIt() {
        generate(spec -> {
            EmitReport load = spec.emit(K6LoadEmitter.TARGET);
            assertThat(load.healthy()).as(String.join("\n", load.errors())).isTrue();
            assertThat(load.written()).contains(K6LoadEmitter.SETTINGS).doesNotContain(K6LoadEmitter.SCRIPT);
            assertThat(load.skipped()).contains(
                    "load: the mix has no chain to run; add chains to load.mix, writes on purpose");
            TestModel model = TestModelJson.read(Path.of(spec.model()));
            assertThat(model.load().mix()).isEmpty();
            assertThat(model.load().plan().rates()).containsExactly(5.0, 10.0, 20.0, 40.0);
        });
    }

    @Test
    void aDraftNeverSendsLoadAndTheReviewedStaircaseRunsThroughModuleLoadAndIsJudged() throws Exception {
        assumeTrue(k6Available(), k6() + " is not a k6 2.3.0: set TESTFORGE_K6");
        Path[] modelFile = new Path[1];
        generate(spec -> modelFile[0] = Path.of(spec.model()));
        // what a person decides: this chain writes, and it is meant to run under load; a short staircase
        TestModel draft = withLoad(TestModelJson.read(modelFile[0]));

        WireMockServer mock = mock(modelFile[0].getParent().resolve(K6LoadEmitter.TARGET));
        try {
            Path draftProject = OUTPUT.resolve("draft").toAbsolutePath();
            EmitReport emitted = new K6LoadEmitter(true, k6()).emit(draft, draftProject);
            assertThat(emitted.compiled()).as(emitted.checkSkipped() + String.join("\n", emitted.errors())).isTrue();
            assertThat(Files.readString(draftProject.resolve(K6LoadEmitter.SCRIPT)))
                    .contains("review(\"expected status of POST /api/v1/tasks (documented: 201)\");");

            LoadReport refused = load(draftProject, mock);

            // setup() stopped the run on the review markers: not one request reached the system
            assertThat(refused.outcome()).isEqualTo(LoadReport.Outcome.EXECUTION_ERROR);
            assertThat(mock.getAllServeEvents()).isEmpty();

            Path project = OUTPUT.resolve("reviewed").toAbsolutePath();
            EmitReport reviewed = new K6LoadEmitter(true, k6()).emit(review(draft), project);
            assertThat(reviewed.compiled()).as(String.join("\n", reviewed.errors())).isTrue();

            LoadReport report = load(project, mock);

            assertThat(report.outcome()).as(report.detail()).isEqualTo(LoadReport.Outcome.PASSED);
            assertThat(report.capacity().steps()).extracting(LoadReport.Step::offeredRate).containsExactly(2.0, 4.0);
            assertThat(report.capacity().steps()).allMatch(step -> step.iterations() > 0);
            // each iteration ran the whole chain and cleaned up: as many reads and deletes as creates
            Map<String, Long> calls = mock.getAllServeEvents().stream().map(ServeEvent::getRequest)
                    .collect(Collectors.groupingBy(request -> request.getMethod().getName(), Collectors.counting()));
            assertThat(calls.get("POST")).isPositive();
            assertThat(calls.get("GET")).isEqualTo(calls.get("POST"));
            assertThat(calls.get("DELETE")).isEqualTo(calls.get("POST"));

            QualityDimension load = judge().dimension(QualityDimension.LOAD).orElseThrow();
            assertThat(load.status()).as(load.facts().toString()).isEqualTo(QualityStatus.PASS);
            assertThat(load.facts()).anyMatch(fact -> fact.startsWith("capacity capacity: "));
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
                        "forge.testgen.output-dir=" + OUTPUT.resolve("generated"),
                        "forge.testgen.targets=k6-load",
                        "forge.testgen.k6=" + k6(),
                        "forge.api-discovery.specs.tasks.location=classpath:/openapi/write-chain-demo.yaml")
                .run(context -> {
                    TestgenReport report = context.getBean(TestgenRunner.class).assertGenerated();
                    check.accept(report.specs().getFirst());
                });
    }

    /** The chain in the mix on purpose, a two-step staircase a test can wait for, a lenient service level. */
    private static TestModel withLoad(TestModel model) {
        ObjectNode tree = (ObjectNode) TestModelJson.tree(model);
        ObjectNode load = tree.putObject("load");
        String chain = model.chains().stream().map(TestModel.Chain::id).filter(id -> id.endsWith(CHAIN))
                .findFirst().orElseThrow();
        load.putArray("mix").addObject().put("chain", chain).put("weight", 1);
        ObjectNode plan = load.putObject("plan");
        plan.putArray("rates").add(2).add(4);
        plan.put("stepHoldSeconds", 4).put("rampSeconds", 1);
        load.putObject("serviceLevel").put("maxP95Millis", 1000).put("maxErrorRate", 0.01).put("minDelivered", 0.75);
        return TestModelJson.read(tree).reassessed();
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
     * The script as a team runs it: module-load with the generated load-settings.yml, its script and target set
     * for this run. module-load passes the staircase; k6 makes the load; module-load reads each step.
     */
    private static LoadReport load(Path project, WireMockServer mock) {
        LoadReport[] report = new LoadReport[1];
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TestForgeLoadAutoConfiguration.class))
                .withBean(ArtifactSink.class, () -> ArtifactSink.NO_OP)
                .withInitializer(context -> {
                    try {
                        new YamlPropertySourceLoader()
                                .load("load-settings", new FileSystemResource(project.resolve(K6LoadEmitter.SETTINGS)))
                                .forEach(source -> context.getEnvironment().getPropertySources().addLast(source));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                })
                .withPropertyValues(
                        "forge.load.command=" + k6(),
                        "forge.load.script=" + project.resolve(K6LoadEmitter.SCRIPT),
                        "forge.load.base-url=http://127.0.0.1:" + mock.port(),
                        "forge.load.output-dir=" + OUTPUT.resolve("load-runs").resolve(project.getFileName())
                                .toAbsolutePath())
                .run(context -> report[0] = context.getBean(LoadRunner.class).run());
        return report[0];
    }

    /**
     * module-quality over the reviewed load run: the load dimension reads its report.json. The refused draft
     * stays apart, since a run that measured nothing makes the whole dimension NOT_MEASURED.
     */
    private static QualityReport judge() throws IOException {
        Path junit = Files.createDirectories(OUTPUT.resolve("junit")).toAbsolutePath();
        // a run with no artifacts of its own: the load runs come from forge.quality.load.reports
        Files.writeString(Files.createDirectories(OUTPUT.resolve("artifacts/k6-example")).resolve("manifest.json"),
                "{\"runId\": \"k6-example\", \"artifacts\": []}");
        QualityReport[] report = new QualityReport[1];
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TestForgeQualityAutoConfiguration.class))
                .withPropertyValues(
                        "forge.quality.enabled=true",
                        "forge.quality.junit-results=" + junit,
                        "forge.quality.artifacts-root=" + OUTPUT.resolve("artifacts").toAbsolutePath(),
                        "forge.quality.run-id=k6-example",
                        "forge.quality.output-dir=" + OUTPUT.resolve("quality").toAbsolutePath(),
                        "forge.quality.load.reports=" + OUTPUT.resolve("load-runs/reviewed").toAbsolutePath())
                .run(context -> report[0] = context.getBean(QualityRunner.class).run());
        return report[0];
    }

    private static WireMockServer mock(Path project) {
        WireMockServer mock = new WireMockServer(WireMockConfiguration.options()
                .dynamicPort()
                .bindAddress("127.0.0.1")
                .usingFilesUnderDirectory(project.resolve("generated/wiremock").toString()));
        mock.start();
        return mock;
    }

    static String k6() {
        String configured = System.getenv("TESTFORGE_K6");
        return configured == null || configured.isBlank() ? "k6" : configured;
    }

    static boolean k6Available() {
        try {
            Process process = new ProcessBuilder(k6(), "version").redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes());
            return process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0 && output.contains("k6 v2.3.0");
        } catch (IOException | InterruptedException e) {
            return false;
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
