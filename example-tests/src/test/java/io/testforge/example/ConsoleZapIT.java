package io.testforge.example;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.parser.OpenAPIV3Parser;
import io.testforge.security.SecurityActiveRunner;
import io.testforge.security.SecurityFinding;
import io.testforge.security.SecurityReport;
import io.testforge.security.SecurityRunner;
import io.testforge.security.Severity;
import io.testforge.security.TestForgeSecurityAutoConfiguration;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The console scanned by OWASP ZAP through module-security, as the spec asks: the pinned scanner image and the
 * loopback gateway that fixes the origin and the limits, against a real console over real reports.
 * {@code api} mode imports the GET operations of the console's own {@code openapi.yaml} and runs the reviewed
 * CRLF and reflected-XSS rules on its query parameters; {@code baseline} mode looks passively at the page and its
 * scripts. Both collect ZAP's passive findings. Nothing may be found at medium or above, no route may stay
 * unmeasured, and the scan must not start a job or make a decision.
 *
 * <p>Run with {@code ./gradlew :example-tests:consoleZapTest} once the pinned image is pulled; never part of the
 * default build.
 */
@Tag("containers")
class ConsoleZapIT {

    static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ConsoleZapIT.class);
    static final HttpClient HTTP = HttpClient.newHttpClient();
    static final ObjectMapper JSON = new ObjectMapper();
    static final List<String> PAGES = List.of("/", "/ui/index.html", "/ui/app.js", "/ui/history.js", "/ui/app.css");

    @TempDir
    static Path project;
    @TempDir
    static Path scratch;

    static ConfigurableApplicationContext console;
    static String base;

    @BeforeAll
    static void startTheConsole() throws Exception {
        ConsoleFixture.project(project, scratch);
        console = ConsoleFixture.start(project);
        base = ConsoleFixture.base(console);
    }

    @AfterAll
    static void stop() {
        if (console != null) {
            console.close();
        }
    }

    private static ApplicationContextRunner security(String mode, String output) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TestForgeSecurityAutoConfiguration.class))
                .withPropertyValues(
                        "forge.security.active.enabled=true",
                        "forge.security.active.test-environment=true",
                        "forge.security.active.allowed-hosts[0]=127.0.0.1",
                        "forge.security.active.mode=" + mode,
                        "forge.security.active.time-budget=5m",
                        "forge.security.active.max-requests=2000",
                        "forge.security.active.max-requests-per-second=20",
                        "forge.security.output-dir=" + scratch.resolve(output));
    }

    private static void judged(SecurityReport report) {
        report.findings().forEach(f -> LOG.info("ZAP finding: {}", describe(f)));
        List<String> serious = report.findings().stream()
                .filter(f -> f.severity().ordinal() <= Severity.MEDIUM.ordinal())
                .map(ConsoleZapIT::describe).toList();
        assertThat(report.measured()).isTrue();
        assertThat(report.coverage()).noneMatch(row -> row.status().equals("not_measured"));
        assertThat(serious).as("findings at medium or above").isEmpty();
    }

    private static String describe(SecurityFinding f) {
        return f.severity() + " " + f.check() + " " + f.target() + " — " + f.evidence();
    }

    private static String audit() throws IOException {
        Path audit = project.resolve("build/testforge-console/audit.jsonl");
        return Files.exists(audit) ? Files.readString(audit) : "";
    }

    /** The same operation under a concrete path, its path parameters gone; query parameters stay. */
    private static void concrete(OpenAPI document, String template, String path) {
        PathItem item = document.getPaths().remove(template);
        assertThat(item).as(template).isNotNull();
        java.util.function.Predicate<Parameter> inPath = p -> "path".equals(p.getIn());
        if (item.getParameters() != null) {
            item.getParameters().removeIf(inPath);
        }
        item.readOperations().forEach(o -> {
            if (o.getParameters() != null) {
                o.getParameters().removeIf(inPath);
            }
        });
        document.getPaths().addPathItem(path, item);
    }

    private static JsonNode get(String path) throws Exception {
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(base + path)).build(),
                HttpResponse.BodyHandlers.ofString());
        return JSON.readTree(response.body());
    }

    private static int artifact(String name) throws Exception {
        for (JsonNode a : get("/api/runs/e2e").path("artifacts")) {
            if (name.equals(a.path("name").asText())) {
                return a.path("index").asInt();
            }
        }
        throw new AssertionError("no " + name + " in run e2e");
    }

    /** Starts the declared "hello" job as the page would, and waits for it to end. */
    private static String finishedExecution() throws Exception {
        String token = get("/api/session").path("token").asText();
        HttpResponse<String> started = HTTP.send(HttpRequest.newBuilder(URI.create(base + "/api/jobs/hello/start"))
                .header("X-Console-Token", token).header("Origin", base).header("Sec-Fetch-Site", "same-origin")
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(started.statusCode()).isEqualTo(200);
        String id = JSON.readTree(started.body()).path("id").asText();
        await().atMost(Duration.ofSeconds(20)).until(() ->
                !"RUNNING".equals(get("/api/executions/" + id).path("state").asText()));
        return id;
    }

    @Test
    void zapFindsNothingAtMediumOrAboveInTheDocumentedApi() throws Exception {
        OpenAPI document;
        try (InputStream in = ConsoleZapIT.class.getResourceAsStream("/io/testforge/console/openapi.yaml")) {
            document = new OpenAPIV3Parser().readContents(new String(in.readAllBytes(), StandardCharsets.UTF_8))
                    .getOpenAPI();
        }
        // ZAP picks its own values for path parameters, and the console answers 404 to a run or an execution
        // it does not have: the scan gets the fixture's real ones, an execution of a declared job included
        String execution = finishedExecution();
        concrete(document, "/api/runs/{run}", "/api/runs/e2e");
        concrete(document, "/api/runs/{run}/artifacts/{index}", "/api/runs/e2e/artifacts/" + artifact("access-matrix.json"));
        concrete(document, "/api/executions/{id}", "/api/executions/" + execution);
        String audit = audit();

        security("api", "zap-api").run(c -> {
            assertThat(c).hasNotFailed();
            c.getBean(SecurityActiveRunner.class).scan(document, base);
            judged(c.getBean(SecurityRunner.class).run());
        });

        assertThat(audit()).as("no job or decision from the scan").isEqualTo(audit);
    }

    @Test
    void zapFindsNothingAtMediumOrAboveOnThePage() throws Exception {
        security("baseline", "zap-page").run(c -> {
            assertThat(c).hasNotFailed();
            c.getBean(SecurityActiveRunner.class).baselinePages(PAGES, base);
            judged(c.getBean(SecurityRunner.class).run());
        });
    }
}
