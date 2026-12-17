package io.testforge.testgen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.testforge.api.discovery.TestForgeApiDiscoveryAutoConfiguration;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class TestgenRunnerTest {

    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    TestForgeApiDiscoveryAutoConfiguration.class, TestForgeTestgenAutoConfiguration.class));

    @Test
    void inertUnlessEnabled() {
        context.run(started -> assertThat(started).doesNotHaveBean(TestgenRunner.class));
    }

    @Test
    void generatesTheModelAndTheJavaTestsOfEachSpecAndComparesWithThePreviousModel(@TempDir Path dir) {
        context.withPropertyValues(
                        "forge.testgen.enabled=true",
                        "forge.testgen.output-dir=" + dir,
                        "forge.testgen.role=owner",
                        "forge.api-discovery.specs.tasks.location=classpath:openapi/write-chain-demo.yaml")
                .run(started -> {
                    TestgenRunner runner = started.getBean(TestgenRunner.class);

                    TestgenReport first = runner.assertGenerated();

                    assertThat(first.specs()).singleElement().satisfies(spec -> {
                        assertThat(spec.review()).isEqualTo("needs_review");
                        assertThat(spec.needs()).isEqualTo(3);
                        assertThat(spec.comparedWith()).isNull();
                        assertThat(spec.emit().compiled()).isTrue();
                    });
                    assertThat(dir.resolve("tasks/test-model.json")).exists();
                    assertThat(dir.resolve("tasks/java-junit/src/test/java/io/testforge/generated/tests/"
                            + "TasksLifecycleTest.java")).exists();
                    assertThat(Files.readString(Path.of(first.reportMarkdown())))
                            .contains("review: needs_review, 3 item(s) to fill in")
                            .contains("compiled: yes");

                    TestgenReport second = runner.assertGenerated();

                    assertThat(second.specs().getFirst().comparedWith()).endsWith("test-model.json");
                    assertThat(second.specs().getFirst().changes()).isEmpty();
                    assertThat(second.specs().getFirst().emit().kept()).hasSize(3);
                });
    }

    @Test
    void eachTargetWritesItsOwnProjectFromTheSameModel(@TempDir Path dir) {
        context.withPropertyValues(
                        "forge.testgen.enabled=true",
                        "forge.testgen.output-dir=" + dir,
                        "forge.testgen.targets=java-junit,python-pytest,typescript-playwright,k6-load",
                        "forge.testgen.python=" + PythonPytestEmitterTest.python(),
                        "forge.api-discovery.specs.tasks.location=classpath:openapi/write-chain-demo.yaml")
                .run(started -> {
                    TestgenReport report = started.getBean(TestgenRunner.class).assertGenerated();

                    TestgenReport.Spec spec = report.specs().getFirst();
                    assertThat(spec.emits()).extracting(EmitReport::target)
                            .containsExactly("java-junit", "python-pytest", "typescript-playwright", "k6-load");
                    assertThat(dir.resolve("tasks/k6-load/load-settings.yml")).exists();
                    assertThat(spec.emit("python-pytest").compiled()).isNotEqualTo(false);
                    assertThat(spec.emit("typescript-playwright").compiled()).isNotEqualTo(false);
                    assertThat(dir.resolve("tasks/python-pytest/tests/test_tasks_lifecycle.py")).exists();
                    assertThat(dir.resolve("tasks/typescript-playwright/tests/tasks-lifecycle.spec.ts")).exists();
                    assertThat(Files.readString(Path.of(report.reportMarkdown())))
                            .contains("- java-junit: ")
                            .contains("- python-pytest: ")
                            .contains("- typescript-playwright: ")
                            .contains("- k6-load: ");
                });
    }

    @Test
    void anUnknownTargetIsRefused() {
        context.withPropertyValues(
                        "forge.testgen.enabled=true",
                        "forge.testgen.targets=cobol",
                        "forge.api-discovery.specs.tasks.location=classpath:openapi/write-chain-demo.yaml")
                .run(started -> assertThat(started).hasFailed().getFailure()
                        .rootCause().hasMessageContaining("forge.testgen.targets names cobol"));
    }

    @Test
    void aBreakingChangeAgainstTheBaselineFailsWhenAskedTo(@TempDir Path dir) throws Exception {
        Path baseline = dir.resolve("baseline/tasks/test-model.json");
        Files.createDirectories(baseline.getParent());
        TestModelJson.write(OpenApiTestModelBuilderTest.model("demo-api", null), baseline);
        context.withPropertyValues(
                        "forge.testgen.enabled=true",
                        "forge.testgen.output-dir=" + dir.resolve("out"),
                        "forge.testgen.model-baseline-dir=" + dir.resolve("baseline"),
                        "forge.testgen.fail-on-breaking-changes=true",
                        "forge.api-discovery.specs.tasks.location=classpath:openapi/write-chain-demo.yaml")
                .run(started -> assertThatThrownBy(() -> started.getBean(TestgenRunner.class).assertGenerated())
                        .isInstanceOf(AssertionError.class)
                        .hasMessageContaining("break tests built on"));
    }
}
