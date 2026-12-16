package io.testforge.run;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TestforgeRunTest {

    /** A value the service returns: it may sit in memory while the run lasts, never in a file the run writes. */
    private static final String SECRET = "sk-live-0123456789abcdef";

    /** Calls the API, then asks the proxy for another host, then writes JUnit XML: no TestForge code. */
    private static final String CLIENT = """
            import java.net.*;
            import java.net.http.*;
            import java.nio.file.*;

            public class Client {
                public static void main(String[] args) throws Exception {
                    String base = System.getenv("TESTFORGE_BASE_URL");
                    HttpResponse<String> task = HttpClient.newHttpClient().send(
                            HttpRequest.newBuilder(URI.create(base + "/api/v1/tasks/t-1")).build(),
                            HttpResponse.BodyHandlers.ofString());
                    URI proxy = URI.create(base);
                    HttpClient viaProxy = HttpClient.newBuilder()
                            .proxy(ProxySelector.of(new InetSocketAddress(proxy.getHost(), proxy.getPort()))).build();
                    viaProxy.send(HttpRequest.newBuilder(URI.create(args[0] + "/steal")).build(),
                            HttpResponse.BodyHandlers.discarding());
                    Files.createDirectories(Path.of("reports"));
                    Files.writeString(Path.of("reports/TEST-client.xml"), "<testsuite name=\\"client\\" tests=\\"1\\">"
                            + "<testcase classname=\\"client\\" name=\\"reads_a_task\\" time=\\"0.1\\">"
                            + (task.statusCode() == 200 ? "" : "<failure message=\\"status\\" type=\\"AssertionError\\"/>")
                            + "</testcase></testsuite>");
                    System.out.println("run id " + System.getenv("TESTFORGE_RUN_ID"));
                }
            }
            """;

    @TempDir
    Path project;

    private WireMockServer service;
    private WireMockServer outside;

    @BeforeEach
    void startServices() {
        service = new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress("127.0.0.1"));
        service.start();
        service.stubFor(get(urlPathEqualTo("/api/v1/tasks/t-1")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"id\":\"t-1\",\"note\":\"api_key=" + SECRET + "\"}")));
        outside = new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress("127.0.0.1"));
        outside.start();
    }

    @AfterEach
    void stopServices() {
        service.stop();
        outside.stop();
    }

    @Test
    void aRecordedRunLeavesTheReportsOfAJavaRunAndForwardsOnlyToItsUpstream() throws Exception {
        String upstream = "http://127.0.0.1:" + service.port();
        Files.writeString(project.resolve("Client.java"), CLIENT);
        Files.writeString(project.resolve("tasks.yaml"), """
                openapi: 3.0.3
                info: { title: Tasks, version: 1.0.0 }
                paths:
                  /api/v1/tasks/{taskId}:
                    get:
                      operationId: getTask
                      parameters: [{ name: taskId, in: path, required: true, schema: { type: string } }]
                      responses:
                        '200':
                          description: OK
                          content:
                            application/json:
                              schema:
                                type: object
                                required: [id, title]
                                properties: { id: { type: string }, title: { type: string } }
                    delete:
                      operationId: deleteTask
                      parameters: [{ name: taskId, in: path, required: true, schema: { type: string } }]
                      responses: { '204': { description: Deleted } }
                """);
        Files.writeString(project.resolve("testforge-run.yml"), """
                forge:
                  api-discovery.specs.tasks.location: %s
                  contract-guard.enabled: true
                  security.passive.enabled: true
                """.formatted(project.resolve("tasks.yaml")));
        Files.writeString(project.resolve("testforge.yml"), """
                jobs:
                  api:
                    kind: command
                    traffic: active
                    targets: ["%s"]
                    command: ["%s", "Client.java", "http://127.0.0.1:%d"]
                    run:
                      upstream: %s
                      junit: [reports]
                      settings: testforge-run.yml
                """.formatted(upstream, java(), outside.port(), upstream));

        TestforgeRun.Result result = new TestforgeRun(project, Path.of("build/testforge-artifacts"), null)
                .run("api", "recorded");

        assertThat(result.passed()).isTrue();
        assertThat(result.exchanges()).isEqualTo(2);
        assertThat(result.measured())
                .containsExactly("http-summary", "contract-guard", "api-coverage", "security", "junit");
        assertThat(outside.getAllServeEvents()).as("nothing leaves the allowlist").isEmpty();
        assertThat(service.getAllServeEvents()).extracting(e -> e.getRequest().getUrl())
                .containsExactlyInAnyOrder("/api/v1/tasks/t-1", "/steal");

        Path run = result.runDirectory();
        assertThat(run).isEqualTo(project.resolve("build/testforge-artifacts/recorded"));
        ObjectMapper mapper = new ObjectMapper();
        JsonNode summary = mapper.readTree(run.resolve("module-http/http-summary.json").toFile());
        assertThat(summary.at("/operations").findValuesAsText("operation"))
                .containsExactly("GET /api/v1/tasks/t-1", "GET /steal");
        JsonNode guard = mapper.readTree(run.resolve("module-api-explorer/contract-guard.json").toFile());
        assertThat(guard.at("/findings").findValuesAsText("kind")).contains("UNDOCUMENTED_OPERATION");
        assertThat(guard.at("/findings").findValuesAsText("location")).contains("$.title");
        JsonNode coverage = mapper.readTree(run.resolve("module-api-explorer/api-coverage.json").toFile());
        assertThat(coverage.at("/uncalled").get(0).asText()).isEqualTo("tasks DELETE /api/v1/tasks/{taskId}");
        JsonNode security = mapper.readTree(run.resolve("module-security/security-findings.json").toFile());
        assertThat(security.at("/findings").findValuesAsText("check")).contains("token-exposure", "missing-nosniff");
        assertThat(run.resolve("junit/1/TEST-client.xml")).exists();
        JsonNode manifest = mapper.readTree(run.resolve("manifest.json").toFile());
        assertThat(manifest.findValuesAsText("name")).contains("http-summary.json", "contract-guard.json",
                "api-coverage.json", "security-findings.json", "run.json");
        JsonNode report = mapper.readTree(run.resolve("module-run/run.json").toFile());
        assertThat(report.get("exchanges").asLong()).isEqualTo(2);
        assertThat(report.get("notMeasured").isEmpty()).isTrue();
        try (Stream<Path> files = Files.walk(run)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                assertThat(Files.readString(file, StandardCharsets.ISO_8859_1)).as(file.toString())
                        .doesNotContain(SECRET);
            }
        }
    }

    @Test
    void withoutAnUpstreamOnlyFreshJunitXmlIsCollected() throws Exception {
        Path reports = Files.createDirectories(project.resolve("build/test-results/test"));
        Path old = Files.writeString(reports.resolve("TEST-old.xml"), "<testsuite/>");
        Files.setLastModifiedTime(old, FileTime.from(Instant.now().minusSeconds(3600)));
        Files.writeString(project.resolve("testforge.yml"), """
                jobs:
                  unit:
                    kind: command
                    command: ["sh", "-c", "printf '<testsuite/>' > build/test-results/test/TEST-new.xml; exit 3"]
                """);

        TestforgeRun.Result result = new TestforgeRun(project, Path.of("build/testforge-artifacts"), null)
                .run("unit", null);

        assertThat(result.exitCode()).isEqualTo(3);
        assertThat(result.passed()).isFalse();
        assertThat(result.junitFiles()).isEqualTo(1);
        assertThat(result.staleJunitFiles()).isEqualTo(1);
        assertThat(result.measured()).containsExactly("junit");
        assertThat(result.notMeasured()).containsKeys("http-summary", "contract-guard", "api-coverage", "security");
        assertThat(result.runDirectory().resolve("junit/1/test/TEST-new.xml")).exists();
        assertThat(result.runDirectory().resolve("junit/1/test/TEST-old.xml")).doesNotExist();
        assertThat(result.runDirectory().resolve("module-http")).doesNotExist();
    }

    @Test
    void aJobThatOutlivesItsTimeoutIsStoppedWithEverythingItStarted() throws Exception {
        Files.writeString(project.resolve("testforge.yml"), """
                jobs:
                  slow:
                    kind: command
                    timeout: 1s
                    command: ["sh", "-c", "sleep 30 & sleep 30 & wait"]
                """);

        long started = System.nanoTime();
        TestforgeRun.Result result = new TestforgeRun(project, Path.of("build/testforge-artifacts"), null)
                .run("slow", null);

        assertThat(result.timedOut()).isTrue();
        assertThat((System.nanoTime() - started) / 1_000_000_000).isLessThan(15);
        assertThat(ProcessHandle.current().descendants().filter(ProcessHandle::isAlive).toList()).isEmpty();
    }

    @Test
    void theCommandRefusesWhatTheFileDoesNotDeclare() throws IOException {
        Files.writeString(project.resolve("testforge.yml"), """
                jobs:
                  leaky:
                    kind: command
                    traffic: active
                    targets: ["http://127.0.0.1:9"]
                    command: ["true"]
                    run: { upstream: "http://example.org" }
                """);
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream errors = new PrintStream(err, true, StandardCharsets.UTF_8);
        PrintStream out = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);

        assertThat(RunCli.run(new String[] {"run", "leaky", "--project", project.toString()}, out, errors))
                .isEqualTo(RunCli.REFUSED);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("run.upstream is an http(s) URL with the origin");
        assertThat(RunCli.run(new String[] {"run", "missing", "--project", project.toString()}, out, errors))
                .isEqualTo(RunCli.REFUSED);
        assertThat(RunCli.run(new String[] {"run", "--project", project.toString()}, out, errors))
                .isEqualTo(RunCli.USAGE);
        assertThat(RunCli.run(new String[] {"generate"}, out, errors)).isEqualTo(RunCli.USAGE);
        assertThat(RunCli.run(new String[] {"run", "x", "--project", project.resolve("none").toString()}, out,
                errors)).isEqualTo(RunCli.REFUSED);
        assertThat(project.resolve("build")).as("a refused job leaves no run directory").doesNotExist();
    }

    private static String java() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }
}
