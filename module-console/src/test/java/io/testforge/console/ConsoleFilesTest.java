package io.testforge.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConsoleFilesTest {

    @TempDir
    Path project;

    @TempDir
    Path elsewhere;

    private final ObjectMapper mapper = new ObjectMapper();
    private ConsoleFiles files;
    private Path run;

    @BeforeEach
    void project() throws IOException {
        files = new ConsoleFiles(ConsoleProperties.of(project.toString()), mapper);
        run = project.resolve("build/testforge-artifacts/20261215-090000-000-aaaaaa");
        write(run.resolve("module-load/report.json"), "{\"outcome\":\"PASSED\"}");
        write(run.resolve("page.html"), "<script>alert(1)</script>");
        write(project.resolve("build/other/findings.json"), "{\"findings\":[]}");
        write(project.resolve("build/testforge-artifacts/secret.json"), "{\"secret\":true}");
        write(elsewhere.resolve("outside.json"), "{\"outside\":true}");
        Files.createSymbolicLink(run.resolve("linked.json"), elsewhere.resolve("outside.json"));
        write(run.resolve("manifest.json"), """
                {"runId":"20261215-090000-000-aaaaaa","reportingProblems":["one"],"artifacts":[
                 {"source":"module-load","category":"load","name":"report.json","path":"module-load/report.json"},
                 {"source":"module-security","category":"security","name":"findings.json","path":"findings.json",
                  "metadata":{"location":"build/other/findings.json"}},
                 {"source":"x","category":"x","name":"up","path":"../secret.json"},
                 {"source":"x","category":"x","name":"page","path":"page.html"},
                 {"source":"x","category":"x","name":"abs","path":"none","metadata":{"location":"%s"}},
                 {"source":"x","category":"x","name":"link","path":"linked.json"}]}
                """.formatted(elsewhere.resolve("outside.json").toString().replace("\\", "\\\\")));
        write(project.resolve("build/testforge-artifacts/20261214-080000-000-bbbbbb/manifest.json"),
                "{\"runId\":\"older\",\"artifacts\":[]}");
    }

    @Test
    void servesAListedArtifactFromItsRunOrItsLocationInsideTheProject() {
        assertThat(text(files.artifact("20261215-090000-000-aaaaaa", 0))).isEqualTo("{\"outcome\":\"PASSED\"}");
        assertThat(files.artifact("20261215-090000-000-aaaaaa", 0).mediaType()).isEqualTo("application/json");
        assertThat(text(files.artifact("20261215-090000-000-aaaaaa", 1))).isEqualTo("{\"findings\":[]}");
    }

    @Test
    void neverServesAFileOutsideTheRunOrTheProjectNorHtml() {
        assertThatThrownBy(() -> files.artifact("20261215-090000-000-aaaaaa", 2))
                .as("a path climbing out of the run directory").isInstanceOf(ConsoleFiles.Unavailable.class);
        assertThatThrownBy(() -> files.artifact("20261215-090000-000-aaaaaa", 3))
                .as("HTML would run on the console's origin").isInstanceOf(ConsoleFiles.Unavailable.class)
                .satisfies(e -> assertThat(((ConsoleFiles.Unavailable) e).status()).isEqualTo(415));
        assertThatThrownBy(() -> files.artifact("20261215-090000-000-aaaaaa", 4))
                .as("a location outside the project").isInstanceOf(ConsoleFiles.Unavailable.class);
        assertThatThrownBy(() -> files.artifact("20261215-090000-000-aaaaaa", 5))
                .as("a link out of the run directory").isInstanceOf(ConsoleFiles.Unavailable.class);
        assertThatThrownBy(() -> files.artifact("20261215-090000-000-aaaaaa", 6))
                .as("no such artifact").isInstanceOf(ConsoleFiles.Unavailable.class);
        assertThatThrownBy(() -> files.artifact("..", 0)).isInstanceOf(ConsoleFiles.Unavailable.class);
        assertThatThrownBy(() -> files.artifact("../testforge-artifacts", 0))
                .isInstanceOf(ConsoleFiles.Unavailable.class);
    }

    @Test
    void theManifestSaysWhichArtifactsTheConsoleCanOpen() {
        JsonNode manifest = files.manifest("20261215-090000-000-aaaaaa").orElseThrow();

        assertThat(manifest.path("artifacts")).extracting(a -> a.path("served").asBoolean())
                .containsExactly(true, true, false, false, false, false);
        assertThat(manifest.path("artifacts").get(3).path("unavailable").asText()).contains(".html");
        assertThat(manifest.path("artifacts").get(2).path("index").asInt()).isEqualTo(2);
        assertThat(files.manifest("missing")).isEmpty();
    }

    @Test
    void runsAreListedNewestFirstWithTheirSources() {
        JsonNode runs = files.runs();

        assertThat(runs).extracting(r -> r.path("dir").asText())
                .containsExactly("20261215-090000-000-aaaaaa", "20261214-080000-000-bbbbbb");
        assertThat(runs.get(0).path("artifacts").asInt()).isEqualTo(6);
        assertThat(runs.get(0).path("reportingProblems").asInt()).isEqualTo(1);
        assertThat(runs.get(0).path("sources")).extracting(JsonNode::asText)
                .containsExactly("module-load", "module-security", "x");
        assertThat(runs.get(1).path("runId").asText()).isEqualTo("older");
    }

    @Test
    void historyIsOrderedByInstantAndAnUnreadableEntryIsSkipped() throws IOException {
        Path history = project.resolve("build/quality/history");
        write(history.resolve("run-a.json"), "{\"runId\":\"a\",\"recordedAt\":\"2026-12-15T12:00:00Z\"}");
        write(history.resolve("run-b.json"), "{\"runId\":\"b\",\"recordedAt\":\"2026-12-15T11:59:59.5Z\"}");
        write(history.resolve("run-c.json"), "{not json");
        write(history.resolve("other.json"), "{\"runId\":\"other\",\"recordedAt\":\"2026-12-15T10:00:00Z\"}");

        JsonNode read = files.history();

        assertThat(read.path("entries")).extracting(e -> e.path("runId").asText()).containsExactly("b", "a");
        assertThat(read.path("skipped")).extracting(JsonNode::asText).containsExactly("run-c.json");
    }

    @Test
    void theSummarySaysWhatIsThereAndWhereItLooked() throws IOException {
        assertThat(files.summary().path("quality").asBoolean()).isFalse();
        assertThat(files.quality()).isEmpty();

        write(project.resolve("build/quality/quality.json"), "{\"overall\":\"PASS\",\"meanScore\":91}");

        JsonNode summary = files.summary();
        assertThat(summary.path("quality").asBoolean()).isTrue();
        assertThat(summary.path("release").asBoolean()).isFalse();
        assertThat(summary.path("runs").asInt()).isEqualTo(2);
        assertThat(summary.path("qualityDir").asText()).isEqualTo("build/quality");
        assertThat(files.quality().orElseThrow().path("meanScore").asInt()).isEqualTo(91);
    }

    @Test
    void aFileOverTheLimitIsListedNotServed() {
        ConsoleFiles small = new ConsoleFiles(new ConsoleProperties(true, project.toString(), null, null, null, 4L,
                null, null, null, null, null, null, null), mapper);

        assertThatThrownBy(() -> small.artifact("20261215-090000-000-aaaaaa", 0))
                .isInstanceOf(ConsoleFiles.Unavailable.class)
                .satisfies(e -> assertThat(((ConsoleFiles.Unavailable) e).status()).isEqualTo(413));
    }

    private static String text(ConsoleFiles.FileContent content) {
        return new String(content.bytes(), StandardCharsets.UTF_8);
    }

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }
}
