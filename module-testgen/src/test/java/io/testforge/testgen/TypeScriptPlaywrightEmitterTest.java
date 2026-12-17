package io.testforge.testgen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TypeScriptPlaywrightEmitterTest {

    private static final String TEST_FILE = "tests/tasks-lifecycle.spec.ts";

    /**
     * {@code TESTFORGE_NODE_MODULES}: a {@code node_modules} with {@code typescript}, {@code @playwright/test}
     * and {@code @types/node}, linked into a generated project so that every part of the check runs.
     */
    static Path nodeModules() {
        String configured = System.getenv("TESTFORGE_NODE_MODULES");
        if (configured == null || configured.isBlank()) {
            return null;
        }
        Path modules = Path.of(configured).toAbsolutePath();
        String prefix = "node_modules/";
        return Files.isRegularFile(modules.resolve(TypeScriptTargetCheck.TSC.substring(prefix.length())))
                && Files.isRegularFile(modules.resolve(TypeScriptTargetCheck.PLAYWRIGHT.substring(prefix.length())))
                ? modules : null;
    }

    /** Links {@link #nodeModules()} into the project, as {@code npm install} would have filled it. */
    static void install(Path project) throws IOException {
        Files.createDirectories(project);
        Files.createSymbolicLink(project.resolve("node_modules"), nodeModules());
    }

    static boolean nodeAvailable() {
        try {
            Process process = new ProcessBuilder("node", "--version").redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            return process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    static boolean toolchain() {
        return nodeModules() != null && nodeAvailable();
    }

    private static TypeScriptPlaywrightEmitter emitter() {
        return new TypeScriptPlaywrightEmitter(true, null);
    }

    @Test
    void anUnreviewedChainBecomesAPlaywrightSpecWithReviewMarkers(@TempDir Path dir) throws Exception {
        EmitReport report = new TypeScriptPlaywrightEmitter(false, null)
                .emit(OpenApiTestModelBuilderTest.model("write-chain-demo", "owner"), dir);

        assertThat(report.classesDir()).isNull();
        assertThat(report.written()).contains("package.json", "tsconfig.json", "playwright.config.ts", "fixtures.ts",
                TEST_FILE, "generated/test-model.json", "generated/wiremock/mappings/write-chain-demo.createTask.json");
        String test = Files.readString(dir.resolve(TEST_FILE));
        assertThat(test)
                .contains("test(\"write-chain-demo.tasks-lifecycle\", async ({ client }) => {")
                .contains("  const api = await client(\"owner\");")
                .contains("import { randomUUID } from \"node:crypto\";")
                .contains("data: \"{\\\"title\\\":\\\"title-${unique}\\\"}\".replaceAll(\"${unique}\", unique),")
                .contains("headers: { \"Content-Type\": \"application/json\" },")
                .contains("path(\"/api/v1/tasks/{taskId}\", { \"taskId\": required(taskId, \"taskId\") })")
                // captured before the marker can stop the test, so the cleanup still deletes the task
                .containsSubsequence("taskId = await capture(createTask, \"/id\");",
                        "review(\"expected status of POST /api/v1/tasks (documented: 201)\");",
                        "expect(taskId, \"POST /api/v1/tasks returned no /id\").toBeDefined();")
                // a failed step still cleans up, and a failing cleanup is noted on the step's failure
                .contains("  } catch (failure) {")
                .contains("the cleanup failed too")
                .contains("async function cleanup(api: APIRequestContext, taskId: string | undefined)")
                .contains("  if (taskId !== undefined) {")
                .contains("throw new Error(\"TESTFORGE-REVIEW \" + what);")
                .doesNotContain("function expectStatus")
                .doesNotContain("testforge.");
        assertThat(Files.readString(dir.resolve("fixtures.ts")))
                .contains("process.env.TESTFORGE_BASE_URL")
                .contains("process.env.TESTFORGE_RUN_ID || \"local\"")
                .contains("\"TESTFORGE_ROLE_\" + role.toUpperCase().replaceAll(\"-\", \"_\") + \"_TOKEN\"");
        assertThat(Files.readString(dir.resolve("playwright.config.ts")))
                .contains("outputFile: \"build/test-results/playwright.xml\"");
        assertThat(Files.readString(dir.resolve("package.json"))).contains("\"@playwright/test\"");
    }

    @Test
    void reviewedChecksBecomeAssertionsInsteadOfMarkers(@TempDir Path dir) throws Exception {
        TestModel model = JavaJunitEmitterTest.reviewed(OpenApiTestModelBuilderTest.model("write-chain-demo", null));

        new TypeScriptPlaywrightEmitter(false, null).emit(model, dir);

        assertThat(Files.readString(dir.resolve(TEST_FILE)))
                .contains("  const api = await client();")
                .contains("expectStatus(createTask, \"POST /api/v1/tasks\", 201);")
                .contains("expect(await capture(getTask, \"/id\"), "
                        + "\"GET /api/v1/tasks/{taskId} /id equals taskId\").toBe(taskId);")
                .contains("expectStatus(deleteTask, \"DELETE /api/v1/tasks/{taskId}\", 204);")
                .doesNotContain("review(\"")
                .doesNotContain("function review");
    }

    @Test
    void theCheckTypesAndLoadsEveryVariantAndWritesNothing(@TempDir Path dir) throws Exception {
        assumeTrue(toolchain(), "node or TESTFORGE_NODE_MODULES with typescript and @playwright/test is missing");
        Map<String, TestModel> variants = Map.of(
                "draft", OpenApiTestModelBuilderTest.model("write-chain-demo", "owner"),
                "reviewed", JavaJunitEmitterTest.reviewed(OpenApiTestModelBuilderTest.model("write-chain-demo", null)),
                "demo", OpenApiTestModelBuilderTest.model("demo-api", null),
                "shop", OpenApiTestModelBuilderTest.model("lab-shop", null));
        for (var variant : variants.entrySet()) {
            Path project = dir.resolve(variant.getKey());
            install(project);

            EmitReport report = emitter().emit(variant.getValue(), project);

            assertThat(report.compiled()).as(variant.getKey() + ": " + String.join("\n", report.errors())).isTrue();
            assertThat(report.checks()).hasSize(2);
            assertThat(report.checks().getFirst()).matches("node \\d+\\.\\d+\\.\\d+ tsc --noEmit");
            assertThat(report.checks().getLast()).isEqualTo("playwright test --list");
            assertThat(report.checkSkipped()).isNull();
            // the check writes nothing into the team's project: no emit, no report, no cache
            try (var files = Files.list(project)) {
                assertThat(files.map(path -> path.getFileName().toString()))
                        .containsExactlyInAnyOrder("node_modules", "package.json", "tsconfig.json",
                                "playwright.config.ts", "fixtures.ts", "tests", "generated");
            }
        }
    }

    @Test
    void aKeptFileThatNoLongerTypeChecksFailsTheGeneration(@TempDir Path dir) throws Exception {
        assumeTrue(toolchain(), "node or TESTFORGE_NODE_MODULES with typescript and @playwright/test is missing");
        install(dir);
        TypeScriptPlaywrightEmitter emitter = emitter();
        TestModel model = OpenApiTestModelBuilderTest.model("write-chain-demo", null);
        emitter.emit(model, dir);
        Files.writeString(dir.resolve(TEST_FILE), "const unused: string = 1;\n");

        EmitReport again = emitter.emit(model, dir);

        assertThat(again.kept()).contains(TEST_FILE, "fixtures.ts", "package.json");
        assertThat(again.compiled()).isFalse();
        assertThat(again.healthy()).isFalse();
        assertThat(again.errors()).isNotEmpty().allMatch(error -> error.startsWith(TEST_FILE + ":1: TS"));
    }

    @Test
    void withoutNodeModulesTheCheckSaysWhatToInstall(@TempDir Path dir) {
        assumeTrue(nodeAvailable(), "node is not available");

        EmitReport report = emitter().emit(OpenApiTestModelBuilderTest.model("write-chain-demo", null), dir);

        assertThat(report.compiled()).isNull();
        assertThat(report.checkSkipped())
                .isEqualTo("typescript and @playwright/test not installed in node_modules: run npm install,"
                        + " then the check runs");
        assertThat(report.healthy()).isTrue();
    }

    @Test
    void regenerationNeverOverwritesTheTeamsTestsButReplacesGenerated(@TempDir Path dir) throws Exception {
        TypeScriptPlaywrightEmitter emitter = new TypeScriptPlaywrightEmitter(false, null);
        TestModel model = OpenApiTestModelBuilderTest.model("write-chain-demo", null);
        emitter.emit(model, dir);
        Path test = dir.resolve(TEST_FILE);
        Files.writeString(test, Files.readString(test) + "// reviewed by the team\n");
        Path stale = dir.resolve("generated/wiremock/mappings/stale.json");
        Files.writeString(stale, "{}");

        EmitReport again = emitter.emit(model, dir);

        assertThat(again.kept()).containsExactlyInAnyOrder("package.json", "tsconfig.json", "playwright.config.ts",
                "fixtures.ts", TEST_FILE);
        assertThat(Files.readString(test)).endsWith("// reviewed by the team\n");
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
                  "/a\\"b/\\u2028/${x}/{id}":
                    get:
                      operationId: "x\\"); require('child_process').execSync('id'); //"
                      parameters:
                        - {name: "id", in: path, required: true, schema: {type: string}}
                        - {name: "q\\"\\n}); import os //\\\\", in: query, required: true, schema: {type: string}}
                      responses:
                        '200': {description: OK}
                """);
        Path out = dir.resolve("out");
        boolean toolchain = toolchain();
        if (toolchain) {
            install(out);
        }

        EmitReport report = new TypeScriptPlaywrightEmitter(toolchain, null).emit(model, out);

        assertThat(report.healthy()).as(String.join("\n", report.errors())).isTrue();
        try (var files = Files.walk(out.resolve("tests"))) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String source = Files.readString(file);
                // names arrive as escaped ASCII literals, never as statements
                assertThat(source).doesNotContain("x\"); require").doesNotContain("q\"\n")
                        .doesNotContain("`/a").matches("\\p{ASCII}*");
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
        Path out = dir.resolve("out");
        boolean toolchain = toolchain();
        if (toolchain) {
            install(out);
        }

        EmitReport report = new TypeScriptPlaywrightEmitter(toolchain, null).emit(model, out);

        assertThat(report.skipped()).singleElement().asString().startsWith("upload.upload: POST /files: request body");
        assertThat(report.written()).noneMatch(file -> file.startsWith("tests/"));
        assertThat(report.healthy()).as(String.join("\n", report.errors())).isTrue();
        if (toolchain) {
            assertThat(report.compiled()).isTrue();
        }
    }

    @Test
    void aNodeThatIsNotThereSkipsTheCheckAndSaysWhy(@TempDir Path dir) {
        EmitReport report = new TypeScriptPlaywrightEmitter(true, dir.resolve("no-such-node").toString())
                .emit(OpenApiTestModelBuilderTest.model("write-chain-demo", null), dir.resolve("out"));

        assertThat(report.compiled()).isNull();
        assertThat(report.checkSkipped()).startsWith("no Node.js ");
        assertThat(report.checks()).isEmpty();
    }

    @Test
    void aRoleThatCannotNameAnEnvironmentVariableIsRefused(@TempDir Path dir) {
        TestModel model = OpenApiTestModelBuilderTest.model("write-chain-demo", "owner role");

        assertThatThrownBy(() -> new TypeScriptPlaywrightEmitter(false, null).emit(model, dir))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("environment variable");
    }

    @Test
    void namesAndLiteralsAreSafeTypeScript() {
        assertThat(TypeScriptText.name("create_task")).isEqualTo("createTask");
        assertThat(TypeScriptText.name("Create-Task")).isEqualTo("createTask");
        assertThat(TypeScriptText.name("2fa")).isEqualTo("n2fa");
        assertThat(TypeScriptText.name("class")).isEqualTo("classValue");
        assertThat(TypeScriptText.name("")).isEqualTo("generated");
        assertThat(TypeScriptText.fileName("tasks.lifecycle")).isEqualTo("tasks-lifecycle");
        assertThat(TypeScriptText.fileName("TasksLifecycle")).isEqualTo("tasks-lifecycle");
        assertThat(TypeScriptText.literal("a\"b\\c\nd")).isEqualTo("\"a\\\"b\\\\c\\nd\"");
        assertThat(TypeScriptText.literal("é\u2028😀\u0000${x}`"))
                .isEqualTo("\"\\u00e9\\u2028\\ud83d\\ude00\\u0000${x}`\"");
    }

    @Test
    void checkOutputBecomesFileLineMessage(@TempDir Path dir) throws Exception {
        assertThat(TypeScriptTargetCheck.typeErrors("""
                tests/a.spec.ts(1,7): error TS6133: 'unused' is declared but its value is never read.
                fixtures.ts(2,5): error TS2322: Type 'number' is not assignable to type 'string'.
                """)).containsExactly("tests/a.spec.ts:1: TS6133: 'unused' is declared but its value is never read.",
                "fixtures.ts:2: TS2322: Type 'number' is not assignable to type 'string'.");
        String root = dir.toRealPath().toString();
        // the stack's project path wins over the short location, which is relative to the test folder
        assertThat(TypeScriptTargetCheck.loadErrors("""
                Error: Cannot find module './missing'
                Require stack:
                - %s/tests/c.spec.ts

                   at c.spec.ts:2

                    at Object.<anonymous> (%s/tests/c.spec.ts:2:1)
                Listing tests:
                Total: 0 tests in 0 files
                """.formatted(root, root), dir)).containsExactly("tests/c.spec.ts:2: Cannot find module './missing'");
        assertThat(TypeScriptTargetCheck.loadErrors("""
                Error: boom
                   at c.spec.ts:7
                """, dir)).containsExactly("c.spec.ts:7: boom");
    }
}
