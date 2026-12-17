package io.testforge.example;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.testforge.api.discovery.TestForgeApiDiscoveryAutoConfiguration;
import io.testforge.quality.QualityDimension;
import io.testforge.quality.QualityProperties;
import io.testforge.quality.QualityReport;
import io.testforge.quality.QualityRunner;
import io.testforge.quality.QualityStatus;
import io.testforge.run.TestforgeRun;
import io.testforge.testgen.EmitReport;
import io.testforge.testgen.TestForgeTestgenAutoConfiguration;
import io.testforge.testgen.TestModelJson;
import io.testforge.testgen.TestgenRunner;
import io.testforge.testgen.TypeScriptPlaywrightEmitter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * The field run of the TypeScript target (#187 E3): Playwright Test API tests generated from the lab shop's
 * document, reviewed as in {@link LabShopPythonFieldIT}, run through {@code testforge run} against the running
 * shop of the k6 performance lab, and judged.
 *
 * <p>Opt-in twice over: the {@code lab-shop} tag is filtered out of {@code test}, and the class runs only when
 * {@code TESTFORGE_LAB_SHOP_URL} is set. It also needs Node.js and {@code TESTFORGE_NODE_MODULES}, a
 * {@code node_modules} with {@code typescript}, {@code @playwright/test} and {@code @types/node}:
 *
 * <pre>
 * docker compose -f infra/compose.yml up -d --build --wait postgres payments shop     # in the k6 lab
 * TESTFORGE_LAB_SHOP_URL=http://127.0.0.1:8080 TESTFORGE_NODE_MODULES=/path/to/node_modules \
 *   ./gradlew :example-tests:labShopTest
 * </pre>
 */
@Tag("lab-shop")
@EnabledIfEnvironmentVariable(named = "TESTFORGE_LAB_SHOP_URL", matches = ".+")
class LabShopTypeScriptFieldIT {

    private static final Path OUTPUT = Path.of("build/testgen/lab-shop-typescript");
    private static final Path SPEC = Path.of("../module-testgen/src/test/resources/openapi/lab-shop.yaml");

    @Test
    void generatedPlaywrightTestsOfTheShopAreRunThroughTheProxyAndJudged() throws Exception {
        assumeTrue(TypeScriptTestGenerationExampleTest.toolchain(),
                "node, or TESTFORGE_NODE_MODULES with typescript and @playwright/test, is missing");
        delete(OUTPUT);
        String shop = System.getenv("TESTFORGE_LAB_SHOP_URL").replaceAll("/+$", "");
        Path[] model = new Path[1];
        Path draft = OUTPUT.resolve("draft");
        TypeScriptTestGenerationExampleTest.install(draft.resolve("shop").resolve(TypeScriptPlaywrightEmitter.TARGET));
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        TestForgeApiDiscoveryAutoConfiguration.class, TestForgeTestgenAutoConfiguration.class))
                .withPropertyValues(
                        "forge.testgen.enabled=true",
                        "forge.testgen.output-dir=" + draft,
                        "forge.testgen.targets=typescript-playwright",
                        "forge.api-discovery.specs.shop.location=file:" + SPEC.toAbsolutePath())
                .run(context -> {
                    var spec = context.getBean(TestgenRunner.class).assertGenerated().specs().getFirst();
                    EmitReport typescript = spec.emit(TypeScriptPlaywrightEmitter.TARGET);
                    assertThat(typescript.compiled()).as(String.join("\n", typescript.errors())).isTrue();
                    model[0] = Path.of(spec.model());
                });

        Path project = OUTPUT.resolve("project").toAbsolutePath();
        TypeScriptTestGenerationExampleTest.install(project);
        EmitReport emitted = new TypeScriptPlaywrightEmitter(true, null)
                .emit(LabShopPythonFieldIT.review(TestModelJson.read(model[0])), project);
        assertThat(emitted.compiled()).as(String.join("\n", emitted.errors())).isTrue();
        Files.writeString(project.resolve("testforge.yml"), """
                jobs:
                  shop-playwright:
                    title: Generated Playwright tests of the lab shop
                    kind: command
                    traffic: active
                    targets: ["%s"]
                    command: ["node", "node_modules/@playwright/test/cli.js", "test"]
                    timeout: 5m
                    run:
                      upstream: %s
                      junit: [build/test-results]
                      settings: testforge-run.yml
                """.formatted(shop, shop));
        Files.writeString(project.resolve("testforge-run.yml"), """
                forge:
                  api-discovery.specs.shop.location: %s
                  contract-guard.enabled: true
                  security.passive.enabled: true
                """.formatted(SPEC.toAbsolutePath()));
        Path artifacts = Files.createDirectories(OUTPUT.resolve("artifacts")).toAbsolutePath();

        TestforgeRun.Result run = new TestforgeRun(project, artifacts, System.out)
                .run("shop-playwright", "lab-shop-typescript");

        assertThat(run.exitCode()).as("see " + run.runDirectory()).isZero();
        QualityReport judged = new QualityRunner(new QualityProperties(true,
                List.of(run.junitDirectory().toString()), artifacts.toString(), run.runId(),
                OUTPUT.resolve("quality").toString(), null, null, null, null, null), new ObjectMapper(), null).run();
        assertThat(judged.dimension(QualityDimension.FUNCTIONAL).orElseThrow().status())
                .isEqualTo(QualityStatus.PASS);
        assertThat(judged.dimension(QualityDimension.API_COVERAGE).orElseThrow().status())
                .isEqualTo(QualityStatus.PASS);
        assertThat(judged.dimension(QualityDimension.CONTRACTS).orElseThrow().status())
                .isNotEqualTo(QualityStatus.NOT_MEASURED);
        assertThat(judged.dimension(QualityDimension.SECURITY).orElseThrow().status())
                .isNotEqualTo(QualityStatus.NOT_MEASURED);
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
