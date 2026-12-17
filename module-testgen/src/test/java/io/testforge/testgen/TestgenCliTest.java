package io.testforge.testgen;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TestgenCliTest {

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private int run(String... args) {
        return TestgenCli.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    @Test
    void theConfigurationAndSetsGenerateAndTheReportIsOneJsonLine(@TempDir Path dir) throws Exception {
        Path config = dir.resolve("testgen.yml");
        Files.writeString(config, """
                forge:
                  api-discovery:
                    specs:
                      tasks:
                        location: classpath:openapi/write-chain-demo.yaml
                  testgen:
                    output-dir: ignored
                """);

        int exit = run("--config", config.toString(), "--set", "output-dir=" + dir.resolve("out"),
                "--set", "targets=python-pytest", "--set", "check=false", "--json");

        assertThat(exit).as(err.toString()).isEqualTo(TestgenCli.PASS);
        JsonNode report = new ObjectMapper().readTree(out.toString().strip());
        assertThat(report.path("specs").path(0).path("spec").asText()).isEqualTo("tasks");
        assertThat(report.path("specs").path(0).path("emits").path(0).path("target").asText()).isEqualTo("python-pytest");
        assertThat(dir.resolve("out/tasks/python-pytest/tests/test_tasks_lifecycle.py")).exists();
        assertThat(dir.resolve("ignored")).doesNotExist();
        assertThat(err.toString()).startsWith("testgen: generated");
    }

    @Test
    void withoutASpecThereIsNothingToGenerate(@TempDir Path dir) throws Exception {
        Path config = dir.resolve("testgen.yml");
        Files.writeString(config, "forge:\n  testgen:\n    output-dir: " + dir.resolve("out") + "\n");

        assertThat(run("--config", config.toString())).isEqualTo(TestgenCli.NOTHING);
        assertThat(err.toString()).contains("no spec to generate for");
        assertThat(run("--config", dir.resolve("missing.yml").toString())).isEqualTo(TestgenCli.NOTHING);
    }

    @Test
    void aWrongCommandLineSaysHow() {
        assertThat(run("--set", "no-equals-sign")).isEqualTo(TestgenCli.USAGE);
        assertThat(run("--what")).isEqualTo(TestgenCli.USAGE);
        assertThat(run("--config")).isEqualTo(TestgenCli.USAGE);
        assertThat(err.toString()).contains("usage: testforge-testgen");
    }

    @Test
    void anUnknownTargetIsRefusedBeforeAnythingIsWritten(@TempDir Path dir) throws Exception {
        Path config = dir.resolve("testgen.yml");
        Files.writeString(config, """
                forge.api-discovery.specs.tasks.location: classpath:openapi/write-chain-demo.yaml
                """);

        assertThat(run("--config", config.toString(), "--set", "targets=cobol", "--set",
                "output-dir=" + dir.resolve("out"))).isEqualTo(TestgenCli.NOTHING);
        assertThat(err.toString()).contains("cobol");
        assertThat(dir.resolve("out")).doesNotExist();
    }
}
