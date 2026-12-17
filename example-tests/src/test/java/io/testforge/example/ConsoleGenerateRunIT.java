package io.testforge.example;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * B5 of #187: a project generated from the console runs from the console. The page's own requests — the
 * session token, same origin — preview a pytest project from the project's API document and write it; a job
 * {@code testforge.yml} declares for that project then starts from the console against the generated mock. The
 * draft fails on its review markers, as every draft does, and still creates and cleans up what it touched.
 *
 * <p>The run needs a Python with pytest and httpx: {@code TESTFORGE_PYTHON} names one. Without it the test is
 * skipped and says so; {@code ConsoleContractTest} and {@code ConsoleBrowserIT} still generate from the console.
 */
class ConsoleGenerateRunIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();

    @TempDir
    Path project;
    @TempDir
    Path scratch;

    @Test
    void aProjectGeneratedFromTheConsoleRunsFromTheConsole() throws Exception {
        String python = System.getenv("TESTFORGE_PYTHON");
        assumeTrue(python != null && pytest(python), "TESTFORGE_PYTHON names no Python with pytest and httpx");
        ConsoleFixture.project(project, scratch);
        ConfigurableApplicationContext console = ConsoleFixture.start(project);
        WireMockServer mock = null;
        try {
            String base = ConsoleFixture.base(console);
            String token = get(base, "/api/session").path("token").asText();

            JsonNode preview = post(base, token, "/api/generate/preview",
                    "{\"spec\":\"tasks\",\"api\":\"python-pytest\"}");
            assertThat(preview.path("writable").asBoolean()).as(preview.toString()).isTrue();
            JsonNode written = post(base, token, "/api/generate/" + preview.path("id").asText() + "/apply", "{}");
            assertThat(written.path("written").toString()).contains("python-pytest/tests/test_tasks_lifecycle.py");

            Path generated = project.resolve("generated-tests/tasks/python-pytest");
            mock = new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress("127.0.0.1")
                    .usingFilesUnderDirectory(generated.resolve("generated/wiremock").toString()));
            mock.start();
            String target = "http://127.0.0.1:" + mock.port();
            // what the team adds to testforge.yml once the project is written: the console never writes that file
            Files.writeString(project.resolve("testforge.yml"), Files.readString(project.resolve("testforge.yml"))
                    + """
                      generated-pytest:
                        title: Generated pytest tests
                        kind: command
                        traffic: active
                        targets: ["%s"]
                        workdir: generated-tests/tasks/python-pytest
                        command: ["%s", "-I", "-B", "-m", "pytest", "-p", "no:cacheprovider", "-q",
                                  "--junitxml=build/test-results/pytest.xml"]
                        env: { TESTFORGE_BASE_URL: "%s", TESTFORGE_RUN_ID: "console-generated" }
                        timeout: 3m
                    """.formatted(target, python, target));

            JsonNode started = post(base, token, "/api/jobs/generated-pytest/start", "{\"confirmTraffic\":true}");
            String id = started.path("id").asText();
            await().atMost(Duration.ofMinutes(3)).until(() ->
                    !"RUNNING".equals(get(base, "/api/executions/" + id + "?after=0").path("state").asText()));
            JsonNode run = get(base, "/api/executions/" + id + "?after=0");

            // the draft ran and failed on its review marker, as a draft must; the create reached the mock first
            // and the cleanup still deleted it
            assertThat(run.path("state").asText()).isEqualTo("FAILED");
            assertThat(run.path("lines").toString()).contains("TESTFORGE-REVIEW");
            assertThat(mock.getAllServeEvents()).extracting(e -> e.getRequest().getMethod().getName())
                    .contains("POST", "DELETE");
            assertThat(generated.resolve("build/test-results/pytest.xml")).exists();
            assertThat(Files.readString(project.resolve("build/testforge-console/audit.jsonl")))
                    .contains("\"generate\"").contains("\"generated-pytest\"");
        } finally {
            if (mock != null) {
                mock.stop();
            }
            console.close();
        }
    }

    private JsonNode get(String base, String path) throws Exception {
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        return JSON.readTree(response.body());
    }

    /** As the console's own page sends an action: its token, its origin, same-origin. */
    private JsonNode post(String base, String token, String path, String body) throws Exception {
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(base + path))
                .header("X-Console-Token", token).header("Origin", base).header("Sec-Fetch-Site", "same-origin")
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(path + ": " + response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private static boolean pytest(String python) {
        try {
            Process process = new ProcessBuilder(python, "-I", "-c", "import pytest, httpx").redirectErrorStream(true)
                    .start();
            process.getInputStream().readAllBytes();
            return process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
