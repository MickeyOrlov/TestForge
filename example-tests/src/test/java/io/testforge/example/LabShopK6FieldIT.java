package io.testforge.example;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import io.testforge.testgen.TestgenRunner;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.FileSystemResource;

/**
 * The field run of the load target (#187 E4): a k6 script generated from the lab shop's document, reviewed as in
 * {@link LabShopPythonFieldIT}, its mix and staircase set by a person, run by module-load against the running shop
 * of the k6 performance lab, and judged by module-quality.
 *
 * <p>Opt-in twice over: the {@code lab-shop} tag is filtered out of {@code test}, and the class runs only when
 * {@code TESTFORGE_LAB_SHOP_URL} is set. It also needs a k6 2.3.0, {@code TESTFORGE_K6} or {@code k6} on the PATH:
 *
 * <pre>
 * docker compose -f infra/compose.yml up -d --build --wait postgres payments shop     # in the k6 lab
 * TESTFORGE_LAB_SHOP_URL=http://127.0.0.1:8080 TESTFORGE_K6=/path/to/k6 ./gradlew :example-tests:labShopTest
 * </pre>
 */
@Tag("lab-shop")
@EnabledIfEnvironmentVariable(named = "TESTFORGE_LAB_SHOP_URL", matches = ".+")
class LabShopK6FieldIT {

    private static final Path OUTPUT = Path.of("build/testgen/lab-shop-k6");
    private static final Path SPEC = Path.of("../module-testgen/src/test/resources/openapi/lab-shop.yaml");

    @Test
    void aGeneratedStaircaseOverTheShopIsRunByModuleLoadAndJudged() throws Exception {
        assumeTrue(K6LoadGenerationExampleTest.k6Available(),
                K6LoadGenerationExampleTest.k6() + " is not a k6 2.3.0: set TESTFORGE_K6");
        delete(OUTPUT);
        String shop = System.getenv("TESTFORGE_LAB_SHOP_URL").replaceAll("/+$", "");
        Path[] model = new Path[1];
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        TestForgeApiDiscoveryAutoConfiguration.class, TestForgeTestgenAutoConfiguration.class))
                .withPropertyValues(
                        "forge.testgen.enabled=true",
                        "forge.testgen.output-dir=" + OUTPUT.resolve("draft"),
                        "forge.testgen.targets=k6-load",
                        "forge.testgen.k6=" + K6LoadGenerationExampleTest.k6(),
                        "forge.api-discovery.specs.shop.location=file:" + SPEC.toAbsolutePath())
                .run(context -> {
                    var spec = context.getBean(TestgenRunner.class).assertGenerated().specs().getFirst();
                    EmitReport draft = spec.emit(K6LoadEmitter.TARGET);
                    assertThat(draft.compiled()).as(String.join("\n", draft.errors())).isTrue();
                    model[0] = Path.of(spec.model());
                });

        Path project = OUTPUT.resolve("project").toAbsolutePath();
        EmitReport emitted = new K6LoadEmitter(true, K6LoadGenerationExampleTest.k6())
                .emit(plan(LabShopPythonFieldIT.review(TestModelJson.read(model[0]))), project);
        assertThat(emitted.compiled()).as(String.join("\n", emitted.errors())).isTrue();
        assertThat(Files.readString(project.resolve(K6LoadEmitter.SCRIPT))).doesNotContain("\nreview(\"");

        LoadReport report = load(project, shop);

        assertThat(report.outcome()).as(report.detail()).isIn(LoadReport.Outcome.PASSED,
                LoadReport.Outcome.THRESHOLDS_FAILED);
        assertThat(report.capacity().steps()).extracting(LoadReport.Step::offeredRate)
                .containsExactly(10.0, 20.0, 40.0);
        QualityDimension load = judge().dimension(QualityDimension.LOAD).orElseThrow();
        assertThat(load.status()).as(load.facts().toString()).isNotEqualTo(QualityStatus.NOT_MEASURED);
        assertThat(load.facts()).anyMatch(fact -> fact.startsWith("capacity capacity: "));
    }

    /**
     * What a person decides for the shop: mostly product reads, one order placed for every four reads — writing
     * under load on purpose, since this is the lab's own shop — and a staircase from 10 to 40 iterations/s.
     */
    private static TestModel plan(TestModel reviewed) {
        ObjectNode tree = (ObjectNode) TestModelJson.tree(reviewed);
        ObjectNode load = (ObjectNode) tree.get("load");
        ArrayNode mix = load.putArray("mix");
        for (TestModel.Chain chain : reviewed.chains()) {
            mix.addObject().put("chain", chain.id()).put("weight", chain.id().endsWith("getProduct") ? 4 : 1);
        }
        ObjectNode plan = load.putObject("plan");
        plan.putArray("rates").add(10).add(20).add(40);
        plan.put("stepHoldSeconds", 10).put("rampSeconds", 2);
        return TestModelJson.read(tree).reassessed();
    }

    private static LoadReport load(Path project, String shop) {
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
                        "forge.load.command=" + K6LoadGenerationExampleTest.k6(),
                        "forge.load.script=" + project.resolve(K6LoadEmitter.SCRIPT),
                        "forge.load.base-url=" + shop,
                        "forge.load.output-dir=" + OUTPUT.resolve("load-runs").toAbsolutePath())
                .run(context -> report[0] = context.getBean(LoadRunner.class).run());
        return report[0];
    }

    private static QualityReport judge() throws IOException {
        Path junit = Files.createDirectories(OUTPUT.resolve("junit")).toAbsolutePath();
        Files.writeString(Files.createDirectories(OUTPUT.resolve("artifacts/lab-shop-k6")).resolve("manifest.json"),
                "{\"runId\": \"lab-shop-k6\", \"artifacts\": []}");
        QualityReport[] report = new QualityReport[1];
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TestForgeQualityAutoConfiguration.class))
                .withPropertyValues(
                        "forge.quality.enabled=true",
                        "forge.quality.junit-results=" + junit,
                        "forge.quality.artifacts-root=" + OUTPUT.resolve("artifacts").toAbsolutePath(),
                        "forge.quality.run-id=lab-shop-k6",
                        "forge.quality.output-dir=" + OUTPUT.resolve("quality").toAbsolutePath(),
                        "forge.quality.load.reports=" + OUTPUT.resolve("load-runs").toAbsolutePath())
                .run(context -> report[0] = context.getBean(QualityRunner.class).run());
        return report[0];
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
