package io.testforge.smoke;

import static org.assertj.core.api.Assertions.assertThat;

import io.testforge.testgen.EmitReport;
import io.testforge.testgen.JavaJunitEmitter;
import io.testforge.testgen.TestModelJson;
import io.testforge.testgen.TestgenReport;
import io.testforge.testgen.TestgenRunner;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * Resolves module-testgen from its published JAR/POM, not a root-project dependency: the auto-configuration,
 * the OpenAPI parser and the template engine the POM brings, and the schema and templates inside the JAR.
 */
class PublishedTestgenSmokeTest {

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class Consumer {
    }

    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(Consumer.class)
            .withPropertyValues("forge.api-discovery.specs.demo.location=classpath:/openapi/demo-api.yaml");

    @Test
    void thePublishedAutoConfigurationIsOptIn() {
        context.run(c -> assertThat(c).hasNotFailed().doesNotHaveBean(TestgenRunner.class));
    }

    @Test
    void thePublishedJavaTargetCompilesAgainstThePublishedModules(@TempDir Path dir) {
        context.withPropertyValues("forge.testgen.enabled=true", "forge.testgen.output-dir=" + dir,
                        "forge.testgen.base-package=io.testforge.smoke.drafts", "forge.testgen.role=owner")
                .run(c -> {
                    assertThat(c).hasNotFailed().hasSingleBean(TestgenRunner.class);
                    TestgenReport report = c.getBean(TestgenRunner.class).assertGenerated();

                    TestgenReport.Spec spec = report.specs().getFirst();
                    assertThat(spec.spec()).isEqualTo("demo");
                    assertThat(spec.review()).as("a draft is never ready by itself").isEqualTo("needs_review");
                    EmitReport java = spec.emit(JavaJunitEmitter.TARGET);
                    // javac really ran, over module-http and module-auth as Maven resolved them
                    assertThat(java.checkSkipped()).isNull();
                    assertThat(java.compiled()).as(String.join("\n", java.errors())).isTrue();
                    assertThat(TestModelJson.read(Path.of(spec.model())).chains()).isNotEmpty();
                });
    }

    @Test
    void everyOtherTargetRendersFromTheTemplatesInTheJar(@TempDir Path dir) throws Exception {
        context.withPropertyValues("forge.testgen.enabled=true", "forge.testgen.output-dir=" + dir,
                        // the targets' own tools are not this build's to install
                        "forge.testgen.check=false",
                        "forge.testgen.targets=python-pytest,typescript-playwright,k6-load")
                .run(c -> {
                    c.getBean(TestgenRunner.class).assertGenerated();

                    Path demo = dir.resolve("demo");
                    assertThat(Files.readString(demo.resolve("python-pytest/conftest.py"))).contains("TESTFORGE_BASE_URL");
                    assertThat(Files.readString(demo.resolve("typescript-playwright/fixtures.ts")))
                            .contains("TESTFORGE_BASE_URL");
                    assertThat(Files.readString(demo.resolve("k6-load/load.ts"))).contains("ramping-arrival-rate");
                });
        try (InputStream schema = TestModelJson.class.getClassLoader()
                .getResourceAsStream(TestModelJson.SCHEMA_RESOURCE)) {
            assertThat(schema).as("a reader in any language needs the schema").isNotNull();
        }
    }
}
