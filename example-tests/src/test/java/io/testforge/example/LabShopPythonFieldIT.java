package io.testforge.example;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.testforge.api.discovery.TestForgeApiDiscoveryAutoConfiguration;
import io.testforge.quality.QualityDimension;
import io.testforge.quality.QualityProperties;
import io.testforge.quality.QualityReport;
import io.testforge.quality.QualityRunner;
import io.testforge.quality.QualityStatus;
import io.testforge.run.TestforgeRun;
import io.testforge.testgen.EmitReport;
import io.testforge.testgen.PythonPytestEmitter;
import io.testforge.testgen.TestForgeTestgenAutoConfiguration;
import io.testforge.testgen.TestModel;
import io.testforge.testgen.TestModelJson;
import io.testforge.testgen.TestgenRunner;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * The field run of the Python target (#187 E2): pytest tests generated from the lab shop's document, reviewed,
 * run through {@code testforge run} against the running shop of the k6 performance lab, and judged.
 *
 * <p>Opt-in twice over, like {@link ApiExplorerLiveIT}: the {@code lab-shop} tag is filtered out of {@code test},
 * and the class runs only when {@code TESTFORGE_LAB_SHOP_URL} is set. It also needs a Python with pytest and httpx:
 *
 * <pre>
 * docker compose -f infra/compose.yml up -d --build --wait postgres payments shop     # in the k6 lab
 * TESTFORGE_LAB_SHOP_URL=http://127.0.0.1:8080 TESTFORGE_PYTHON=.venv/bin/python \
 *   ./gradlew :example-tests:labShopTest
 * </pre>
 */
@Tag("lab-shop")
@EnabledIfEnvironmentVariable(named = "TESTFORGE_LAB_SHOP_URL", matches = ".+")
class LabShopPythonFieldIT {

    private static final Path OUTPUT = Path.of("build/testgen/lab-shop");
    private static final Path SPEC = Path.of("../module-testgen/src/test/resources/openapi/lab-shop.yaml");

    @Test
    void generatedPytestTestsOfTheShopAreRunThroughTheProxyAndJudged() throws Exception {
        assumeTrue(pythonWithPytest(), python() + " has no pytest and httpx: set TESTFORGE_PYTHON to one that has");
        delete(OUTPUT);
        String shop = System.getenv("TESTFORGE_LAB_SHOP_URL").replaceAll("/+$", "");
        Path[] model = new Path[1];
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        TestForgeApiDiscoveryAutoConfiguration.class, TestForgeTestgenAutoConfiguration.class))
                .withPropertyValues(
                        "forge.testgen.enabled=true",
                        "forge.testgen.output-dir=" + OUTPUT.resolve("draft"),
                        "forge.testgen.targets=python-pytest",
                        "forge.testgen.python=" + python(),
                        "forge.api-discovery.specs.shop.location=file:" + SPEC.toAbsolutePath())
                .run(context -> {
                    var spec = context.getBean(TestgenRunner.class).assertGenerated().specs().getFirst();
                    assertThat(spec.emit(PythonPytestEmitter.TARGET).compiled()).isTrue();
                    model[0] = Path.of(spec.model());
                });

        Path project = OUTPUT.resolve("project").toAbsolutePath();
        EmitReport emitted = new PythonPytestEmitter(true, python())
                .emit(review(TestModelJson.read(model[0])), project);
        assertThat(emitted.compiled()).as(String.join("\n", emitted.errors())).isTrue();
        Files.writeString(project.resolve("testforge.yml"), """
                jobs:
                  shop-pytest:
                    title: Generated pytest tests of the lab shop
                    kind: command
                    traffic: active
                    targets: ["%s"]
                    command: ["%s", "-I", "-B", "-m", "pytest", "-p", "no:cacheprovider", "-q",
                              "--junitxml=build/test-results/pytest.xml"]
                    timeout: 5m
                    run:
                      upstream: %s
                      junit: [build/test-results]
                      settings: testforge-run.yml
                """.formatted(shop, python(), shop));
        Files.writeString(project.resolve("testforge-run.yml"), """
                forge:
                  api-discovery.specs.shop.location: %s
                  contract-guard.enabled: true
                  security.passive.enabled: true
                """.formatted(SPEC.toAbsolutePath()));
        Path artifacts = Files.createDirectories(OUTPUT.resolve("artifacts")).toAbsolutePath();

        TestforgeRun.Result run = new TestforgeRun(project, artifacts, System.out).run("shop-pytest", "lab-shop");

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

    /**
     * What a reviewer of the shop supplies: each step must answer its documented success, an order read back is
     * the one placed, an order is one unit of product 1, and the product read is product 1.
     */
    private static TestModel review(TestModel draft) {
        ObjectNode tree = (ObjectNode) TestModelJson.tree(draft);
        for (JsonNode check : tree.withArray("checks")) {
            ArrayNode expected = ((ObjectNode) check).putArray("expectedStatuses");
            for (JsonNode status : check.path("documentedStatuses")) {
                if (status.asText().startsWith("2")) {
                    expected.add(status.asInt());
                    break;
                }
            }
        }
        for (JsonNode chain : tree.withArray("chains")) {
            for (JsonNode step : chain.path("steps")) {
                for (JsonNode binding : step.path("bindings")) {
                    if (binding.hasNonNull("capture")) {
                        for (JsonNode check : tree.withArray("checks")) {
                            if (check.path("step").asText().equals(step.path("id").asText())) {
                                ((ObjectNode) check).putArray("invariants").addObject()
                                        .put("pointer", "/id").put("equalsCapture", binding.path("capture").asText());
                            }
                        }
                    }
                }
            }
        }
        for (JsonNode input : tree.withArray("inputs")) {
            ObjectNode in = (ObjectNode) input;
            if ("body".equals(in.path("kind").asText())) {
                ObjectNode body = in.putObject("placeholder");
                body.putArray("items").addObject().put("productId", 1).put("quantity", 1);
            } else {
                in.put("placeholder", "1");
            }
            in.put("needsReview", false);
        }
        TestModel reviewed = TestModelJson.read(tree).reassessed();
        assertThat(reviewed.review().status()).as(reviewed.review().items().toString()).isEqualTo("ready");
        return reviewed;
    }

    private static String python() {
        String configured = System.getenv("TESTFORGE_PYTHON");
        return configured == null || configured.isBlank() ? "python3" : configured;
    }

    private static boolean pythonWithPytest() {
        try {
            Process process = new ProcessBuilder(python(), "-I", "-c", "import pytest, httpx")
                    .redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            return process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0;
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
