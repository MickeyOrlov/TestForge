package io.testforge.testgen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.testforge.api.discovery.ApiChange;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** One call of a chain acting as another role: in the model, its diff and each target. */
class StepRolesTest {

    private static final String CHAIN = "write-chain-demo.tasks-lifecycle";

    /** The chain creates as owner; what else each step acts as is what a reviewer writes into the model. */
    private static TestModel withRoles(TestModel model, Map<String, String> roles) {
        ObjectNode tree = (ObjectNode) TestModelJson.tree(model);
        for (JsonNode chain : tree.withArray("chains")) {
            for (String part : List.of("steps", "cleanup")) {
                for (JsonNode step : chain.path(part)) {
                    String role = roles.get(step.path("id").asText());
                    if (role != null) {
                        ((ObjectNode) step).put("role", role);
                    }
                }
            }
        }
        return TestModelJson.read(tree).reassessed();
    }

    private static TestModel otherReadsAndCleanerDeletes() {
        return withRoles(OpenApiTestModelBuilderTest.model("write-chain-demo", "owner"),
                Map.of(CHAIN + ".1", "other", CHAIN + ".2", "cleaner"));
    }

    @Test
    void aStepNamesItsRoleOrActsAsItsChain() throws Exception {
        TestModel plain = OpenApiTestModelBuilderTest.model("write-chain-demo", "owner");
        // the generator never gives a step a role, and a model without one is written as it always was
        assertThat(plain.chains().getFirst().allSteps()).allSatisfy(step -> {
            assertThat(step.role()).isNull();
            assertThat(plain.chains().getFirst().roleOf(step)).isEqualTo("owner");
        });
        assertThat(TestModelJson.tree(plain).findPath("steps").path(0).has("role")).isFalse();

        TestModel model = otherReadsAndCleanerDeletes();

        assertThat(OpenApiTestModelBuilderTest.schema().validate(TestModelJson.tree(model))).isEmpty();
        assertThat(TestModelJson.read(TestModelJson.write(model))).isEqualTo(model);
        TestModel.Chain chain = model.chains().getFirst();
        assertThat(chain.allSteps()).extracting(chain::roleOf).containsExactly("owner", "other", "cleaner");
        // a role named only on a step still needs its token
        assertThat(TestModel.roles(model.roles(), model.chains())).containsExactly("owner", "other", "cleaner");
    }

    @Test
    void aChangedRoleIsVisibleInTheDiff() {
        TestModel plain = OpenApiTestModelBuilderTest.model("write-chain-demo", "owner");
        TestModel model = withRoles(plain, Map.of(CHAIN + ".1", "other"));

        assertThat(TestModelDiff.between(plain, model)).extracting(ApiChange::toString).containsExactly(
                "RISKY step " + CHAIN + ".1 GET /api/v1/tasks/{taskId}: role changed owner -> other: tests written"
                        + " before it still act as the old one");
        assertThat(TestModelDiff.between(model, plain)).singleElement().asString().contains("other -> owner");
        // saying what the step already did changes nothing
        assertThat(TestModelDiff.between(plain, withRoles(plain, Map.of(CHAIN + ".1", "owner")))).isEmpty();
        // the chain's role is one item, not one for every step that follows it
        assertThat(TestModelDiff.between(plain, OpenApiTestModelBuilderTest.model("write-chain-demo", null)))
                .singleElement().asString().startsWith("RISKY chain " + CHAIN + ": role changed owner -> (default)");
        assertThat(TestModelDiff.between(model, withRoles(OpenApiTestModelBuilderTest.model("write-chain-demo",
                "admin"), Map.of(CHAIN + ".1", "other")))).extracting(ApiChange::location)
                .containsExactly("chain " + CHAIN);
    }

    @Test
    void theJavaTargetSendsTheCallAsItsRole(@TempDir Path dir) throws Exception {
        EmitReport report = new JavaJunitEmitter("com.example.generated").emit(otherReadsAndCleanerDeletes(), dir);

        assertThat(report.compiled()).as(String.join("\n", report.errors())).isTrue();
        assertThat(Files.readString(dir.resolve("src/test/java/com/example/generated/TasksLifecycleTest.java")))
                .contains("    @AsUser(\"owner\")")
                .contains("            Response createTask = api.request()\n")
                .contains("""
                                    RequestSpecification getTaskRequest = api.request()
                                            .pathParam("taskId", taskId);
                                    Response getTask = AuthContext.callAs("other", () -> getTaskRequest.get("/api/v1/tasks/{taskId}"));
                        """)
                .contains("Response deleteTask = AuthContext.callAs(\"cleaner\", () -> deleteTaskRequest.delete(");
        assertThat(Files.readString(dir.resolve("src/test/resources/testforge-generated.properties")))
                .contains("forge.auth.roles.other.token=${TESTFORGE_ROLE_OTHER_TOKEN}")
                .contains("forge.auth.roles.cleaner.token=${TESTFORGE_ROLE_CLEANER_TOKEN}");
    }

    @Test
    void thePythonTargetOpensAClientForEachRole(@TempDir Path dir) throws Exception {
        EmitReport report = new PythonPytestEmitter(true, PythonPytestEmitterTest.python())
                .emit(otherReadsAndCleanerDeletes(), dir);

        assertThat(report.healthy()).as(String.join("\n", report.errors())).isTrue();
        assertThat(Files.readString(dir.resolve("tests/test_tasks_lifecycle.py")))
                .contains("    api = client(\"owner\")\n    api_other = client(\"other\")\n"
                        + "    api_cleaner = client(\"cleaner\")\n")
                .contains("create_task = api.request(")
                .contains("api_other.request(")
                .contains("def _cleanup(api_cleaner, unique, task_id):")
                .contains("        api_cleaner.request(");
    }

    @Test
    void theTypeScriptTargetOpensAContextForEachRole(@TempDir Path dir) throws Exception {
        EmitReport report = typescript(otherReadsAndCleanerDeletes(), dir);

        assertThat(report.healthy()).as(String.join("\n", report.errors())).isTrue();
        assertThat(Files.readString(dir.resolve("tests/tasks-lifecycle.spec.ts")))
                .contains("  const api = await client(\"owner\");\n  const apiOther = await client(\"other\");\n"
                        + "  const apiCleaner = await client(\"cleaner\");\n")
                .contains("createTask = await api.fetch(")
                .contains("await apiOther.fetch(")
                .contains("cleanup(apiCleaner: APIRequestContext, taskId: string | undefined)")
                .contains("await apiCleaner.fetch(");
    }

    @Test
    void theLoadTargetSendsEachCallAsItsRoleAndRequiresEveryToken(@TempDir Path dir) throws Exception {
        TestModel model = otherReadsAndCleanerDeletes();
        TestModel mixed = K6LoadEmitterTest.withLoad(model, new TestModel.Load(
                List.of(new TestModel.MixEntry(CHAIN, 1)), model.load().plan(), model.load().serviceLevel()));

        EmitReport report = new K6LoadEmitter(K6LoadEmitterTest.k6Available(), K6LoadEmitterTest.k6())
                .emit(mixed, dir);

        assertThat(report.healthy()).as(String.join("\n", report.errors())).isTrue();
        assertThat(Files.readString(dir.resolve("load.ts")))
                .contains("const ROLES: string[] = [\"owner\", \"other\", \"cleaner\"];")
                .containsSubsequence("headers: headers(\"owner\", {", "headers: headers(\"other\"),",
                        "headers: headers(\"cleaner\"),");
        assertThat(Files.readString(dir.resolve("load-settings.yml")))
                .contains("\"[TESTFORGE_ROLE_OTHER_TOKEN]\": ${TESTFORGE_ROLE_OTHER_TOKEN:}");
    }

    /** No step acts as the chain: a client nobody uses is what ruff and tsc refuse, so none is opened. */
    @Test
    void aChainWhoseStepsAllNameAnotherRoleOpensNoClientOfItsOwn(@TempDir Path dir) throws Exception {
        TestModel model = withRoles(OpenApiTestModelBuilderTest.model("write-chain-demo", "owner"),
                Map.of(CHAIN + ".0", "other", CHAIN + ".1", "other", CHAIN + ".2", "other"));

        EmitReport python = new PythonPytestEmitter(true, PythonPytestEmitterTest.python())
                .emit(model, dir.resolve("python"));
        EmitReport typescript = typescript(model, dir.resolve("typescript"));
        EmitReport java = new JavaJunitEmitter("com.example.generated").emit(model, dir.resolve("java"));

        assertThat(List.of(python, typescript, java)).allSatisfy(report ->
                assertThat(report.healthy()).as(report.target() + " " + report.errors()).isTrue());
        assertThat(Files.readString(dir.resolve("python/tests/test_tasks_lifecycle.py")))
                .contains("    api_other = client(\"other\")\n").doesNotContain("api = client(");
        assertThat(Files.readString(dir.resolve("typescript/tests/tasks-lifecycle.spec.ts")))
                .doesNotContain("const api = ");
    }

    @Test
    void aStepRoleThatCannotNameAnEnvironmentVariableIsRefusedByEveryTarget(@TempDir Path dir) {
        TestModel model = withRoles(OpenApiTestModelBuilderTest.model("write-chain-demo", "owner"),
                Map.of(CHAIN + ".1", "other\"); evil(\""));

        assertThatThrownBy(() -> new JavaJunitEmitter("com.example.generated", false).emit(model, dir))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PythonPytestEmitter(false, null).emit(model, dir))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TypeScriptPlaywrightEmitter(false, null).emit(model, dir))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new K6LoadEmitter(false, null).emit(model, dir))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(dir).isEmptyDirectory();
    }

    /** With the toolchain, {@code tsc} and Playwright judge the project; without it only the text is. */
    private static EmitReport typescript(TestModel model, Path project) throws Exception {
        boolean toolchain = TypeScriptPlaywrightEmitterTest.toolchain();
        if (toolchain) {
            TypeScriptPlaywrightEmitterTest.install(project);
        }
        return new TypeScriptPlaywrightEmitter(toolchain, null).emit(model, project);
    }
}
