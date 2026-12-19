package io.testforge.example;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.testforge.api.discovery.ApiSpecSource;
import io.testforge.api.discovery.OpenApiSpecParser;
import io.testforge.api.discovery.TestForgeApiDiscoveryAutoConfiguration;
import io.testforge.auth.TestForgeAuthAutoConfiguration;
import io.testforge.core.TestForgeCoreAutoConfiguration;
import io.testforge.http.TestForgeHttpAutoConfiguration;
import io.testforge.load.LoadReport;
import io.testforge.security.BusinessScenarioGenerator;
import io.testforge.security.BusinessScenarioSeed;
import io.testforge.security.BusinessSecuritySuite.Kind;
import io.testforge.security.TestForgeSecurityAutoConfiguration;
import io.testforge.testgen.EmitReport;
import io.testforge.testgen.JavaJunitEmitter;
import io.testforge.testgen.K6LoadEmitter;
import io.testforge.testgen.PythonPytestEmitter;
import io.testforge.testgen.ScenarioDrafts;
import io.testforge.testgen.TestForgeTestgenAutoConfiguration;
import io.testforge.testgen.TestModel;
import io.testforge.testgen.TestModelJson;
import io.testforge.testgen.TestgenReport;
import io.testforge.testgen.TestgenRunner;
import io.testforge.testgen.TypeScriptPlaywrightEmitter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * The drafts module-security writes from the two seeds of {@link BusinessScenarioGenerationExampleTest}, as tests
 * in each language: document → {@code business-scenario-drafts.json} → test model → tests. The file is all the two
 * modules share.
 *
 * <p>A seed says who owns the order and who else tries; the rest is still owed. The draft's tests fail on their
 * review markers and send nothing. {@link #reviewed} is the person's part: statuses, bodies, and what the read after
 * the write must still show. Then they are green on the API that keeps its rules and red on the one that does not.
 * Java runs in the default build; Python, TypeScript and k6 when {@code TESTFORGE_PYTHON},
 * {@code TESTFORGE_NODE_MODULES} and {@code TESTFORGE_K6} name them.
 */
class ScenarioDraftTestsExampleTest {

    private static final String PACKAGE = "io.testforge.generated.scenarios";
    private static final String DOCUMENT = "classpath:security/orders-linked.openapi.json";
    private static final String FIELDS = "scenario.generated-fields";
    private static final String OBJECT = "scenario.generated-object";
    /**
     * The document links create → read → change, so the write's draft reads on the way and again as its control;
     * then it tries the write, reads what is left and removes it. The other role's read has no read on the way.
     */
    private static final String[] CALLS = {
            "owner POST", "owner GET", "owner GET", "owner PATCH", "owner GET", "owner DELETE",
            "owner POST", "owner GET", "other GET", "owner GET", "owner DELETE"};

    @TempDir
    Path dir;

    @Test
    void theDraftSaysWhatIsOwedAndWhoActs() {
        TestModel draft = drafted();

        assertThat(draft.chains()).extracting(TestModel.Chain::id).containsExactly(FIELDS, OBJECT);
        assertThat(draft.chain(FIELDS).orElseThrow()).satisfies(chain ->
                assertThat(chain.allSteps()).extracting(chain::roleOf).containsOnly("owner"));
        assertThat(draft.chain(OBJECT).orElseThrow()).satisfies(chain -> {
            assertThat(chain.steps()).extracting(chain::roleOf).containsExactly("owner", "owner", "other", "owner");
            assertThat(chain.cleanup()).extracting(chain::roleOf).containsExactly("owner");
        });
        // the read after the write is there, and so is the question it has to answer; no right is guessed
        TestModel.Step verify = draft.chain(FIELDS).orElseThrow().steps().getLast();
        assertThat(verify.id()).isEqualTo(FIELDS + ".verify");
        assertThat(verify.needs()).singleElement().asString()
                .startsWith("what GET /orders/{id} must still show after PATCH /orders/{id} as owner");
        assertThat(draft.checks()).allSatisfy(check -> {
            assertThat(check.expectedStatuses()).isEmpty();
            assertThat(check.invariants()).isEmpty();
        });
    }

    /** Read strictly, so every kind of draft the generator writes is tried; the one without a cleanup is blocked. */
    @Test
    void everyKindOfDraftIsTakenAndABlockedOneSaysWhy() {
        List<BusinessScenarioSeed> seeds = new ArrayList<>();
        for (Kind kind : Kind.values()) {
            boolean foreign = kind == Kind.OBJECT_ACCESS || kind == Kind.TENANT_ACCESS;
            boolean writes = kind == Kind.PROPERTY_WRITE || kind == Kind.TRANSITION || kind == Kind.REPLAY;
            seeds.add(seed("kind-" + kind.name().toLowerCase(Locale.ROOT).replace('_', '-'), kind,
                    writes ? "PATCH /orders/{id}" : "GET /orders/{id}", foreign ? "other" : "owner",
                    "DELETE /orders/{id}"));
        }
        seeds.add(seed("no-cleanup", Kind.PROPERTY_WRITE, "PATCH /orders/{id}", "owner", null));

        List<ScenarioDrafts.Outcome> outcomes = generated(seeds.toArray(BusinessScenarioSeed[]::new)).scenarios();

        assertThat(outcomes).hasSize(seeds.size());
        assertThat(outcomes.subList(0, Kind.values().length)).allSatisfy(outcome ->
                assertThat(outcome.status()).as(outcome.toString()).isEqualTo("needs_review"));
        assertThat(outcomes.getLast().status()).isEqualTo("blocked");
        assertThat(outcomes.getLast().notes())
                .containsExactly("generated write chain requires explicit cleanup operation");
    }

    @Test
    void theJavaTestsFailUnreviewedThenPassTheSecureApiAndCatchTheBrokenOne() throws Exception {
        TestModel draft = drafted();
        GeneratedOrdersProject unreviewed = new GeneratedOrdersProject(dir.resolve("draft"));
        EmitReport drafts = new JavaJunitEmitter(PACKAGE).emit(draft, unreviewed.dir());
        assertGenerated(drafts);
        stopsOnReview(unreviewed, unreviewed.java(drafts, PACKAGE));

        GeneratedOrdersProject project = new GeneratedOrdersProject(dir.resolve("reviewed"));
        EmitReport emitted = new JavaJunitEmitter(PACKAGE).emit(reviewed(draft), project.dir());
        assertGenerated(emitted);

        project.reproduces(project.java(emitted, PACKAGE), CALLS);
    }

    @Test
    void thePytestTestsFailUnreviewedThenPassTheSecureApiAndCatchTheBrokenOne() throws Exception {
        String python = System.getenv("TESTFORGE_PYTHON");
        assumeTrue(python != null && !python.isBlank(), "TESTFORGE_PYTHON names no Python with pytest and httpx");
        TestModel draft = drafted();
        GeneratedOrdersProject unreviewed = new GeneratedOrdersProject(dir.resolve("draft"));
        assertGenerated(new PythonPytestEmitter(true, python).emit(draft, unreviewed.dir()));
        stopsOnReview(unreviewed, GeneratedOrdersProject.pytest(python));

        GeneratedOrdersProject project = new GeneratedOrdersProject(dir.resolve("reviewed"));
        assertGenerated(new PythonPytestEmitter(true, python).emit(reviewed(draft), project.dir()));

        project.reproduces(GeneratedOrdersProject.pytest(python), CALLS);
    }

    @Test
    void thePlaywrightTestsFailUnreviewedThenPassTheSecureApiAndCatchTheBrokenOne() throws Exception {
        assumeTrue(TypeScriptTestGenerationExampleTest.toolchain(),
                "node, or TESTFORGE_NODE_MODULES with typescript and @playwright/test, is missing");
        TestModel draft = drafted();
        GeneratedOrdersProject unreviewed = new GeneratedOrdersProject(dir.resolve("draft"));
        TypeScriptTestGenerationExampleTest.install(unreviewed.dir());
        assertGenerated(new TypeScriptPlaywrightEmitter(true, null).emit(draft, unreviewed.dir()));
        stopsOnReview(unreviewed, GeneratedOrdersProject.PLAYWRIGHT);

        GeneratedOrdersProject project = new GeneratedOrdersProject(dir.resolve("reviewed"));
        TypeScriptTestGenerationExampleTest.install(project.dir());
        assertGenerated(new TypeScriptPlaywrightEmitter(true, null).emit(reviewed(draft), project.dir()));

        project.reproduces(GeneratedOrdersProject.PLAYWRIGHT, CALLS);
    }

    /**
     * Drafts write, so no load mix has them until a person adds them. The known limit: under load only statuses
     * count against a step, so the foreign read breaks it and the price that changed is a k6 check, reported only.
     */
    @Test
    void theLoadScriptLoadsUnreviewedAndReviewedItBreaksOnTheForeignRead() throws Exception {
        assumeTrue(K6LoadGenerationExampleTest.k6Available(), "TESTFORGE_K6 names no k6 2.3.0");
        TestModel draft = mixed(drafted());
        GeneratedOrdersProject unreviewed = new GeneratedOrdersProject(dir.resolve("draft"));
        assertGenerated(new K6LoadEmitter(true, K6LoadGenerationExampleTest.k6()).emit(draft, unreviewed.dir()));
        assertThat(Files.readString(unreviewed.dir().resolve(K6LoadEmitter.SCRIPT)))
                .contains("review(\"what GET /orders/{id} must still show after PATCH /orders/{id} as owner");

        GeneratedOrdersProject project = new GeneratedOrdersProject(dir.resolve("reviewed"));
        assertGenerated(new K6LoadEmitter(true, K6LoadGenerationExampleTest.k6()).emit(reviewed(draft), project.dir()));
        try (var untouched = unreviewed.server(false); var secure = project.server(false);
                var broken = project.server(true)) {
            assertThat(unreviewed.load(untouched).outcome()).isNotEqualTo(LoadReport.Outcome.PASSED);
            assertThat(untouched.calls).as("a draft never sends load").isEmpty();

            LoadReport kept = project.load(secure);
            assertThat(kept.outcome()).as(kept.detail()).isEqualTo(LoadReport.Outcome.PASSED);
            assertThat(kept.capacity().steps()).singleElement()
                    .satisfies(step -> assertThat(step.held()).as(step.toString()).isTrue());
            assertThat(secure.orders).isEmpty();

            assertThat(project.load(broken).capacity().steps()).singleElement()
                    .satisfies(step -> assertThat(step.held()).as(step.toString()).isFalse());
        }
    }

    // ---------------------------------------------------------------- the path

    /** Drafts from the document and two seeds, then the model the runner writes; of it, the drafts' chains. */
    private TestModel drafted() {
        TestgenReport.Spec spec = generated(
                seed("generated-fields", Kind.PROPERTY_WRITE, "PATCH /orders/{id}", "owner", "DELETE /orders/{id}"),
                seed("generated-object", Kind.OBJECT_ACCESS, "GET /orders/{id}", "other", "DELETE /orders/{id}"));
        assertThat(spec.scenarios()).extracting(ScenarioDrafts.Outcome::chain).containsExactly(FIELDS, OBJECT);
        ObjectNode tree = (ObjectNode) TestModelJson.tree(TestModelJson.read(Path.of(spec.model())));
        for (Iterator<JsonNode> chains = tree.path("chains").elements(); chains.hasNext(); ) {
            if (!chains.next().path("id").asText().startsWith("scenario.")) {
                chains.remove();
            }
        }
        return TestModelJson.read(tree).reassessed();
    }

    private TestgenReport.Spec generated(BusinessScenarioSeed... seeds) {
        TestgenReport.Spec[] spec = new TestgenReport.Spec[1];
        Path drafts = dir.resolve("security/scenario-drafts/business-scenario-drafts.json");
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TestForgeCoreAutoConfiguration.class,
                        TestForgeHttpAutoConfiguration.class, TestForgeAuthAutoConfiguration.class,
                        TestForgeSecurityAutoConfiguration.class, TestForgeApiDiscoveryAutoConfiguration.class,
                        TestForgeTestgenAutoConfiguration.class))
                .withPropertyValues(
                        "forge.security.output-dir=" + dir.resolve("security"),
                        "forge.api-discovery.specs.orders.location=" + DOCUMENT,
                        "forge.testgen.enabled=true",
                        "forge.testgen.role=owner",
                        "forge.testgen.output-dir=" + dir.resolve("testgen"),
                        "forge.testgen.scenario-drafts.orders=" + drafts)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    context.getBean(BusinessScenarioGenerator.class).generate(
                            new OpenApiSpecParser().parse(new ApiSpecSource("orders", DOCUMENT)),
                            List.of(seeds));
                    spec[0] = context.getBean(TestgenRunner.class).assertGenerated().specs().getFirst();
                });
        return spec[0];
    }

    private static BusinessScenarioSeed seed(String id, Kind kind, String probe, String actor, String cleanup) {
        return new BusinessScenarioSeed(id, "v1", kind, "POST /orders", probe, "owner", actor, List.of(), cleanup);
    }

    private static TestModel mixed(TestModel model) {
        ObjectNode tree = (ObjectNode) TestModelJson.tree(model);
        ObjectNode load = tree.putObject("load");
        ArrayNode mix = load.putArray("mix");
        mix.addObject().put("chain", FIELDS).put("weight", 1);
        mix.addObject().put("chain", OBJECT).put("weight", 1);
        load.putObject("plan").put("stepHoldSeconds", 5).put("rampSeconds", 1).putArray("rates").add(4);
        load.putObject("serviceLevel").put("maxP95Millis", 2000).put("maxErrorRate", 0.01).put("minDelivered", 0.75);
        return TestModelJson.read(tree).reassessed();
    }

    // ---------------------------------------------------------------- the person's part

    /** Every question answered and removed: rights and statuses, the bodies, and the price that must not change. */
    private static TestModel reviewed(TestModel draft) {
        ObjectNode tree = (ObjectNode) TestModelJson.tree(draft);
        for (JsonNode chain : tree.path("chains")) {
            ((ObjectNode) chain).remove("needs");
            for (String part : List.of("steps", "cleanup")) {
                for (JsonNode step : chain.path(part)) {
                    ((ObjectNode) step).remove("needs");
                    if (step.path("id").asText().endsWith(".owner-control")) {
                        ((ObjectNode) step).withArray("captures").addObject()
                                .put("name", "before").put("pointer", "/price");
                    }
                }
            }
        }
        for (JsonNode check : tree.path("checks")) {
            String step = check.path("step").asText();
            ((ObjectNode) check).putArray("expectedStatuses").add(step.endsWith(".probe") ? 403
                    : step.endsWith(".step0") ? 201 : step.endsWith(".cleanup") ? 204 : 200);
            if (step.endsWith(".verify")) {
                ((ObjectNode) check).putArray("invariants").addObject()
                        .put("pointer", "/price").put("equalsCapture", "before");
            }
        }
        for (JsonNode input : tree.path("inputs")) {
            ((ObjectNode) input).put("needsReview", false).putObject("placeholder")
                    .put("price", input.path("name").asText().contains("step0") ? 50 : 0);
        }
        TestModel reviewed = TestModelJson.read(tree).reassessed();
        assertThat(reviewed.review().status()).as(reviewed.review().toString()).isEqualTo("ready");
        return reviewed;
    }

    private static void assertGenerated(EmitReport emitted) {
        assertThat(emitted.compiled()).as(String.join("\n", emitted.errors())).isTrue();
    }

    /** What is owed about the whole test comes first, so a draft creates nothing it would have to remove. */
    private static void stopsOnReview(GeneratedOrdersProject project, List<String> command) throws Exception {
        try (var secure = project.server(false)) {
            GeneratedOrdersProject.Run run = project.run(command, secure);

            assertThat(run.exitCode()).isNotZero();
            assertThat(run.log()).contains("TESTFORGE-REVIEW cleanup policy of DELETE /orders/{id}");
            assertThat(secure.calls).isEmpty();
        }
    }
}
