package io.testforge.testgen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JavaJunitEmitterTest {

    private static final String PACKAGE = "com.example.generated";
    private static final String TEST_FILE = "src/test/java/com/example/generated/TasksLifecycleTest.java";

    static TestModel reviewed(TestModel model) {
        return new TestModel(model.formatVersion(), model.provenance(), model.api(), model.chains(), model.roles(),
                model.inputs(), model.checks().stream()
                        .map(check -> new TestModel.Check(check.step(),
                                check.documentedStatuses().stream().map(Integer::valueOf).toList(),
                                check.documentedStatuses(),
                                check.step().endsWith(".1")
                                        ? List.of(new TestModel.Invariant("/id", "taskId")) : List.of()))
                        .toList(), model.mocks(), null, model.load()).reassessed();
    }

    @Test
    void anUnreviewedChainBecomesACompilingTestWithReviewMarkers(@TempDir Path dir) throws Exception {
        EmitReport report = new JavaJunitEmitter(PACKAGE)
                .emit(OpenApiTestModelBuilderTest.model("write-chain-demo", "owner"), dir);

        assertThat(report.compiled()).as(String.join("\n", report.errors())).isTrue();
        assertThat(report.healthy()).isTrue();
        assertThat(report.written()).contains(
                "src/test/java/com/example/generated/TestForgeGeneratedTests.java",
                "src/test/resources/testforge-generated.properties",
                TEST_FILE,
                "generated/test-model.json",
                "generated/wiremock/mappings/write-chain-demo.createTask.json");
        String test = Files.readString(dir.resolve(TEST_FILE));
        assertThat(test)
                .contains("@AsUser(\"owner\")")
                .contains("@SpringBootTest(classes = TestForgeGeneratedTests.class)")
                .contains(".body(\"{\\\"title\\\":\\\"title-${unique}\\\"}\".replace(\"${unique}\", unique))")
                .contains("review(\"expected status of POST /api/v1/tasks (documented: 201)\");")
                // captured before the marker can stop the test, so the cleanup still deletes the task
                .containsSubsequence("taskId = capture(createTask, \"id\");",
                        "review(\"expected status of POST /api/v1/tasks (documented: 201)\");",
                        "Assertions.assertNotNull(taskId, \"POST /api/v1/tasks returned no /id\");")
                .contains(".pathParam(\"taskId\", taskId)")
                // a failed step still cleans up, and a failing cleanup is suppressed into the step's failure
                .contains("} catch (RuntimeException | Error failure) {")
                .contains("failure.addSuppressed(cleanupFailure);")
                .contains("private void cleanup(String unique, String taskId) {")
                .contains("if (taskId != null) {")
                .doesNotContain("expectStatus(createTask");
        assertThat(Files.readString(dir.resolve("src/test/resources/testforge-generated.properties")))
                .contains("forge.http.base-url=${TESTFORGE_BASE_URL}")
                .contains("forge.auth.roles.owner.token=${TESTFORGE_ROLE_OWNER_TOKEN}");
    }

    @Test
    void reviewedChecksBecomeAssertionsInsteadOfMarkers(@TempDir Path dir) throws Exception {
        TestModel model = reviewed(OpenApiTestModelBuilderTest.model("write-chain-demo", null));

        EmitReport report = new JavaJunitEmitter(PACKAGE).emit(model, dir);

        assertThat(report.compiled()).as(String.join("\n", report.errors())).isTrue();
        String test = Files.readString(dir.resolve(TEST_FILE));
        assertThat(test)
                .contains("expectStatus(createTask, \"POST /api/v1/tasks\", 201);")
                .contains("Assertions.assertEquals(taskId, getTask.jsonPath().getString(\"id\"),")
                .doesNotContain("review(\"")
                .doesNotContain("@AsUser");
    }

    @Test
    void regenerationNeverOverwritesTheTeamsTestsButReplacesGenerated(@TempDir Path dir) throws Exception {
        JavaJunitEmitter emitter = new JavaJunitEmitter(PACKAGE);
        TestModel model = OpenApiTestModelBuilderTest.model("write-chain-demo", null);
        emitter.emit(model, dir);
        Path test = dir.resolve(TEST_FILE);
        Files.writeString(test, Files.readString(test).replace("review(\"expected status of POST",
                "// reviewed by the team\n            review(\"expected status of POST"));
        Path stale = dir.resolve("generated/wiremock/mappings/stale.json");
        Files.writeString(stale, "{}");

        EmitReport again = emitter.emit(model, dir);

        assertThat(again.kept()).contains(TEST_FILE, "src/test/resources/testforge-generated.properties");
        assertThat(Files.readString(test)).contains("// reviewed by the team");
        assertThat(stale).doesNotExist();
        assertThat(again.compiled()).isTrue();
    }

    @Test
    void theGeneratedMockAnswersWhatTheDocumentPromises(@TempDir Path dir) throws Exception {
        new JavaJunitEmitter(PACKAGE, false).emit(OpenApiTestModelBuilderTest.model("write-chain-demo", null), dir);
        ObjectMapper json = new ObjectMapper();

        JsonNode create = json.readTree(dir.resolve("generated/wiremock/mappings/write-chain-demo.createTask.json")
                .toFile());
        assertThat(create.at("/request/urlPath").asText()).isEqualTo("/api/v1/tasks");
        assertThat(create.at("/response/status").asInt()).isEqualTo(201);
        assertThat(create.at("/response/jsonBody/id").asText()).isEqualTo("id-1");
        JsonNode get = json.readTree(dir.resolve("generated/wiremock/mappings/write-chain-demo.getTask.json").toFile());
        assertThat(get.at("/request/urlPathPattern").asText()).isEqualTo("\\Q/api/v1/tasks/\\E[^/]+");
        assertThat(get.at("/priority").asInt()).isGreaterThan(create.at("/priority").asInt());
        JsonNode delete = json.readTree(dir.resolve("generated/wiremock/mappings/write-chain-demo.deleteTask.json")
                .toFile());
        assertThat(delete.at("/response/jsonBody").isMissingNode()).isTrue();
    }

    @Test
    void documentTextNeverBecomesCode(@TempDir Path dir) throws Exception {
        TestModel model = OpenApiTestModelBuilderTest.fromYaml(dir, "hostile", """
                openapi: 3.0.3
                info: {title: hostile, version: '1'}
                paths:
                  "/a\\"b/*/{id}":
                    get:
                      operationId: "class */ static { System.exit(1); } /*"
                      parameters:
                        - {name: "id", in: path, required: true, schema: {type: string}}
                        - {name: "x\\");System.exit(1);//\\\\u0022", in: query, required: true, schema: {type: string}}
                      responses:
                        '200': {description: OK}
                """);

        EmitReport report = new JavaJunitEmitter(PACKAGE).emit(model, dir.resolve("out"));

        assertThat(report.compiled()).as(String.join("\n", report.errors())).isTrue();
        try (var files = Files.walk(dir.resolve("out/src/test/java"))) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                // the names arrive as escaped literals and Javadoc entities, never as statements
                assertThat(Files.readString(file)).doesNotContain("System.exit(1); }").doesNotContain("\"x\");");
            }
        }
    }

    @Test
    void aBlockedChainIsSkippedWithItsReason(@TempDir Path dir) throws Exception {
        TestModel model = OpenApiTestModelBuilderTest.fromYaml(dir, "upload", """
                openapi: 3.0.3
                info: {title: upload, version: '1'}
                paths:
                  /files:
                    post:
                      operationId: upload
                      requestBody:
                        content:
                          multipart/form-data:
                            schema: {type: object}
                      responses:
                        '201': {description: Created}
                """);

        EmitReport report = new JavaJunitEmitter(PACKAGE).emit(model, dir.resolve("out"));

        assertThat(report.skipped()).singleElement().asString().startsWith("upload.upload: POST /files: request body");
        assertThat(report.written()).noneMatch(file -> file.endsWith("UploadTest.java"));
        assertThat(report.compiled()).isTrue();
    }

    @Test
    void aJsonPointerBecomesARestAssuredPath() {
        assertThat(JavaJunitEmitter.gpath("/id")).isEqualTo("id");
        assertThat(JavaJunitEmitter.gpath("/items/0/id")).isEqualTo("items[0].id");
        assertThat(JavaJunitEmitter.gpath("/data/order-id")).isEqualTo("data.'order-id'");
        assertThat(JavaJunitEmitter.gpath("/a~1b")).isEqualTo("'a/b'");
        assertThat(JavaJunitEmitter.gpath("")).isEqualTo("$");
    }

    @Test
    void aRoleThatCannotBeConfiguredIsRefused(@TempDir Path dir) {
        TestModel model = OpenApiTestModelBuilderTest.model("write-chain-demo", "owner role");

        assertThatThrownBy(() -> new JavaJunitEmitter(PACKAGE).emit(model, dir))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("forge.auth.roles");
        assertThatThrownBy(() -> new JavaJunitEmitter("com.example.class"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
