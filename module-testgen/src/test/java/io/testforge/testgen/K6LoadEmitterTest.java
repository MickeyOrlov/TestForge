package io.testforge.testgen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class K6LoadEmitterTest {

    /** {@code TESTFORGE_K6} when set: a k6 that runs every part of the check; else {@code k6} on the PATH. */
    static String k6() {
        String configured = System.getenv("TESTFORGE_K6");
        return configured == null || configured.isBlank() ? "k6" : configured;
    }

    static boolean k6Available() {
        try {
            Process process = new ProcessBuilder(k6(), "version").redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes());
            return process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0 && output.contains("k6 v");
        } catch (Exception e) {
            return false;
        }
    }

    /** The lifecycle chain of write-chain-demo reviewed, and put in the mix on purpose: it writes. */
    static TestModel reviewedWithWrites() {
        TestModel reviewed = JavaJunitEmitterTest.reviewed(OpenApiTestModelBuilderTest.model("write-chain-demo", null));
        TestModel.Load load = reviewed.load();
        return withLoad(reviewed, new TestModel.Load(
                reviewed.chains().stream().map(chain -> new TestModel.MixEntry(chain.id(), 3)).toList(),
                load.plan(), load.serviceLevel()));
    }

    static TestModel withLoad(TestModel model, TestModel.Load load) {
        return new TestModel(model.formatVersion(), model.provenance(), model.api(), model.chains(), model.roles(),
                model.inputs(), model.checks(), model.mocks(), model.review(), load).reassessed();
    }

    @Test
    void theModelOffersEveryReadingChainAtAStaircaseAPersonSets() {
        TestModel shop = OpenApiTestModelBuilderTest.model("lab-shop", null);
        TestModel tasks = OpenApiTestModelBuilderTest.model("write-chain-demo", null);

        assertThat(shop.load().mix()).extracting(TestModel.MixEntry::chain).containsExactly("lab-shop.getProduct");
        assertThat(shop.load().mix()).extracting(TestModel.MixEntry::weight).containsOnly(1);
        // writing under load is a person's decision: the create-read-delete chain is not offered
        assertThat(tasks.load().mix()).isEmpty();
        assertThat(shop.load().plan()).isEqualTo(new TestModel.Plan(List.of(5.0, 10.0, 20.0, 40.0), 20, 5));
        assertThat(shop.load().serviceLevel()).isEqualTo(new TestModel.ServiceLevel(500, 0.01, 0.95));
    }

    @Test
    void anUnreviewedMixBecomesAScriptWhoseSetupStopsTheRun(@TempDir Path dir) throws Exception {
        EmitReport report = new K6LoadEmitter(false, null).emit(OpenApiTestModelBuilderTest.model("lab-shop", null), dir);

        assertThat(report.classesDir()).isNull();
        assertThat(report.written()).contains("load-settings.yml", "load.ts", "generated/test-model.json",
                "generated/wiremock/mappings/lab-shop.getProduct.json");
        String script = Files.readString(dir.resolve("load.ts"));
        assertThat(script)
                .contains("review(\"expected status of GET /products/{id} (documented: 200, 404)\");")
                .contains("review(\"value of path parameter id for GET /products/{id}\");")
                .contains("throw new Error(\"TESTFORGE-REVIEW \" + pending.join(\"; \"));")
                .contains("executor: \"ramping-arrival-rate\"")
                .contains("[1, getProduct],")
                .contains("function getProduct(): void {")
                .contains("const getProductResponse = http.request(\"GET\", url(\"/products/{id}\", "
                        + "{ \"id\": \"review-id\" }), null, {")
                .contains("tags: { name: \"GET /products/{id}\" },")
                .contains("expectStatus(getProductResponse, \"GET /products/{id}\", [] /* TESTFORGE-REVIEW: the"
                        + " statuses it"
                        + " must answer; documented: 200, 404 */);")
                .contains("export function handleSummary(")
                .doesNotContain("responseCallback")
                .doesNotContain("placeOrder")
                .doesNotContain("testforge.");
        assertThat(Files.readString(dir.resolve("load-settings.yml")))
                .contains("    script: ./load.ts")
                .contains("      rates: 5,10,20,40")
                .contains("      step-hold: 20s")
                .contains("      max-p95-millis: 500")
                .contains("      max-error-rate: 0.01")
                .contains("      min-delivered: 0.95")
                .contains("      fail-on-dropped-iterations: false")
                .doesNotContain("environment:");
    }

    @Test
    void aReviewedChainThatWritesRunsWhollyAndAlwaysCleansUp(@TempDir Path dir) throws Exception {
        TestModel model = reviewedWithWrites();

        EmitReport report = new K6LoadEmitter(false, null).emit(model, dir);

        assertThat(report.skipped()).isEmpty();
        String script = Files.readString(dir.resolve("load.ts"));
        assertThat(script)
                .doesNotContain("\nreview(\"")
                .contains("[3, tasksLifecycle],")
                .contains("  const unique = exec.vu.idInTest")
                .contains("fill(\"{\\\"title\\\":\\\"title-${unique}\\\"}\", unique)")
                .contains("responseCallback: http.expectedStatuses(201),")
                .contains("expectStatus(createTaskResponse, \"POST /api/v1/tasks\", [201]);")
                .containsSubsequence("taskId = capture(createTaskResponse, \"/id\");",
                        "if (!check(taskId, { \"POST /api/v1/tasks returned /id\": ",
                        "url(\"/api/v1/tasks/{taskId}\", { \"taskId\": taskId })",
                        "check(getTaskResponse, { \"GET /api/v1/tasks/{taskId} /id equals taskId\": ",
                        "  } finally {",
                        "    if (taskId !== undefined) {",
                        "expectStatus(deleteTaskResponse, \"DELETE /api/v1/tasks/{taskId}\", [204]);");
    }

    @Test
    void aRoleTakesItsTokenFromTheEnvironmentAndSetupRequiresIt(@TempDir Path dir) throws Exception {
        TestModel model = OpenApiTestModelBuilderTest.model("lab-shop", "shop-owner");

        new K6LoadEmitter(false, null).emit(model, dir);

        assertThat(Files.readString(dir.resolve("load-settings.yml")))
                .contains("    environment:")
                .contains("      \"[TESTFORGE_ROLE_SHOP_OWNER_TOKEN]\": ${TESTFORGE_ROLE_SHOP_OWNER_TOKEN:}");
        assertThat(Files.readString(dir.resolve("load.ts")))
                .contains("const ROLES: string[] = [\"shop-owner\"];")
                .contains("headers: headers(\"shop-owner\"),");
    }

    @Test
    void aMixWithNothingToRunWritesNoScriptAndSaysSo(@TempDir Path dir) {
        EmitReport report = new K6LoadEmitter(true, null)
                .emit(OpenApiTestModelBuilderTest.model("write-chain-demo", null), dir);

        assertThat(report.written()).contains("load-settings.yml").doesNotContain("load.ts");
        assertThat(report.skipped()).containsExactly(
                "load: the mix has no chain to run; add chains to load.mix, writes on purpose");
        assertThat(report.compiled()).isNull();
        assertThat(report.checkSkipped()).isEqualTo("no script to check");
    }

    @Test
    void aModelWithoutALoadSectionHasNoLoadTarget(@TempDir Path dir) {
        TestModel model = withLoad(OpenApiTestModelBuilderTest.model("lab-shop", null), null);

        EmitReport report = new K6LoadEmitter(true, null).emit(model, dir);

        assertThat(report.written()).noneMatch(file -> file.startsWith("load"));
        assertThat(report.skipped()).singleElement().asString().startsWith("load: the model has no load section");
        assertThat(report.healthy()).isTrue();
    }

    @Test
    void mixEntriesThatAreNotRunnableAreSkippedWithTheirReason(@TempDir Path dir) {
        TestModel shop = OpenApiTestModelBuilderTest.model("lab-shop", null);
        TestModel model = withLoad(shop, new TestModel.Load(List.of(
                new TestModel.MixEntry("lab-shop.getProduct", 1),
                new TestModel.MixEntry("lab-shop.nothing", 1),
                new TestModel.MixEntry("lab-shop.orders-lifecycle", 0)), shop.load().plan(),
                shop.load().serviceLevel()));

        EmitReport report = new K6LoadEmitter(false, null).emit(model, dir);

        assertThat(report.skipped()).containsExactly(
                "lab-shop.nothing: in load.mix but not a chain of the model",
                "lab-shop.orders-lifecycle: load.mix weight 0 is below 1");
        assertThat(report.written()).contains("load.ts");
    }

    @Test
    void theCheckInspectsEveryVariantWithItsStaircase(@TempDir Path dir) throws Exception {
        assumeTrue(k6Available(), k6() + " is not available: set TESTFORGE_K6");
        for (var variant : Map.of(
                "draft", OpenApiTestModelBuilderTest.model("lab-shop", "owner"),
                "reviewed", reviewedWithWrites(),
                "demo", OpenApiTestModelBuilderTest.model("demo-api", null)).entrySet()) {
            Path project = dir.resolve(variant.getKey());

            EmitReport report = new K6LoadEmitter(true, k6()).emit(variant.getValue(), project);

            if (!report.written().contains("load.ts")) {
                assertThat(report.checkSkipped()).as(variant.getKey()).isEqualTo("no script to check");
                continue;
            }
            assertThat(report.compiled()).as(variant.getKey() + ": " + String.join("\n", report.errors())).isTrue();
            assertThat(report.checks()).singleElement().asString().matches("k6 \\d+\\.\\d+\\.\\d+ inspect");
            try (var files = Files.list(project)) {
                assertThat(files.map(path -> path.getFileName().toString()))
                        .containsExactlyInAnyOrder("load-settings.yml", "load.ts", "generated");
            }
        }
    }

    @Test
    void aKeptScriptThatNoLongerLoadsFailsTheGeneration(@TempDir Path dir) throws Exception {
        assumeTrue(k6Available(), k6() + " is not available: set TESTFORGE_K6");
        K6LoadEmitter emitter = new K6LoadEmitter(true, k6());
        TestModel model = OpenApiTestModelBuilderTest.model("lab-shop", null);
        emitter.emit(model, dir);
        Files.writeString(dir.resolve("load.ts"), "const broken: number = ;\n");

        EmitReport again = emitter.emit(model, dir);

        assertThat(again.kept()).contains("load.ts", "load-settings.yml");
        assertThat(again.compiled()).isFalse();
        assertThat(again.healthy()).isFalse();
        assertThat(again.errors()).singleElement().asString().startsWith("load.ts:1: ");
    }

    @Test
    void aK6ThatIsNotThereSkipsTheCheckAndSaysWhy(@TempDir Path dir) {
        EmitReport report = new K6LoadEmitter(true, dir.resolve("no-such-k6").toString())
                .emit(OpenApiTestModelBuilderTest.model("lab-shop", null), dir.resolve("out"));

        assertThat(report.compiled()).isNull();
        assertThat(report.checkSkipped()).startsWith("no k6 ");
        assertThat(report.checks()).isEmpty();
    }

    @Test
    void regenerationNeverOverwritesTheTeamsScriptButReplacesGenerated(@TempDir Path dir) throws Exception {
        K6LoadEmitter emitter = new K6LoadEmitter(false, null);
        TestModel model = OpenApiTestModelBuilderTest.model("lab-shop", null);
        emitter.emit(model, dir);
        Path script = dir.resolve("load.ts");
        Files.writeString(script, Files.readString(script) + "// reviewed by the team\n");
        Path stale = dir.resolve("generated/wiremock/mappings/stale.json");
        Files.writeString(stale, "{}");

        EmitReport again = emitter.emit(model, dir);

        assertThat(again.kept()).containsExactlyInAnyOrder("load-settings.yml", "load.ts");
        assertThat(Files.readString(script)).endsWith("// reviewed by the team\n");
        assertThat(stale).doesNotExist();
    }

    @Test
    void documentTextNeverBecomesCode(@TempDir Path dir) throws Exception {
        TestModel model = OpenApiTestModelBuilderTest.fromYaml(dir, "hostile", """
                openapi: 3.0.3
                info: {title: hostile, version: '1'}
                paths:
                  "/a\\"b/\\u2028/${x}/{id}":
                    get:
                      operationId: "x\\"); import('k6/x'); //"
                      parameters:
                        - {name: "id", in: path, required: true, schema: {type: string}}
                        - {name: "q\\"\\n}); throw 1 //\\\\", in: query, required: true, schema: {type: string}}
                      responses:
                        '200': {description: OK}
                """);
        boolean k6 = k6Available();

        EmitReport report = new K6LoadEmitter(k6, k6()).emit(model, dir.resolve("out"));

        assertThat(report.healthy()).as(String.join("\n", report.errors())).isTrue();
        String source = Files.readString(dir.resolve("out/load.ts"));
        // names arrive as escaped ASCII literals, never as statements
        assertThat(source).doesNotContain("x\"); import").doesNotContain("q\"\n").matches("\\p{ASCII}*");
        if (k6) {
            assertThat(report.compiled()).isTrue();
        }
    }

    @Test
    void aRoleThatCannotNameAnEnvironmentVariableIsRefused(@TempDir Path dir) {
        TestModel model = OpenApiTestModelBuilderTest.model("lab-shop", "owner role");

        assertThatThrownBy(() -> new K6LoadEmitter(false, null).emit(model, dir))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("environment variable");
    }

    @Test
    void checkOutputBecomesFileLineMessage(@TempDir Path dir) throws Exception {
        String root = dir.toRealPath().toString();
        assertThat(K6TargetCheck.errors("time=\"2026-12-17T10:44:51Z\" level=error msg=\"could not initialize"
                + " 'load.ts': could not load JS test 'file://" + root + "/load.ts': file://" + root + "/load.ts:"
                + " Line 1:18 Unexpected \\\";\\\"\"", dir)).containsExactly("load.ts:1: Unexpected \";\"");
        assertThat(K6TargetCheck.errors("time=\"x\" level=error msg=\"could not initialize 'load.ts': could not"
                + " load JS test 'file://" + root + "/load.ts': time: invalid duration \\\"NaNs\\\"\"", dir))
                .containsExactly("time: invalid duration \"NaNs\"");
        assertThat(K6TargetCheck.rate(5.0)).isEqualTo("5");
        assertThat(K6TargetCheck.rate(2.5)).isEqualTo("2.5");
    }
}
