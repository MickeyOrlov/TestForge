package io.testforge.testgen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.testforge.api.discovery.TestForgeApiDiscoveryAutoConfiguration;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * {@code business-scenario-drafts.json} into the test model. The drafts here have the shape module-security writes;
 * {@code ScenarioDraftTestsExampleTest} in example-tests takes the ones it really wrote.
 */
class ScenarioDraftsTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CHAIN = "scenario.foreign-read";

    @TempDir
    Path dir;

    // ---------------------------------------------------------------- what a draft becomes

    @Test
    void aDraftBecomesAChainWithItsRolesCapturesAndCleanupAndNothingFilledIn() throws Exception {
        TestModel plain = OpenApiTestModelBuilderTest.model("write-chain-demo", "owner");

        TestModel model = merge(report(draft("foreign-read"))).model();

        TestModel.Chain chain = model.chain(CHAIN).orElseThrow();
        assertThat(chain.steps()).extracting(TestModel.Step::id).containsExactly(
                CHAIN + ".step0", CHAIN + ".owner-control", CHAIN + ".probe", CHAIN + ".verify");
        assertThat(chain.allSteps()).extracting(TestModel.Step::operation).containsExactly(
                "write-chain-demo.createTask", "write-chain-demo.getTask", "write-chain-demo.getTask",
                "write-chain-demo.getTask", "write-chain-demo.deleteTask");
        assertThat(chain.allSteps()).extracting(chain::roleOf)
                .containsExactly("owner", "owner", "other", "owner", "owner");
        assertThat(chain.steps().getFirst().captures()).containsExactly(
                new TestModel.Capture("capture_step0_0", "/id"));
        assertThat(chain.cleanup().getFirst().bindings()).containsExactly(
                new TestModel.Binding("path", "taskId", "capture_step0_0", null));
        // generated is not verified: no phase and no kind says what a call must answer
        assertThat(model.checks().stream().filter(check -> check.step().startsWith(CHAIN))).hasSize(5)
                .allSatisfy(check -> {
                    assertThat(check.expectedStatuses()).isEmpty();
                    assertThat(check.invariants()).isEmpty();
                });
        assertThat(model.input(CHAIN + ".input_step0_body").orElseThrow()).satisfies(input -> {
            assertThat(input.needsReview()).isTrue();
            assertThat(input.placeholder().toString()).isEqualTo("{\"title\":\"title-${unique}\"}");
        });
        assertThat(model.provenance().sources()).last().satisfies(source -> {
            assertThat(source.kind()).isEqualTo("scenario");
            assertThat(source.id()).isEqualTo("foreign-read");
        });
        assertThat(model.roles()).containsExactly("owner", "other");

        // what the document gave stays as it was: its chains come first, and no load mix gets a chain that writes
        assertThat(model.chains().subList(0, plain.chains().size())).isEqualTo(plain.chains());
        assertThat(model.load()).isEqualTo(plain.load());
        assertThat(OpenApiTestModelBuilderTest.schema().validate(TestModelJson.tree(model))).isEmpty();
        assertThat(TestModelJson.read(TestModelJson.write(model))).isEqualTo(model);
    }

    @Test
    void everythingTheDraftOwesIsAReviewItem() throws Exception {
        ScenarioDrafts.Merged merged = merge(report(draft("foreign-read")));

        assertThat(merged.model().review().items()).last().satisfies(item -> {
            assertThat(item.status()).isEqualTo("needs_review");
            assertThat(item.needs()).containsExactly(
                    "cleanup policy of DELETE /api/v1/tasks/{taskId}: confirm disposable fixture and delete policy",
                    "coverage: review all document cells and explicit exclusions",
                    "request body of POST /api/v1/tasks",
                    "expected status of POST /api/v1/tasks (documented: 201)",
                    "link response of POST /api/v1/tasks: review source status 201",
                    "expected status of GET /api/v1/tasks/{taskId} (documented: 200)",
                    "relationship of GET /api/v1/tasks/{taskId}: review matching entity read and shared bindings",
                    "expected status of GET /api/v1/tasks/{taskId} (documented: 200)",
                    // asked about step1, as files written before the generator named the probe here have it
                    "relationship of GET /api/v1/tasks/{taskId}: same entity path is only a relationship hint",
                    "expected status of GET /api/v1/tasks/{taskId} (documented: 200)",
                    "what GET /api/v1/tasks/{taskId} must still show after GET /api/v1/tasks/{taskId} as other,"
                            + " compared with the read before it: a status says what was answered, not what was done"
                            + " (declare persisted state invariants after probe)",
                    "expected status of DELETE /api/v1/tasks/{taskId} (documented: 204)");
        });
        assertThat(merged.outcomes()).singleElement().satisfies(outcome -> {
            assertThat(outcome.chain()).isEqualTo(CHAIN);
            assertThat(outcome.calls()).first().isEqualTo("POST /api/v1/tasks");
            // a whole body is not a field: said, not dropped
            assertThat(outcome.notes()).singleElement().asString()
                    .startsWith("owner-control: the draft keeps the whole body of GET /api/v1/tasks/{taskId} as before");
        });
    }

    @Test
    void whatTheModelHasNoFieldForIsAMarkerAndANote() throws Exception {
        ObjectNode draft = draft("foreign-read");
        need(draft, "suite", "tenant-policy", "declare-distinct-owner-and-actor-tenant-aliases");
        need(draft, "probe", "assertions", "declare-absent-response-fields");
        need(draft, "probe", "invariants", "declare-all-items-isolation-and-bounded-pagination");

        ScenarioDrafts.Merged merged = merge(report(draft));

        assertThat(merged.outcomes().getFirst().notes())
                .anyMatch(note -> note.startsWith("suite: declare distinct owner and actor tenant aliases"))
                .anyMatch(note -> note.startsWith("probe: declare absent response fields"))
                .anyMatch(note -> note.startsWith("probe: declare all items isolation"));
        TestModel.Chain chain = merged.model().chain(CHAIN).orElseThrow();
        assertThat(chain.needs()).contains("tenant policy: declare distinct owner and actor tenant aliases");
        assertThat(chain.steps().get(2).needs()).contains(
                "assertions of GET /api/v1/tasks/{taskId}: declare absent response fields",
                "invariants of GET /api/v1/tasks/{taskId}: declare all items isolation and bounded pagination");
    }

    @Test
    void aBlockedDraftGivesNoTestAndSaysWhy() throws Exception {
        ObjectNode blocked = JSON.createObjectNode().put("id", "ambiguous").put("status", "blocked");
        blocked.putArray("chain");
        blocked.putArray("needs");
        blocked.putNull("suite");
        need(blocked, "suite", "blocked", "no-unique-bounded-operation-chain-use-waypoints");

        ScenarioDrafts.Merged merged = merge(report(blocked, draft("foreign-read")));

        assertThat(merged.outcomes()).extracting(ScenarioDrafts.Outcome::status)
                .containsExactly("blocked", "needs_review");
        assertThat(merged.outcomes().getFirst().notes())
                .containsExactly("no unique bounded operation chain use waypoints");
        assertThat(merged.model().chain("scenario.ambiguous")).isEmpty();
    }

    @Test
    void aRequestTheModelCannotSendBlocksItsDraft() throws Exception {
        ObjectNode parameter = draft("whole-body-parameter");
        step(parameter, 0).withObject("/captures").put("capture_step0_0", "");
        ObjectNode body = draft("captured-body");
        step(body, 2).withObject("/request").put("body", "\"${capture_step0_0}\"");

        ScenarioDrafts.Merged merged = merge(report(parameter, body));

        assertThat(merged.outcomes()).extracting(ScenarioDrafts.Outcome::status).containsOnly("blocked");
        assertThat(merged.outcomes().get(0).notes()).first().asString().contains("is a whole response body");
        assertThat(merged.outcomes().get(1).notes()).containsExactly("probe: the body of GET /api/v1/tasks/{taskId}"
                + " comes from an earlier response, and the model sends only inputs as bodies");
        assertThat(merged.model()).isEqualTo(OpenApiTestModelBuilderTest.model("write-chain-demo", "owner"));
    }

    /** The generator reads the parent of an item with the item's parameters, and deletes without a required query. */
    @Test
    void aParameterThatIsNotSentIsSaid() throws Exception {
        TestModel document = OpenApiTestModelBuilderTest.fromYaml(dir, "tasks", """
                openapi: 3.0.3
                info: {title: Tasks, version: 1.0.0}
                paths:
                  /api/v1/tasks:
                    post: {operationId: createTask, responses: {'201': {description: Created}}}
                  /api/v1/tasks/{taskId}:
                    parameters: [{name: taskId, in: path, required: true, schema: {type: string}}]
                    get: {operationId: getTask, responses: {'200': {description: OK}}}
                    delete:
                      operationId: deleteTask
                      parameters: [{name: reason, in: query, required: true, schema: {type: string}}]
                      responses: {'204': {description: Deleted}}
                """);
        ObjectNode draft = draft("foreign-read");
        step(draft, 1).withObject("/request/pathParameters").put("itemId", "${input_probe_path_itemId}");

        ScenarioDrafts.Merged merged = ScenarioDrafts.read(write(report(draft))).addTo(document, "tasks");

        assertThat(merged.outcomes().getFirst().notes()).contains(
                "owner-control: path parameter itemId is not in GET /api/v1/tasks/{taskId} and is not sent");
        assertThat(merged.model().chain(CHAIN).orElseThrow().cleanup().getFirst().needs()).containsExactly(
                "query parameter reason of DELETE /api/v1/tasks/{taskId}: the document requires it and the draft"
                        + " sends none");
    }

    @Test
    void everyTargetShowsWhatIsOwedAtItsCall() throws Exception {
        TestModel merged = merge(report(draft("foreign-read"))).model();
        TestModel model = K6LoadEmitterTest.withLoad(merged, new TestModel.Load(
                List.of(new TestModel.MixEntry(CHAIN, 1)), merged.load().plan(), merged.load().serviceLevel()));

        EmitReport java = new JavaJunitEmitter("com.example.generated").emit(model, dir.resolve("java"));
        EmitReport python = new PythonPytestEmitter(true, PythonPytestEmitterTest.python())
                .emit(model, dir.resolve("python"));
        boolean toolchain = TypeScriptPlaywrightEmitterTest.toolchain();
        if (toolchain) {
            TypeScriptPlaywrightEmitterTest.install(dir.resolve("typescript"));
        }
        EmitReport typescript = new TypeScriptPlaywrightEmitter(toolchain, null).emit(model, dir.resolve("typescript"));
        EmitReport k6 = new K6LoadEmitter(K6LoadEmitterTest.k6Available(), K6LoadEmitterTest.k6())
                .emit(model, dir.resolve("k6"));

        assertThat(List.of(java, python, typescript, k6)).allSatisfy(report ->
                assertThat(report.healthy()).as(report.target() + " " + report.errors()).isTrue());
        for (String file : List.of("java/src/test/java/com/example/generated/ScenarioForeignReadTest.java",
                "python/tests/test_scenario_foreign_read.py", "typescript/tests/scenario-foreign-read.spec.ts",
                "k6/load.ts")) {
            // what concerns the whole test comes before the first call, the rest at the call it is about
            assertThat(Files.readString(dir.resolve(file))).as(file).containsSubsequence(
                    "cleanup policy of DELETE", "coverage: review all", "request body of POST",
                    "expected status of POST", "link response of POST", "relationship of GET", "must still show after");
        }
    }

    // ---------------------------------------------------------------- what is refused

    static Stream<Arguments> refusals() {
        return Stream.of(
                refusal("an operation the document does not have", "which the document does not have", draft ->
                        step(draft, 2).withObject("/request").put("pathTemplate", "/api/v1/gone/{taskId}")),
                refusal("a step twice", "step probe is there twice", draft -> step(draft, 3).put("id", "probe")),
                refusal("a capture twice", "capture capture_step0_0 is made twice", draft ->
                        step(draft, 1).withObject("/captures").put("capture_step0_0", "/id")),
                refusal("a name nothing captured", "which no earlier step captures", draft ->
                        step(draft, 1).withObject("/request/pathParameters").put("taskId", "${later}")),
                refusal("an observed id", "is a value; a draft holds only", draft ->
                        step(draft, 1).withObject("/request/pathParameters").put("taskId", "7f3a-secret")),
                refusal("an observed body", "the request body is a value", draft ->
                        step(draft, 0).withObject("/request").put("body", "{\"title\":\"7f3a-secret\"}")),
                refusal("a parameter without a value", "gives no value for {taskId}", draft ->
                        step(draft, 1).withObject("/request/pathParameters").removeAll()),
                refusal("a question about no step", "which it does not have", draft ->
                        need(draft, "step9", "relationship", "review")),
                refusal("reviewed statuses", "drafts[0].suite.cases[0].steps[0]", draft ->
                        step(draft, 0).withArray("/statuses").add(201)),
                refusal("an assertion", "drafts[0].suite.cases[0].steps[3]", draft ->
                        step(draft, 3).withArray("/assertions").addObject().put("expected", "7f3a-secret")),
                refusal("tenants", "drafts[0].suite", draft -> draft.withObject("/suite/tenants").put("owner", "a")),
                refusal("an unknown field", "drafts[0].suite.cases[0].steps[0].pagination", draft ->
                        step(draft, 0).putObject("pagination")),
                refusal("a missing field", "drafts[0].suite.cases[0].steps[0]", draft ->
                        step(draft, 0).remove("role")),
                refusal("an unknown phase", "drafts[0].suite.cases[0].steps[0].phase", draft ->
                        step(draft, 0).put("phase", "7f3a-secret")),
                refusal("a role that is code", "drafts[0].suite.cases[0].steps[0]", draft ->
                        step(draft, 0).put("role", "x\"); System.exit(1); //")),
                refusal("a pointer that is code", "drafts[0].suite.cases[0].steps[0]", draft ->
                        step(draft, 0).withObject("/captures").put("x", "/id\"); //")),
                refusal("a path that is code", "drafts[0].suite.cases[0].steps[0].request", draft ->
                        step(draft, 0).withObject("/request").put("pathTemplate", "/api\n//")),
                refusal("a reason that is code", "drafts[0].needs[", draft ->
                        need(draft, "probe", "relationship", "x\nreview")),
                refusal("a status of its own", "drafts[0]", draft -> draft.put("status", "ready")),
                refusal("another suite's id", "drafts[0]", draft -> draft.withObject("/suite").put("id", "another")),
                refusal("an id that is a path", "drafts[0]", draft -> draft.put("id", "../../escape")));
    }

    private static Arguments refusal(String name, String says, Consumer<ObjectNode> broken) {
        return Arguments.of(name, says, broken);
    }

    /** One wrong draft refuses the file, the good one next to it included, and the reason never quotes the file. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("refusals")
    void aDraftThatIsNotWhatTheGeneratorWritesIsRefusedWhole(String name, String says, Consumer<ObjectNode> broken)
            throws Exception {
        ObjectNode draft = draft("foreign-read");
        broken.accept(draft);

        TestgenReport.Spec spec = generate(write(report(draft, draft("good"))));

        assertThat(spec.failure()).startsWith("the scenario drafts could not be used: ").contains(says)
                .doesNotContain("7f3a-secret", "System.exit", "\n", "escape");
        assertThat(spec.emits()).isEmpty();
        assertThat(dir.resolve("out")).isDirectoryNotContaining(path -> !path.endsWith("report.md"));
    }

    /** {@code a-b} and {@code AB} would name one test class and one file, and a file is written once. */
    @ParameterizedTest
    @ValueSource(strings = {"foreign-read", "foreign_read", "ForeignRead"})
    void twoDraftsOfOneNameAreRefused(String id) throws Exception {
        Path file = write(report(draft("foreign-read"), draft(id)));

        assertThatThrownBy(() -> ScenarioDrafts.read(file)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("is there twice");
    }

    @Test
    void aFileThatIsNotADraftReportIsRefused() throws Exception {
        String good = JSON.writeValueAsString(report(draft("foreign-read")));

        refused(good.replace("\"formatVersion\":1", "\"formatVersion\":2"), "of format version 1");
        refused(good.replace("\"formatVersion\":1", "\"formatVersion\":\"1\""), "of format version 1");
        refused("[]", "of format version 1");
        refused("", "of format version 1");
        refused(good.substring(0, good.length() / 2), "is not JSON");
        refused(good + "{}", "is not a draft report: its content");
        refused(good.replace("\"status\":", "\"id\":\"x\",\"status\":"), "is not JSON");
        refused("[".repeat(100_000), "is not JSON");
        refused(" ".repeat(ScenarioDrafts.MAX_BYTES + 1), "is larger than 16 MiB");
        ObjectNode many = report();
        for (int i = 0; i < 501; i++) {
            many.withArray("/drafts").add(draft("draft" + i));
        }
        refused(JSON.writeValueAsString(many), "is not a draft report");
        assertThatThrownBy(() -> ScenarioDrafts.read(dir.resolve("missing.json")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cannot be read");
    }

    private void refused(String content, String says) throws Exception {
        Path file = Files.writeString(dir.resolve("drafts.json"), content);
        assertThatThrownBy(() -> ScenarioDrafts.read(file)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(says);
    }

    // ---------------------------------------------------------------- the runner and the command

    @Test
    void theCommandTakesADraftFileForASpecAndKeepsTheTestsItWrote() throws Exception {
        String[] arguments = {
                "--set", "forge.api-discovery.specs.tasks.location=classpath:openapi/write-chain-demo.yaml",
                "--set", "output-dir=" + dir.resolve("out"), "--set", "check=false",
                "--set", "scenario-drafts.tasks=" + write(report(draft("foreign-read")))};
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        assertThat(run(arguments, out, new ByteArrayOutputStream())).isEqualTo(TestgenCli.PASS);

        assertThat(out.toString(StandardCharsets.UTF_8))
                .contains("- scenario draft foreign-read: needs_review — POST /api/v1/tasks → ")
                .contains("  - owner-control: the draft keeps the whole body");
        Path test = dir.resolve("out/tasks/java-junit/src/test/java/io/testforge/generated/tests/"
                + "ScenarioForeignReadTest.java");
        assertThat(test).exists();
        Files.writeString(test, "// the team's\n");

        assertThat(run(arguments, out, new ByteArrayOutputStream())).isEqualTo(TestgenCli.PASS);
        assertThat(Files.readString(test)).isEqualTo("// the team's\n");
    }

    @Test
    void draftsForASpecThatIsNotConfiguredAreRefused() {
        ByteArrayOutputStream err = new ByteArrayOutputStream();

        assertThat(run(new String[] {
                "--set", "forge.api-discovery.specs.tasks.location=classpath:openapi/write-chain-demo.yaml",
                "--set", "output-dir=" + dir.resolve("out"), "--set", "scenario-drafts.orders=drafts.json"},
                new ByteArrayOutputStream(), err)).isEqualTo(TestgenCli.NOTHING);

        assertThat(err.toString(StandardCharsets.UTF_8)).contains("forge.testgen.scenario-drafts names orders");
        assertThat(dir.resolve("out")).doesNotExist();
    }

    private static int run(String[] arguments, ByteArrayOutputStream out, ByteArrayOutputStream err) {
        return TestgenCli.run(arguments, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    private TestgenReport.Spec generate(Path drafts) {
        TestgenReport.Spec[] spec = new TestgenReport.Spec[1];
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        TestForgeApiDiscoveryAutoConfiguration.class, TestForgeTestgenAutoConfiguration.class))
                .withPropertyValues("forge.testgen.enabled=true", "forge.testgen.check=false",
                        "forge.testgen.output-dir=" + dir.resolve("out"),
                        "forge.testgen.scenario-drafts.tasks=" + drafts,
                        "forge.api-discovery.specs.tasks.location=classpath:openapi/write-chain-demo.yaml")
                .run(context -> spec[0] = context.getBean(TestgenRunner.class).generate().specs().getFirst());
        return spec[0];
    }

    // ---------------------------------------------------------------- drafts as module-security writes them

    private ScenarioDrafts.Merged merge(ObjectNode report) throws Exception {
        return ScenarioDrafts.read(write(report))
                .addTo(OpenApiTestModelBuilderTest.model("write-chain-demo", "owner"), "write-chain-demo");
    }

    private Path write(ObjectNode report) throws Exception {
        return Files.writeString(dir.resolve("business-scenario-drafts.json"), JSON.writeValueAsString(report));
    }

    private static ObjectNode report(ObjectNode... drafts) {
        ObjectNode report = JSON.createObjectNode().put("formatVersion", 1);
        report.putArray("operations").addObject().put("key", "POST /api/v1/tasks");
        report.putArray("links");
        report.putArray("drafts").addAll(List.of(drafts));
        return report;
    }

    /** The owner creates and reads, the other role reads, the owner reads again and deletes. */
    private static ObjectNode draft(String id) {
        ObjectNode draft = JSON.createObjectNode().put("id", id).put("status", "needs_review");
        draft.putArray("chain").add("POST /api/v1/tasks").add("GET /api/v1/tasks/{taskId}");
        draft.putArray("needs");
        need(draft, "step0", "link-response", "review-source-status-201");
        need(draft, "step1", "relationship", "same-entity-path-is-only-a-relationship-hint");
        need(draft, "owner-control", "relationship", "review-matching-entity-read-and-shared-bindings");
        need(draft, "cleanup", "cleanup-policy", "confirm-disposable-fixture-and-delete-policy");
        for (String step : List.of("step0", "owner-control", "probe", "verify", "cleanup")) {
            need(draft, step, "statuses", "declare-reviewed-expected-statuses");
        }
        need(draft, "step0", "input", "supply-project-fixture-or-payload-value").put("binding", "input_step0_body");
        need(draft, "verify", "assertions", "declare-persisted-state-invariants-after-probe").put("binding", "before");
        need(draft, "suite", "coverage", "review-all-document-cells-and-explicit-exclusions");

        ObjectNode suite = draft.putObject("suite").put("id", id).put("version", "v1");
        suite.putArray("roles").add("other");
        suite.putArray("checks").add("OBJECT_ACCESS");
        ObjectNode test = suite.putArray("cases").addObject().put("id", id).put("kind", "OBJECT_ACCESS")
                .put("method", "GET").put("path", "/api/v1/tasks/{taskId}").put("role", "other");
        suite.putArray("exclusions");
        suite.putObject("tenants");
        ArrayNode steps = test.putArray("steps");
        step(steps, "step0", "CONTROL", "owner", "POST").withObject("/captures").put("capture_step0_0", "/id");
        step(steps, "owner-control", "CONTROL", "owner", "GET").withObject("/captures").put("before", "");
        step(steps, "probe", "PROBE", "other", "GET");
        step(steps, "verify", "VERIFY", "owner", "GET");
        step(test.putArray("cleanup"), "cleanup", "CONTROL", "owner", "DELETE");
        return draft;
    }

    private static ObjectNode step(ArrayNode steps, String id, String phase, String role, String method) {
        boolean creates = method.equals("POST");
        ObjectNode step = steps.addObject().put("id", id).put("phase", phase).put("role", role);
        ObjectNode request = step.putObject("request").put("method", method)
                .put("pathTemplate", creates ? "/api/v1/tasks" : "/api/v1/tasks/{taskId}");
        ObjectNode path = request.putObject("pathParameters");
        if (!creates) {
            path.put("taskId", "${capture_step0_0}");
        }
        request.putObject("queryParameters");
        request.put("body", creates ? "\"${input_step0_body}\"" : null);
        request.put("contentType", creates ? "application/json" : null);
        step.putArray("statuses");
        step.putArray("assertions");
        step.putObject("captures");
        return step;
    }

    private static ObjectNode step(ObjectNode draft, int index) {
        return (ObjectNode) draft.path("suite").path("cases").path(0).path("steps").path(index);
    }

    private static ObjectNode need(ObjectNode draft, String step, String kind, String reason) {
        return draft.withArray("/needs").addObject().put("step", step).put("kind", kind).putNull("binding")
                .put("reason", reason);
    }
}
