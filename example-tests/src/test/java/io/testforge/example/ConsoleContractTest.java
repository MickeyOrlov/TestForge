package io.testforge.example;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import io.testforge.api.explorer.ContractGuard;
import io.testforge.http.ApiClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The console's API held to its own OpenAPI document by module-api-explorer's contract guard in fail mode:
 * every operation the document describes is called through {@link ApiClient} against a real console over real
 * reports, a response that drifted fails the call, and the guard's coverage proves no documented operation was
 * left uncalled. The document is the one the console serves at {@code /api/openapi.yaml}.
 */
@SpringBootTest(properties = {
        "forge.api-discovery.specs.console.location=classpath:/io/testforge/console/openapi.yaml",
        "forge.contract-guard.enabled=true",
        "forge.contract-guard.mode=fail"
})
class ConsoleContractTest {

    @TempDir
    static Path project;
    @TempDir
    static Path scratch;

    static ConfigurableApplicationContext console;
    static String base;

    @BeforeAll
    static void startTheConsole() throws Exception {
        ConsoleFixture.project(project, scratch);
        ConsoleFixture.scenarioDrafts(project);
        console = ConsoleFixture.start(project);
        base = ConsoleFixture.base(console);
    }

    @AfterAll
    static void stop() {
        if (console != null) {
            console.close();
        }
    }

    @DynamicPropertySource
    static void consoleIsTheServiceUnderTest(DynamicPropertyRegistry registry) {
        registry.add("forge.http.base-url", () -> base);
    }

    @Autowired
    ApiClient api;

    @Autowired
    ContractGuard guard;

    /** A request as the console's own page sends an action: its token, its origin, same-origin. */
    private RequestSpecification action(String token) {
        return api.request().header("X-Console-Token", token).header("Origin", base)
                .header("Sec-Fetch-Site", "same-origin").contentType(ContentType.JSON);
    }

    @Test
    void everyDocumentedOperationAnswersAsTheDocumentSays() throws Exception {
        // reading: each response is checked against the document as it arrives
        assertThat(api.request().get("/api/openapi.yaml").statusCode()).isEqualTo(200);
        assertThat(api.request().get("/api/summary").jsonPath().getBoolean("release")).isTrue();
        assertThat(api.request().get("/api/quality").jsonPath().getString("runId")).isEqualTo("e2e");
        assertThat(api.request().get("/api/release").jsonPath().getString("verdict")).isEqualTo("NOT_READY");
        assertThat(api.request().get("/api/history").jsonPath().getList("entries")).hasSize(4);
        assertThat(api.request().get("/api/runs").jsonPath().getList("dir")).containsExactly("load-1", "e2e");
        assertThat(api.request().get("/api/runs/no-such-run").statusCode()).isEqualTo(404);

        Response manifest = api.request().get("/api/runs/e2e");
        List<Map<String, Object>> artifacts = manifest.jsonPath().getList("artifacts");
        int json = index(artifacts, "access-matrix.json");
        int markdown = index(artifacts, "report.md");
        assertThat(api.request().get("/api/runs/e2e/artifacts/" + json).jsonPath().getInt("violations")).isEqualTo(1);
        assertThat(api.request().get("/api/runs/e2e/artifacts/" + markdown).contentType()).startsWith("text/plain");
        assertThat(api.request().get("/api/runs/e2e/artifacts/999").statusCode()).isEqualTo(404);

        assertThat(api.request().get("/api/modules").jsonPath().getList("modules.id")).contains("module-console");
        assertThat(api.request().get("/api/jobs").jsonPath().getList("jobs.id"))
                .containsExactly("hello", "long-wait", "shop-load");
        String token = api.request().get("/api/session").jsonPath().getString("token");

        // acting: refused without the page's token, refused for unconfirmed traffic, started, read, cancelled
        assertThat(api.request().contentType(ContentType.JSON).body("{}").post("/api/jobs/hello/start").statusCode())
                .isEqualTo(403);
        Response unconfirmed = action(token).body("{}").post("/api/jobs/shop-load/start");
        assertThat(unconfirmed.statusCode()).isEqualTo(428);
        assertThat(unconfirmed.jsonPath().getList("targets")).containsExactly("http://127.0.0.1:9");
        assertThat(action(token).body("{}").post("/api/jobs/no-such-job/start").statusCode()).isEqualTo(404);

        String hello = action(token).body("{}").post("/api/jobs/hello/start").jsonPath().getString("id");
        await().atMost(Duration.ofSeconds(20)).until(() -> !"RUNNING".equals(
                api.request().get("/api/executions/" + hello + "?after=0").jsonPath().getString("state")));
        Response done = api.request().get("/api/executions/" + hello + "?after=0");
        assertThat(done.jsonPath().getString("state")).isEqualTo("SUCCEEDED");
        assertThat(done.jsonPath().getList("lines.text")).contains("hello from a declared job");

        String waiting = action(token).body("{}").post("/api/jobs/long-wait/start").jsonPath().getString("id");
        assertThat(action(token).body("{}").post("/api/jobs/hello/start").statusCode()).as("one job at a time")
                .isEqualTo(409);
        assertThat(action(token).post("/api/executions/" + waiting + "/cancel").jsonPath().getString("state"))
                .isEqualTo("CANCELLED");
        String unknown = java.util.UUID.randomUUID().toString();
        assertThat(action(token).post("/api/executions/" + unknown + "/cancel").statusCode()).isEqualTo(404);
        assertThat(action(token).post("/api/executions/not-an-id/cancel").statusCode()).as("not a path it takes")
                .isEqualTo(405);
        assertThat(api.request().get("/api/executions/" + unknown).statusCode()).isEqualTo(404);

        // deciding: the state, a refused preview, a preview, its write
        assertThat(api.request().get("/api/decisions").jsonPath().getBoolean("present")).isTrue();
        String until = LocalDate.now().plusDays(30).toString();
        assertThat(action(token).body(Map.of("kind", "accept", "dimension", "api-coverage",
                "issue", "demo POST /api/v1/tasks", "reason", "TASK-1 covered elsewhere", "until", until))
                .post("/api/decisions/preview").statusCode()).as("owner is required").isEqualTo(422);
        Response preview = action(token).body(Map.of("kind", "accept", "dimension", "api-coverage",
                        "issue", "demo POST /api/v1/tasks", "reason", "TASK-1 covered elsewhere",
                        "owner", "team-tasks", "until", until))
                .post("/api/decisions/preview");
        assertThat(preview.jsonPath().getString("kind")).isEqualTo("ACCEPT");
        assertThat(action(token).post("/api/decisions/" + unknown + "/apply").statusCode()).isEqualTo(404);
        assertThat(action(token).post("/api/decisions/" + preview.jsonPath().getString("id") + "/apply")
                .jsonPath().getString("written")).isEqualTo("quality.yml");
        assertThat(Files.readString(project.resolve("quality.yml")))
                .contains("api-coverage demo POST /api/v1/tasks  # TASK-1 covered elsewhere; owner team-tasks");

        // generating: the state, a refused preview, a preview by this build's testforge-testgen, its write
        assertThat(api.request().get("/api/generate").jsonPath().getList("specs.id")).containsExactly("tasks");
        assertThat(action(token).body(Map.of("spec", "tasks", "api", "cobol")).post("/api/generate/preview")
                .statusCode()).as("a target from the list only").isEqualTo(422);
        Response generation = action(token).body(Map.of("spec", "tasks", "api", "python-pytest", "load", true))
                .post("/api/generate/preview");
        assertThat(generation.statusCode()).as(generation.asString()).isEqualTo(200);
        assertThat(generation.jsonPath().getString("dir")).isEqualTo("generated-tests/tasks");
        assertThat(generation.jsonPath().getList("files.path"))
                .contains("test-model.json", "python-pytest/tests/test_tasks_lifecycle.py", "k6-load/load-settings.yml");
        assertThat(generation.jsonPath().getList("scenarios.id")).containsExactly("foreign-read", "no-cleanup");
        assertThat(generation.jsonPath().getList("scenarios.test")).containsExactly(true, false);
        assertThat(generation.jsonPath().getList("scenarios[1].notes"))
                .containsExactly("generated write chain requires explicit cleanup operation");
        assertThat(Files.exists(project.resolve("generated-tests"))).as("a preview writes nothing").isFalse();
        assertThat(action(token).post("/api/generate/" + unknown + "/apply").statusCode()).isEqualTo(404);
        Response written = action(token).post("/api/generate/" + generation.jsonPath().getString("id") + "/apply");
        assertThat(written.jsonPath().getList("written")).contains("python-pytest/conftest.py");
        assertThat(project.resolve("generated-tests/tasks/python-pytest/tests/test_tasks_lifecycle.py")).exists();

        // nothing the document describes went uncalled, and nothing was called that it does not describe
        assertThat(guard.coverage().uncalled()).isEmpty();
        assertThat(guard.coverage().called()).as("every operation of the document, and only those").hasSize(20)
                .allSatisfy((operation, calls) -> assertThat(operation).startsWith("console "));
    }

    private static int index(List<Map<String, Object>> artifacts, String name) {
        return artifacts.stream().filter(a -> name.equals(a.get("name"))).findFirst()
                .map(a -> ((Number) a.get("index")).intValue()).orElseThrow();
    }
}
