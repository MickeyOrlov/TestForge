package io.testforge.testgen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PythonPytestEmitterTest {

    private static final String TEST_FILE = "tests/test_tasks_lifecycle.py";

    /** {@code TESTFORGE_PYTHON} when set — an interpreter with pytest, httpx and ruff runs every part of the check. */
    static String python() {
        String configured = System.getenv("TESTFORGE_PYTHON");
        return configured == null || configured.isBlank() ? "python3" : configured;
    }

    static boolean pythonAvailable() {
        try {
            Process process = new ProcessBuilder(python(), "-I", "-c", "pass").redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            return process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static PythonPytestEmitter emitter() {
        return new PythonPytestEmitter(true, python());
    }

    @Test
    void anUnreviewedChainBecomesAPytestModuleWithReviewMarkers(@TempDir Path dir) throws Exception {
        EmitReport report = emitter().emit(OpenApiTestModelBuilderTest.model("write-chain-demo", "owner"), dir);

        assertThat(report.healthy()).as(String.join("\n", report.errors())).isTrue();
        assertThat(report.compiled()).isNotEqualTo(false);
        assertThat(report.classesDir()).isNull();
        assertThat(report.written()).contains("pyproject.toml", "conftest.py", TEST_FILE,
                "generated/test-model.json", "generated/wiremock/mappings/write-chain-demo.createTask.json");
        String test = Files.readString(dir.resolve(TEST_FILE));
        assertThat(test)
                .contains("def test_tasks_lifecycle(client):")
                .contains("    api = client(\"owner\")")
                .contains("content=\"{\\\"title\\\":\\\"title-${unique}\\\"}\".replace(\"${unique}\", unique),")
                .contains("headers={\"Content-Type\": \"application/json\"},")
                .contains("_path(\"/api/v1/tasks/{taskId}\", {\"taskId\": task_id}),")
                // captured before the marker can stop the test, so the cleanup still deletes the task
                .containsSubsequence("task_id = _capture(create_task, \"/id\")",
                        "_review(\"expected status of POST /api/v1/tasks (documented: 201)\")",
                        "assert task_id is not None, \"POST /api/v1/tasks returned no /id\"")
                // a failed step still cleans up, and a failing cleanup is noted on the step's failure
                .contains("    except BaseException as failure:")
                .contains("failure.add_note(")
                .contains("def _cleanup(api, unique, task_id):")
                .contains("    if task_id is not None:")
                .contains("pytest.fail(\"TESTFORGE-REVIEW \" + what, pytrace=False)")
                .doesNotContain("_expect_status(create_task");
        assertThat(Files.readString(dir.resolve("conftest.py")))
                .contains("os.environ.get(\"TESTFORGE_BASE_URL\")")
                .contains("os.environ.get(\"TESTFORGE_RUN_ID\", \"local\")")
                .contains("\"TESTFORGE_ROLE_\" + role.upper().replace(\"-\", \"_\") + \"_TOKEN\"");
        assertThat(Files.readString(dir.resolve("pyproject.toml")))
                .contains("dependencies = [\"pytest>=8\", \"httpx>=0.27\"]")
                .contains("testpaths = [\"tests\"]");
    }

    @Test
    void reviewedChecksBecomeAssertionsInsteadOfMarkers(@TempDir Path dir) throws Exception {
        TestModel model = JavaJunitEmitterTest.reviewed(OpenApiTestModelBuilderTest.model("write-chain-demo", null));

        EmitReport report = emitter().emit(model, dir);

        assertThat(report.healthy()).as(String.join("\n", report.errors())).isTrue();
        assertThat(Files.readString(dir.resolve(TEST_FILE)))
                .contains("    api = client()")
                .contains("_expect_status(create_task, \"POST /api/v1/tasks\", 201)")
                .contains("assert _capture(get_task, \"/id\") == task_id, "
                        + "\"GET /api/v1/tasks/{taskId} /id equals taskId\"")
                .contains("_expect_status(delete_task, \"DELETE /api/v1/tasks/{taskId}\", 204)")
                .doesNotContain("_review(\"");
    }

    @Test
    void theCheckRunsWhatTheInterpreterHasAndNamesWhatItCouldNot(@TempDir Path dir) throws Exception {
        assumeTrue(pythonAvailable(), python() + " is not available");

        EmitReport report = emitter().emit(OpenApiTestModelBuilderTest.model("write-chain-demo", "owner"), dir);

        assertThat(report.compiled()).as(String.join("\n", report.errors())).isTrue();
        assertThat(report.checks().getFirst()).matches("python 3\\.\\d+ syntax");
        if (!report.checks().contains("pytest --collect-only")) {
            assertThat(report.checkSkipped()).contains("import: pytest and httpx are not installed");
        }
        if (!report.checks().contains("ruff") && !report.checks().contains("pyflakes")) {
            assertThat(report.checkSkipped()).contains("lint: neither ruff nor pyflakes");
        }
        // the check writes nothing into the team's project: no bytecode, no caches
        try (var files = Files.walk(dir)) {
            assertThat(files.map(path -> dir.relativize(path).toString()))
                    .noneMatch(path -> path.contains("__pycache__") || path.contains("_cache"));
        }
    }

    @Test
    void aKeptFileThatNoLongerParsesFailsTheGeneration(@TempDir Path dir) throws Exception {
        assumeTrue(pythonAvailable(), python() + " is not available");
        PythonPytestEmitter emitter = emitter();
        TestModel model = OpenApiTestModelBuilderTest.model("write-chain-demo", null);
        emitter.emit(model, dir);
        Files.writeString(dir.resolve(TEST_FILE), "def test_tasks_lifecycle(client)\n    pass\n");

        EmitReport again = emitter.emit(model, dir);

        assertThat(again.kept()).contains(TEST_FILE, "conftest.py", "pyproject.toml");
        assertThat(again.compiled()).isFalse();
        assertThat(again.healthy()).isFalse();
        assertThat(again.errors()).singleElement().asString().startsWith(TEST_FILE + ":1: ");
    }

    @Test
    void regenerationNeverOverwritesTheTeamsTestsButReplacesGenerated(@TempDir Path dir) throws Exception {
        PythonPytestEmitter emitter = new PythonPytestEmitter(false, null);
        TestModel model = OpenApiTestModelBuilderTest.model("write-chain-demo", null);
        emitter.emit(model, dir);
        Path test = dir.resolve(TEST_FILE);
        Files.writeString(test, Files.readString(test) + "# reviewed by the team\n");
        Path stale = dir.resolve("generated/wiremock/mappings/stale.json");
        Files.writeString(stale, "{}");

        EmitReport again = emitter.emit(model, dir);

        assertThat(again.kept()).containsExactlyInAnyOrder("pyproject.toml", "conftest.py", TEST_FILE);
        assertThat(Files.readString(test)).endsWith("# reviewed by the team\n");
        assertThat(stale).doesNotExist();
        assertThat(again.compiled()).isNull();
        assertThat(again.checkSkipped()).isEqualTo("the check is switched off");
    }

    @Test
    void documentTextNeverBecomesCode(@TempDir Path dir) throws Exception {
        TestModel model = OpenApiTestModelBuilderTest.fromYaml(dir, "hostile", """
                openapi: 3.0.3
                info: {title: hostile, version: '1'}
                paths:
                  "/a\\"b/\\u2028/{id}":
                    get:
                      operationId: "x\\"); __import__('os').system('id'); #"
                      parameters:
                        - {name: "id", in: path, required: true, schema: {type: string}}
                        - {name: "q\\"\\n): import os #\\\\", in: query, required: true, schema: {type: string}}
                      responses:
                        '200': {description: OK}
                """);

        EmitReport report = emitter().emit(model, dir.resolve("out"));

        assertThat(report.healthy()).as(String.join("\n", report.errors())).isTrue();
        try (var files = Files.walk(dir.resolve("out/tests"))) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String source = Files.readString(file);
                // names arrive as escaped ASCII literals, never as statements
                assertThat(source).doesNotContain("x\"); __import__").doesNotContain("q\"\n")
                        .doesNotContain(" ").matches("\\p{ASCII}*");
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

        EmitReport report = emitter().emit(model, dir.resolve("out"));

        assertThat(report.skipped()).singleElement().asString().startsWith("upload.upload: POST /files: request body");
        assertThat(report.written()).noneMatch(file -> file.startsWith("tests/"));
        assertThat(report.healthy()).as(String.join("\n", report.errors())).isTrue();
    }

    @Test
    void anInterpreterThatIsNotThereSkipsTheCheckAndSaysWhy(@TempDir Path dir) {
        EmitReport report = new PythonPytestEmitter(true, dir.resolve("no-such-python").toString())
                .emit(OpenApiTestModelBuilderTest.model("write-chain-demo", null), dir.resolve("out"));

        assertThat(report.compiled()).isNull();
        assertThat(report.checkSkipped()).startsWith("no Python interpreter ");
        assertThat(report.checks()).isEmpty();
    }

    @Test
    void aRoleThatCannotNameAnEnvironmentVariableIsRefused(@TempDir Path dir) {
        TestModel model = OpenApiTestModelBuilderTest.model("write-chain-demo", "owner role");

        assertThatThrownBy(() -> new PythonPytestEmitter(false, null).emit(model, dir))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("environment variable");
    }

    @Test
    void namesAndLiteralsAreSafePython() {
        assertThat(PythonText.name("createTask")).isEqualTo("create_task");
        assertThat(PythonText.name("Create-Task")).isEqualTo("create_task");
        assertThat(PythonText.name("2fa")).isEqualTo("n_2fa");
        assertThat(PythonText.name("class")).isEqualTo("class_value");
        assertThat(PythonText.name("")).isEqualTo("generated");
        assertThat(PythonText.literal("a\"b\\c\nd")).isEqualTo("\"a\\\"b\\\\c\\nd\"");
        assertThat(PythonText.literal("é 😀\u0000")).isEqualTo("\"\\xe9\\u2028\\U0001f600\\x00\"");
    }

    @Test
    void checkOutputBecomesFileLineMessage() {
        assertThat(PythonTargetCheck.collectErrors("""
                ==================================== ERRORS ====================================
                ___________________ ERROR collecting tests/test_lifecycle.py ___________________
                tests/test_lifecycle.py:3: in <module>
                    import missing
                E   ModuleNotFoundError: No module named 'missing'
                """)).containsExactly("tests/test_lifecycle.py:3: ModuleNotFoundError: No module named 'missing'");
        assertThat(PythonTargetCheck.lintErrors("""
                tests/test_lifecycle.py:5:8: F401 [*] `os` imported but unused
                ./conftest.py:2:1: 'sys' imported but unused
                Found 2 errors.
                """)).containsExactly("tests/test_lifecycle.py:5: F401 [*] `os` imported but unused",
                "conftest.py:2: 'sys' imported but unused");
    }
}
