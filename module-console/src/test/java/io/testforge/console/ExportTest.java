package io.testforge.console;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExportTest {

    private static final String HOSTILE = "</script><script>alert(1)</script>";

    @TempDir
    Path project;

    private final ObjectMapper mapper = new ObjectMapper();
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @BeforeEach
    void runs() throws IOException {
        Path quality = Files.createDirectories(project.resolve("build/quality"));
        Files.writeString(quality.resolve("quality.json"), "{\"runId\":\"r1\",\"overall\":\"WARN\",\"notes\":[\""
                + HOSTILE + "\"],\"dimensions\":[]}");
        Path r1 = Files.createDirectories(project.resolve("build/testforge-artifacts/r1"));
        Files.writeString(r1.resolve("report.json"), "{\"outcome\":\"PASSED\"}");
        Files.writeString(r1.resolve("report.md"), "# Load\n" + "x".repeat(200));
        Files.writeString(r1.resolve("k6.html"), "<html></html>");
        Files.writeString(r1.resolve("manifest.json"), """
                {"runId":"r1","artifacts":[
                 {"source":"module-load","category":"load","name":"report.json","path":"report.json"},
                 {"source":"module-load","category":"load","name":"report.md","path":"report.md"},
                 {"source":"module-load","category":"load","name":"k6.html","path":"k6.html"}]}""");
        Files.writeString(project.resolve("testforge.yml"), """
                jobs:
                  hello:
                    kind: command
                    command: ["sh", "-c", "echo hello"]
                """);
        Files.writeString(project.resolve("build.gradle"), "testImplementation \"io.testforge:module-load:1.4.0\"");
    }

    private int export(String... args) {
        return ConsoleExportCli.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    private static String between(String text, String start, String end) {
        int from = text.indexOf(start);
        assertThat(from).as("finds " + start).isGreaterThanOrEqualTo(0);
        from += start.length();
        return text.substring(from, text.indexOf(end, from));
    }

    private JsonNode data(Path file) throws IOException {
        return mapper.readTree(between(Files.readString(file), "id=\"testforge-export\">", "</script>"));
    }

    @Test
    void oneFileHoldsEveryAnswerAndAsksForNothing() throws IOException {
        Path file = project.resolve("out/console.html");

        assertThat(export(project.toString(), "--to", file.toString())).isZero();

        JsonNode line = mapper.readTree(out.toString(StandardCharsets.UTF_8));
        assertThat(line.path("file").asText()).isEqualTo(file.toAbsolutePath().normalize().toString());
        assertThat(line.path("artifacts").asInt()).isEqualTo(2);
        assertThat(Files.readString(file)).doesNotContain("src=\"/", "href=\"/ui", "<link");

        JsonNode api = data(file).path("api");
        assertThat(api.path("/summary").path("root").asText()).isEqualTo(project.getFileName().toString());
        assertThat(api.path("/quality").path("overall").asText()).isEqualTo("WARN");
        assertThat(api.path("/runs/r1").path("artifacts").get(2).path("served").asBoolean()).isFalse();
        assertThat(api.path("/runs/r1/artifacts/0")).isEqualTo(mapper.readTree("{\"outcome\":\"PASSED\"}"));
        assertThat(api.path("/runs/r1/artifacts/1").asText()).startsWith("# Load");
        assertThat(api.has("/runs/r1/artifacts/2")).as("HTML is never embedded").isFalse();
        assertThat(api.path("/jobs").path("jobs").get(0).path("id").asText()).isEqualTo("hello");
        assertThat(api.path("/jobs").path("executions").size()).isZero();
        assertThat(api.has("/session")).as("no token in an export").isFalse();
        assertThat(api.has("/decisions")).isFalse();
        assertThat(api.path("/modules").path("modules").size()).isGreaterThan(20);
    }

    @Test
    void thePolicyAllowsOnlyTheInlineCodeAndNoConnection() throws Exception {
        Path file = project.resolve("console.html");
        export(project.toString(), "--to", file.toString());
        String html = Files.readString(file);

        String policy = between(html, "http-equiv=\"Content-Security-Policy\" content=\"", "\"");
        String script = between(html, "<script type=\"module\">", "</script>");
        String style = between(html, "<style>", "</style>");

        assertThat(policy).startsWith("default-src 'none';")
                .contains("script-src '" + sha256(script) + "'", "style-src '" + sha256(style) + "'")
                .doesNotContain("unsafe", "connect-src");
        assertThat(script).contains("const H = Object.freeze(").doesNotContain("import * as H");
        assertThat(Pattern.compile("(?m)^\\s*(import|export)\\b").matcher(script).find()).isFalse();
    }

    @Test
    void aReportCannotCloseTheDataElement() throws IOException {
        Path file = project.resolve("console.html");
        export(project.toString(), "--to", file.toString());

        assertThat(Files.readString(file)).doesNotContain(HOSTILE);
        assertThat(data(file).path("api").path("/quality").path("notes").get(0).asText()).isEqualTo(HOSTILE);
    }

    @Test
    void filesOverTheBudgetAreLeftOutAndCounted() throws IOException {
        Path file = project.resolve("console.html");

        assertThat(export(project.toString(), "--to=" + file, "--max-bytes", "30")).isZero();

        JsonNode line = mapper.readTree(out.toString(StandardCharsets.UTF_8));
        assertThat(line.path("artifacts").asInt()).isEqualTo(1);
        assertThat(line.path("leftOut").asInt()).isEqualTo(1);
        assertThat(data(file).path("left").asInt()).isEqualTo(1);
    }

    @Test
    void theDefaultFileIsInTheProjectAndSettingsBind() throws IOException {
        Files.move(project.resolve("build/quality"), project.resolve("reports"));

        assertThat(export(project.toString(), "--forge.console.quality-dir=reports")).isZero();

        JsonNode data = data(project.resolve(ConsoleExportCli.DEFAULT_TO));
        assertThat(data.path("api").path("/quality").path("runId").asText()).isEqualTo("r1");
    }

    @Test
    void aWrongArgumentIsAUsageError() {
        assertThat(export(project.toString(), "--max-bytes", "lots")).isEqualTo(ConsoleExportCli.USAGE);
        assertThat(export(project.toString(), "--to")).isEqualTo(ConsoleExportCli.USAGE);
        assertThat(export(project.toString(), "--port=1")).isEqualTo(ConsoleExportCli.USAGE);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("usage: testforge-console export");
    }

    @Test
    void pathsAreEncodedAsThePageEncodesThem() {
        assertThat(ConsoleExport.encode("a b/ü(1)~")).isEqualTo("a%20b%2F%C3%BC(1)~");
        assertThat(ConsoleExport.inlineJson("{\"x\":\"</script>&\"}"))
                .isEqualTo("{\"x\":\"\\u003c/script\\u003e\\u0026\"}");
    }

    private static String sha256(String text) throws Exception {
        return "sha256-" + Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }
}
