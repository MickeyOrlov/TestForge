package io.testforge.example;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import io.testforge.quality.QualityDimension;
import io.testforge.quality.QualityProperties;
import io.testforge.quality.QualityReport;
import io.testforge.quality.QualityRunner;
import io.testforge.quality.QualityStatus;
import io.testforge.run.TestforgeRun;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Browser evidence of #187: a page in a real Chromium calls its API by the API's own address, Playwright Test
 * records a HAR, and {@code testforge run} judges it as it judges the same calls made through the recording proxy.
 *
 * <p>Needs Node.js, {@code TESTFORGE_NODE_MODULES} (a {@code node_modules} with {@code @playwright/test} and
 * {@code typescript}) and that Playwright's Chromium; skipped, saying so, without them. Nothing is downloaded and
 * only loopback servers of this test are called:
 *
 * <pre>
 * TESTFORGE_NODE_MODULES=/path/to/node_modules ./gradlew :example-tests:browsersTest --tests '*BrowserHarRunIT'
 * </pre>
 */
@Tag("browser")
class BrowserHarRunIT {

    private static final Path WORK = Path.of("build/browser-har");
    private static final Path RESOURCES = Path.of("src/test/resources/browser-har");
    private static final Path SPEC = Path.of("src/test/resources/openapi/write-chain-demo.yaml");
    private static final String TOKEN = "example-only-page-token";
    private static final String SESSION = "example-only-session";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> TRAFFIC = List.of(QualityDimension.RELIABILITY, QualityDimension.CONTRACTS,
            QualityDimension.API_COVERAGE, QualityDimension.SECURITY);

    @Test
    void aPageThatCallsItsApiDirectlyIsJudgedAsTheSameCallsThroughTheProxy() throws Exception {
        assumeTrue(TypeScriptTestGenerationExampleTest.toolchain(),
                "node, or TESTFORGE_NODE_MODULES with typescript and @playwright/test, is missing");
        assumeTrue(chromium(), "the Chromium of the Playwright in TESTFORGE_NODE_MODULES is not installed");
        delete(WORK);
        Path project = project();
        Path artifacts = Files.createDirectories(WORK.resolve("artifacts")).toAbsolutePath();
        WireMockServer api = api();
        WireMockServer front = front();
        try {
            declare(project, "http://127.0.0.1:" + api.port(), "http://127.0.0.1:" + front.port());

            TestforgeRun.Result proxied = new TestforgeRun(project, artifacts, System.out).run("api", "proxied");
            assertThat(proxied.passed()).isTrue();
            assertThat(proxied.exchanges()).isEqualTo(3);
            api.resetRequests();

            TestforgeRun.Result page = new TestforgeRun(project, artifacts, System.out).run("page", "page");

            assertThat(page.passed()).isTrue();
            assertThat(page.measured())
                    .containsExactly("http-summary", "contract-guard", "api-coverage", "security", "har", "junit");
            assertThat(page.notMeasured()).isEmpty();
            // nothing went through the proxy; the picture the page took from the API's host is not an API call
            assertThat(page.exchanges()).isEqualTo(3);
            assertThat(page.har().judged()).isEqualTo(3);
            assertThat(page.har().throughProxy()).isZero();
            assertThat(page.har().pageTraffic()).isEqualTo(1);
            assertThat(api.getAllServeEvents()).extracting(e -> e.getRequest().getMethod() + " "
                    + e.getRequest().getUrl()).contains("POST /api/v1/tasks", "GET /api/v1/tasks/t-1",
                    "GET /api/v1/tasks/missing", "GET /logo.png");

            assertThat(operations(page)).isEqualTo(operations(proxied)).hasSize(3);
            for (String report : List.of("module-api-explorer/contract-guard.json",
                    "module-api-explorer/api-coverage.json")) {
                assertThat(json(page, report)).as(report).isEqualTo(json(proxied, report));
            }
            QualityReport judgedPage = judge(page, artifacts);
            QualityReport judgedProxied = judge(proxied, artifacts);
            for (String dimension : TRAFFIC) {
                assertThat(verdict(judgedPage, dimension)).as(dimension).isEqualTo(verdict(judgedProxied, dimension));
            }
            // the document wants a title, and has no 404 for a task
            assertThat(judgedPage.dimension(QualityDimension.CONTRACTS).orElseThrow().status())
                    .isEqualTo(QualityStatus.FAIL);

            // the HAR itself stays where the tests left it, with the token; the run holds none of it
            Path har = har(project);
            assertThat(Files.readString(har)).contains(TOKEN, SESSION);
            MAPPER.readTree(har.toFile()).at("/log/entries").forEach(entry -> assertThat(
                    entry.at("/request/url").asText()).startsWith("http://127.0.0.1:"));
            try (Stream<Path> files = Files.walk(artifacts)) {
                for (Path file : files.filter(Files::isRegularFile).toList()) {
                    assertThat(Files.readString(file, StandardCharsets.ISO_8859_1)).as(file.toString())
                            .doesNotContain(TOKEN, SESSION);
                }
            }
        } finally {
            api.stop();
            front.stop();
        }
    }

    private static WireMockServer api() {
        // CORS: the page comes from another origin, so its calls carry Origin and are preflighted
        WireMockServer api = new WireMockServer(WireMockConfiguration.options().dynamicPort()
                .bindAddress("127.0.0.1").stubCorsEnabled(true));
        api.start();
        api.stubFor(post(urlPathEqualTo("/api/v1/tasks")).willReturn(aResponse().withStatus(201)
                .withHeader("Content-Type", "application/json").withHeader("Set-Cookie", "SESSION=" + SESSION)
                .withBody("{\"id\":\"t-1\",\"title\":\"write\"}")));
        api.stubFor(get(urlPathEqualTo("/api/v1/tasks/t-1")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("{\"id\":\"t-1\"}")));
        api.stubFor(get(urlPathEqualTo("/api/v1/tasks/missing")).willReturn(aResponse().withStatus(404)));
        api.stubFor(get(urlPathEqualTo("/logo.png")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "image/png").withBody(new byte[] {(byte) 0x89, 'P', 'N', 'G'})));
        return api;
    }

    private static WireMockServer front() throws IOException {
        WireMockServer front = new WireMockServer(WireMockConfiguration.options().dynamicPort()
                .bindAddress("127.0.0.1"));
        front.start();
        front.stubFor(get(urlPathEqualTo("/")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "text/html; charset=utf-8")
                .withBody(Files.readString(RESOURCES.resolve("index.html")))));
        return front;
    }

    private static Path project() throws IOException {
        Path project = WORK.resolve("project").toAbsolutePath();
        TypeScriptTestGenerationExampleTest.install(project);
        Files.createDirectories(project.resolve("tests"));
        for (String file : List.of("playwright.config.ts", "fixtures.ts", "tests/page.spec.ts", "tests/api.spec.ts")) {
            Files.copy(RESOURCES.resolve(file), project.resolve(file));
        }
        return project;
    }

    private static void declare(Path project, String api, String front) throws IOException {
        Files.writeString(project.resolve("testforge-run.yml"), """
                forge:
                  api-discovery.specs.tasks.location: %s
                  contract-guard.enabled: true
                  security.passive.enabled: true
                """.formatted(SPEC.toAbsolutePath()));
        String job = """
                  %1$s:
                    kind: command
                    traffic: active
                    targets: ["%2$s"]
                    command: ["node", "node_modules/@playwright/test/cli.js", "test", "%1$s.spec.ts"]
                    env: { API_URL: "%2$s", FRONT_URL: "%3$s", API_TOKEN: "%4$s" }
                    timeout: 3m
                    run:
                      upstream: %2$s
                      settings: testforge-run.yml
                """;
        Files.writeString(project.resolve("testforge.yml"), "jobs:\n" + job.formatted("api", api, front, TOKEN)
                + job.formatted("page", api, front, TOKEN) + "      har: [test-results]\n");
    }

    /** Starts the Chromium Playwright would start: the only sure way to know it is there. */
    private static boolean chromium() throws Exception {
        Process process = new ProcessBuilder("node", "-e",
                "require(process.argv[1]).chromium.launch().then(b => b.close())"
                        + ".catch(() => process.exit(1))",
                TypeScriptTestGenerationExampleTest.nodeModules().resolve("playwright-core").toString())
                .redirectErrorStream(true).start();
        process.getInputStream().readAllBytes();
        return process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0;
    }

    private static Path har(Path project) throws IOException {
        try (Stream<Path> files = Files.walk(project.resolve("test-results"))) {
            return files.filter(file -> file.toString().endsWith(".har")).findFirst().orElseThrow();
        }
    }

    private static QualityReport judge(TestforgeRun.Result result, Path artifacts) {
        return new QualityRunner(new QualityProperties(true, List.of(result.junitDirectory().toString()),
                artifacts.toString(), result.runId(), WORK.resolve("quality-" + result.runId()).toString(), null, null,
                null, null, null), new ObjectMapper(), null).run();
    }

    private static Object verdict(QualityReport report, String dimension) {
        QualityDimension judged = report.dimension(dimension).orElseThrow();
        return List.of(judged.status(), String.valueOf(judged.score()), judged.issues());
    }

    private static JsonNode json(TestforgeRun.Result result, String file) throws IOException {
        return MAPPER.readTree(result.runDirectory().resolve(file).toFile());
    }

    /** Operation → requests and status classes; the latencies are each run's own. */
    private static Map<String, String> operations(TestforgeRun.Result result) throws IOException {
        Map<String, String> operations = new TreeMap<>();
        json(result, "module-http/http-summary.json").get("operations").forEach(operation -> operations.put(
                operation.get("operation").asText(), operation.get("requests") + " " + operation.get("status") + " "
                        + operation.get("transportErrors")));
        return operations;
    }

    /** A node_modules link is removed as a link, never followed. */
    private static void delete(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        List<Path> files = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(path)) {
            paths.sorted(Comparator.reverseOrder()).forEach(files::add);
        }
        for (Path file : files) {
            Files.delete(file);
        }
    }
}
