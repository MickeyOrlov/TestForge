package io.testforge.example;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.testforge.api.discovery.ApiSpecSource;
import io.testforge.api.discovery.OpenApiSpecParser;
import io.testforge.artifact.ArtifactSink;
import io.testforge.load.LoadReport;
import io.testforge.load.LoadRunner;
import io.testforge.load.TestForgeLoadAutoConfiguration;
import io.testforge.testgen.EmitReport;
import io.testforge.testgen.JavaJunitEmitter;
import io.testforge.testgen.K6LoadEmitter;
import io.testforge.testgen.OpenApiTestModelBuilder;
import io.testforge.testgen.PythonPytestEmitter;
import io.testforge.testgen.TestModel;
import io.testforge.testgen.TestModelJson;
import io.testforge.testgen.TypeScriptPlaywrightEmitter;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.FileSystemResource;

/**
 * E1 of #187, its last criterion: a generated test, reviewed, reproduces the business-security example
 * ({@link BusinessScenarioGenerationExampleTest}) against the same API — green on the one that keeps its rules,
 * red on the one that does not.
 *
 * <p>The document gives the calls and nothing about rights. {@link #reviewed} is the person's part, and only
 * theirs: who reads whose order, what each call must answer, and the read that looks at the price again after a
 * refused write. Java runs in the default build; Python, TypeScript and k6 when {@code TESTFORGE_PYTHON},
 * {@code TESTFORGE_NODE_MODULES} and {@code TESTFORGE_K6} name them.
 */
class BusinessDraftReproductionExampleTest {

    private static final String PACKAGE = "io.testforge.generated.business";
    private static final String DRAFT = "orders.orders-lifecycle";
    private static final String FOREIGN = "orders.foreign-read";

    private final String owner = "synthetic-owner-" + UUID.randomUUID();
    private final String other = "synthetic-other-" + UUID.randomUUID();

    @TempDir
    Path dir;

    @Test
    void theReviewedJavaTestsPassTheSecureApiAndCatchTheBrokenOne() throws Exception {
        EmitReport emitted = new JavaJunitEmitter(PACKAGE).emit(reviewed(true), dir);
        assertThat(emitted.compiled()).as(String.join("\n", emitted.errors())).isTrue();

        reproduces(java(emitted));
    }

    /** Why the read after the write is the reviewer's to add: 403 says what was answered, not what was done. */
    @Test
    void withoutAReadAfterItARefusedWriteThatHappenedAnywayLooksFine() throws Exception {
        EmitReport emitted = new JavaJunitEmitter(PACKAGE).emit(reviewed(false), dir);

        try (var broken = new OwnedOrdersServer(owner, true)) {
            Run run = run(java(emitted), broken);

            assertThat(run.log()).contains("answered 200, expected").doesNotContain("/price equals before");
        }
    }

    @Test
    void theReviewedPytestTestsPassTheSecureApiAndCatchTheBrokenOne() throws Exception {
        String python = System.getenv("TESTFORGE_PYTHON");
        assumeTrue(python != null && !python.isBlank(), "TESTFORGE_PYTHON names no Python with pytest and httpx");
        EmitReport emitted = new PythonPytestEmitter(true, python).emit(reviewed(true), dir);
        assertThat(emitted.compiled()).as(String.join("\n", emitted.errors())).isTrue();

        reproduces(List.of(python, "-I", "-B", "-m", "pytest", "-q", "-p", "no:cacheprovider"));
    }

    @Test
    void theReviewedPlaywrightTestsPassTheSecureApiAndCatchTheBrokenOne() throws Exception {
        assumeTrue(TypeScriptTestGenerationExampleTest.toolchain(),
                "node, or TESTFORGE_NODE_MODULES with typescript and @playwright/test, is missing");
        TypeScriptTestGenerationExampleTest.install(dir);
        EmitReport emitted = new TypeScriptPlaywrightEmitter(true, null).emit(reviewed(true), dir);
        assertThat(emitted.compiled()).as(String.join("\n", emitted.errors())).isTrue();

        reproduces(List.of("node", "node_modules/@playwright/test/cli.js", "test"));
    }

    /** Under load only statuses count against a step; the price read back is a k6 check, which fails no step. */
    @Test
    void theReviewedLoadActsAsBothRolesAndAForeignReadBreaksItsStep() throws Exception {
        assumeTrue(K6LoadGenerationExampleTest.k6Available(), "TESTFORGE_K6 names no k6 2.3.0");
        ObjectNode tree = (ObjectNode) TestModelJson.tree(reviewed(true));
        ObjectNode load = tree.putObject("load");
        load.putArray("mix").add(load.objectNode().put("chain", DRAFT).put("weight", 1))
                .add(load.objectNode().put("chain", FOREIGN).put("weight", 1));
        load.putObject("plan").put("stepHoldSeconds", 5).put("rampSeconds", 1).putArray("rates").add(4);
        load.putObject("serviceLevel").put("maxP95Millis", 2000).put("maxErrorRate", 0.01).put("minDelivered", 0.75);
        EmitReport emitted = new K6LoadEmitter(true, K6LoadGenerationExampleTest.k6())
                .emit(TestModelJson.read(tree).reassessed(), dir);
        assertThat(emitted.compiled()).as(String.join("\n", emitted.errors())).isTrue();

        try (var secure = new OwnedOrdersServer(owner, false); var broken = new OwnedOrdersServer(owner, true)) {
            LoadReport kept = load(secure);
            assertThat(kept.outcome()).as(kept.detail()).isEqualTo(LoadReport.Outcome.PASSED);
            assertThat(kept.capacity().steps()).singleElement()
                    .satisfies(step -> assertThat(step.held()).as(step.toString()).isTrue());
            assertThat(secure.calls).contains("owner POST", "owner PATCH", "other GET", "owner DELETE")
                    .doesNotContain("other POST", "other DELETE");
            assertThat(secure.orders).isEmpty();

            assertThat(load(broken).capacity().steps()).singleElement()
                    .satisfies(step -> assertThat(step.held()).as(step.toString()).isFalse());
        }
    }

    // ---------------------------------------------------------------- the person's part

    /**
     * The drafted chain — create, read, change, delete, all as the owner — with its statuses filled in, the price
     * remembered before the change and read again after it; and a chain of the reviewer's own, where the other role
     * reads the owner's order. Cleanup stays the owner's.
     */
    private static TestModel reviewed(boolean readAfterWrite) {
        String location = "classpath:security/orders-linked.openapi.json";
        TestModel draft = new OpenApiTestModelBuilder().build(new OpenApiTestModelBuilder.SpecDocument("orders",
                location, new OpenApiSpecParser().parse(new ApiSpecSource("orders", location))), "owner");
        // the generator assumes no right: no second role, no expected status
        assertThat(draft.review().status()).isEqualTo("needs_review");
        assertThat(draft.chains()).singleElement().satisfies(chain -> {
            assertThat(chain.id()).isEqualTo(DRAFT);
            assertThat(chain.allSteps()).allMatch(step -> step.role() == null);
        });

        ObjectNode tree = (ObjectNode) TestModelJson.tree(draft);
        tree.withArray("roles").add("other");
        ArrayNode checks = tree.withArray("checks");
        checks.removeAll();
        ObjectNode chain = (ObjectNode) tree.path("chains").path(0);
        ObjectNode foreign = chain.deepCopy().put("id", FOREIGN);
        ArrayNode steps = (ArrayNode) chain.path("steps");
        ObjectNode read = (ObjectNode) steps.path(1);
        ObjectNode again = read.deepCopy();
        read.putArray("captures").addObject().put("name", "before").put("pointer", "/price");

        expect(checks, steps.path(0), 201);
        expect(checks, read, 200);
        expect(checks, steps.path(2), 403);
        expect(checks, chain.path("cleanup").path(0), 204);
        if (readAfterWrite) {
            steps.add(again.put("id", DRAFT + ".after"));
            unchanged(expect(checks, again, 200));
        }

        ArrayNode others = foreign.putArray("steps");
        expect(checks, others.add(((ObjectNode) chain.path("steps").path(0)).deepCopy().put("id", FOREIGN + ".create"))
                .path(0), 201);
        expect(checks, others.add(read.deepCopy().put("id", FOREIGN + ".own")).path(1), 200);
        ObjectNode asOther = again.deepCopy().put("id", FOREIGN + ".foreign").put("role", "other");
        expect(checks, others.add(asOther).path(2), 403);
        ObjectNode cleanup = (ObjectNode) foreign.path("cleanup").path(0);
        expect(checks, cleanup.put("id", FOREIGN + ".cleanup"), 204);
        ((ArrayNode) tree.path("chains")).add(foreign);

        TestModel reviewed = TestModelJson.read(tree).reassessed();
        assertThat(reviewed.review().status()).as(reviewed.review().toString()).isEqualTo("ready");
        return reviewed;
    }

    private static ObjectNode expect(ArrayNode checks, JsonNode step, int status) {
        ObjectNode check = checks.addObject().put("step", step.path("id").asText());
        check.putArray("expectedStatuses").add(status);
        check.putArray("documentedStatuses");
        check.putArray("invariants");
        return check;
    }

    private static void unchanged(ObjectNode check) {
        check.withArray("invariants").addObject().put("pointer", "/price").put("equalsCapture", "before");
    }

    // ---------------------------------------------------------------- the runs

    private void reproduces(List<String> command) throws Exception {
        try (var secure = new OwnedOrdersServer(owner, false); var broken = new OwnedOrdersServer(owner, true)) {
            Run kept = run(command, secure);

            assertThat(kept.exitCode()).as(kept.log()).isZero();
            // both cases as the example runs them: the owner creates, checks and removes; the other role only reads
            assertThat(secure.calls).containsExactlyInAnyOrder(
                    "owner POST", "owner GET", "owner PATCH", "owner GET", "owner DELETE",
                    "owner POST", "owner GET", "other GET", "owner DELETE");
            assertThat(secure.ids).hasSize(2);
            assertThat(secure.orders).isEmpty();

            Run caught = run(command, broken);

            assertThat(caught.exitCode()).as(caught.log()).isNotZero();
            assertThat(caught.log())
                    .as("the write that was refused and happened").contains("GET /orders/{id} /price equals before")
                    .as("the order read by somebody else").contains("GET /orders/{id} answered 200, expected");
            // a failed check still removes what the test created
            assertThat(broken.ids).hasSize(2);
            assertThat(broken.orders).isEmpty();
        }
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                assertThat(Files.readAllBytes(file)).as(file.toString()).asString()
                        .doesNotContain(owner).doesNotContain(other);
            }
        }
    }

    private record Run(int exitCode, String log) {
    }

    private List<String> java(EmitReport emitted) {
        return new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", String.join(File.pathSeparator, emitted.classesDir(),
                        dir.resolve("src/test/resources").toString(), System.getProperty("java.class.path")),
                "org.junit.platform.console.ConsoleLauncher", "execute", "--select-package", PACKAGE,
                "--disable-banner", "--details=none"));
    }

    /** The generated project in its own process, as a team starts it: target and both tokens from the environment. */
    private Run run(List<String> command, OwnedOrdersServer server) throws Exception {
        Path log = Files.createTempFile("testforge-business-draft", ".log");
        try {
            ProcessBuilder process = new ProcessBuilder(command).directory(dir.toFile())
                    .redirectErrorStream(true).redirectOutput(log.toFile());
            process.environment().put("TESTFORGE_BASE_URL", server.url());
            process.environment().put("TESTFORGE_ROLE_OWNER_TOKEN", owner);
            process.environment().put("TESTFORGE_ROLE_OTHER_TOKEN", other);
            process.environment().put("NO_COLOR", "1");
            Process started = process.start();
            if (!started.waitFor(180, TimeUnit.SECONDS)) {
                started.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
                throw new AssertionError("the generated tests did not finish: " + Files.readString(log));
            }
            return new Run(started.exitValue(), Files.readString(log));
        } finally {
            Files.deleteIfExists(log);
        }
    }

    private LoadReport load(OwnedOrdersServer server) {
        LoadReport[] report = new LoadReport[1];
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TestForgeLoadAutoConfiguration.class))
                .withBean(ArtifactSink.class, () -> ArtifactSink.NO_OP)
                .withInitializer(context -> {
                    try {
                        new YamlPropertySourceLoader()
                                .load("load-settings", new FileSystemResource(dir.resolve(K6LoadEmitter.SETTINGS)))
                                .forEach(source -> context.getEnvironment().getPropertySources().addLast(source));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                })
                .withPropertyValues(
                        "TESTFORGE_ROLE_OWNER_TOKEN=" + owner, "TESTFORGE_ROLE_OTHER_TOKEN=" + other,
                        "forge.load.command=" + K6LoadGenerationExampleTest.k6(),
                        "forge.load.script=" + dir.resolve(K6LoadEmitter.SCRIPT),
                        "forge.load.base-url=" + server.url(),
                        "forge.load.output-dir=" + dir.resolve("runs"))
                .run(context -> report[0] = context.getBean(LoadRunner.class).run());
        return report[0];
    }
}
