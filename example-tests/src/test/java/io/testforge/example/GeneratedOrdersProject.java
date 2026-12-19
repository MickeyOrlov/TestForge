package io.testforge.example;

import static org.assertj.core.api.Assertions.assertThat;

import io.testforge.artifact.ArtifactSink;
import io.testforge.load.LoadReport;
import io.testforge.load.LoadRunner;
import io.testforge.load.TestForgeLoadAutoConfiguration;
import io.testforge.testgen.EmitReport;
import io.testforge.testgen.K6LoadEmitter;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.FileSystemResource;

/**
 * A project TestForge generated for {@link OwnedOrdersServer}, run as a team runs it: in its own process, with the
 * target and both roles' tokens from the environment.
 *
 * @param dir where the project is
 * @param owner the owner's token
 * @param other the other role's
 */
record GeneratedOrdersProject(Path dir, String owner, String other) {

    static final List<String> PLAYWRIGHT = List.of("node", "node_modules/@playwright/test/cli.js", "test");

    record Run(int exitCode, String log) {
    }

    GeneratedOrdersProject(Path dir) {
        this(dir, "synthetic-owner-" + UUID.randomUUID(), "synthetic-other-" + UUID.randomUUID());
    }

    static List<String> pytest(String python) {
        return List.of(python, "-I", "-B", "-m", "pytest", "-q", "-p", "no:cacheprovider");
    }

    List<String> java(EmitReport emitted, String basePackage) {
        return List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", String.join(File.pathSeparator, emitted.classesDir(),
                        dir.resolve("src/test/resources").toString(), System.getProperty("java.class.path")),
                "org.junit.platform.console.ConsoleLauncher", "execute", "--select-package", basePackage,
                "--disable-banner", "--details=none");
    }

    OwnedOrdersServer server(boolean broken) throws IOException {
        return new OwnedOrdersServer(owner, broken);
    }

    /**
     * Both cases: green on the API that keeps its rules, with exactly {@code calls}; red for both reasons on the
     * one that does not. Either way everything created is removed, and no token is written anywhere.
     */
    void reproduces(List<String> command, String... calls) throws Exception {
        try (var secure = server(false); var broken = server(true)) {
            Run kept = run(command, secure);

            assertThat(kept.exitCode()).as(kept.log()).isZero();
            assertThat(secure.calls).containsExactlyInAnyOrder(calls);
            assertThat(secure.ids).hasSize(2);
            assertThat(secure.orders).isEmpty();

            Run caught = run(command, broken);

            assertThat(caught.exitCode()).as(caught.log()).isNotZero();
            assertThat(caught.log())
                    .as("the write that was refused and happened").contains("GET /orders/{id} /price equals before")
                    .as("the order read by somebody else").contains("GET /orders/{id} answered 200, expected");
            // a failed check still removes what the test created
            assertThat(broken.ids).hasSize(2);
            assertThat(broken.orders).isEmpty();
        }
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                assertThat(Files.readAllBytes(file)).as(file.toString()).asString()
                        .doesNotContain(owner).doesNotContain(other);
            }
        }
    }

    Run run(List<String> command, OwnedOrdersServer server) throws Exception {
        Path log = Files.createTempFile("testforge-generated-orders", ".log");
        try {
            ProcessBuilder process = new ProcessBuilder(command).directory(dir.toFile())
                    .redirectErrorStream(true).redirectOutput(log.toFile());
            process.environment().put("TESTFORGE_BASE_URL", server.url());
            process.environment().put("TESTFORGE_ROLE_OWNER_TOKEN", owner);
            process.environment().put("TESTFORGE_ROLE_OTHER_TOKEN", other);
            process.environment().put("NO_COLOR", "1");
            Process started = process.start();
            if (!started.waitFor(180, TimeUnit.SECONDS)) {
                started.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
                throw new AssertionError("the generated tests did not finish: " + Files.readString(log));
            }
            return new Run(started.exitValue(), Files.readString(log));
        } finally {
            Files.deleteIfExists(log);
        }
    }

    /** The load target's script through module-load, with the settings generated next to it. */
    LoadReport load(OwnedOrdersServer server) {
        LoadReport[] report = new LoadReport[1];
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TestForgeLoadAutoConfiguration.class))
                .withBean(ArtifactSink.class, () -> ArtifactSink.NO_OP)
                .withInitializer(context -> {
                    try {
                        new YamlPropertySourceLoader()
                                .load("load-settings", new FileSystemResource(dir.resolve(K6LoadEmitter.SETTINGS)))
                                .forEach(source -> context.getEnvironment().getPropertySources().addLast(source));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                })
                .withPropertyValues(
                        "TESTFORGE_ROLE_OWNER_TOKEN=" + owner, "TESTFORGE_ROLE_OTHER_TOKEN=" + other,
                        "forge.load.command=" + K6LoadGenerationExampleTest.k6(),
                        "forge.load.script=" + dir.resolve(K6LoadEmitter.SCRIPT),
                        "forge.load.base-url=" + server.url(),
                        "forge.load.output-dir=" + dir.resolve("runs"))
                .run(context -> report[0] = context.getBean(LoadRunner.class).run());
        return report[0];
    }
}
