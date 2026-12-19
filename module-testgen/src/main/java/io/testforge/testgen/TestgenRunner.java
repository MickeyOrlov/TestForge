package io.testforge.testgen;

import io.testforge.api.discovery.ApiChange;
import io.testforge.api.discovery.ApiDiscoveryProperties;
import io.testforge.api.discovery.ApiSpecSource;
import io.testforge.api.discovery.OpenApiSpecParser;
import io.testforge.testgen.OpenApiTestModelBuilder.SpecDocument;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * For each spec of {@code forge.api-discovery.specs}: the test model, what
 * changed for tests since the baseline model, and the tests each target of
 * {@code forge.testgen.targets} emits from it — {@code <output-dir>/<spec>/test-model.json},
 * {@code <output-dir>/<spec>/java-junit/}, {@code <output-dir>/<spec>/python-pytest/} and
 * {@code <output-dir>/<spec>/typescript-playwright/}; the {@code k6-load} target writes a load script for
 * module-load to {@code <output-dir>/<spec>/k6-load/}.
 * Reads only the documents, and the scenario drafts {@code forge.testgen.scenario-drafts} names; sends no request
 * to any system.
 */
public class TestgenRunner {

    static final String MODEL_FILE = "test-model.json";

    private final OpenApiSpecParser parser;
    private final ApiDiscoveryProperties discovery;
    private final TestgenProperties properties;
    private final OpenApiTestModelBuilder builder = new OpenApiTestModelBuilder();

    public TestgenRunner(OpenApiSpecParser parser, ApiDiscoveryProperties discovery, TestgenProperties properties) {
        this.parser = parser;
        this.discovery = discovery;
        this.properties = properties;
    }

    public TestgenReport generate() {
        Path output = Path.of(properties.outputDir());
        for (String wanted : properties.specs()) {
            if (!discovery.specs().containsKey(wanted)) {
                throw new IllegalStateException("forge.testgen.specs names " + wanted
                        + ", which is not under forge.api-discovery.specs");
            }
        }
        for (String wanted : properties.scenarioDrafts().keySet()) {
            if (!discovery.specs().containsKey(wanted)) {
                throw new IllegalStateException("forge.testgen.scenario-drafts names " + wanted
                        + ", which is not under forge.api-discovery.specs");
            }
        }
        Map<String, ApiDiscoveryProperties.Spec> specs = new TreeMap<>(discovery.specs());
        if (!properties.specs().isEmpty()) {
            specs.keySet().retainAll(properties.specs());
        }
        List<TestgenReport.Spec> results = new ArrayList<>();
        for (Map.Entry<String, ApiDiscoveryProperties.Spec> spec : specs.entrySet()) {
            results.add(generate(spec.getKey(), spec.getValue().location(), output.resolve(spec.getKey())));
        }
        Path markdown = output.resolve("report.md");
        write(markdown, markdown(results));
        return new TestgenReport(results, markdown.toString());
    }

    /** {@link #generate()}, failing with every reason when a spec could not be generated or compiled. */
    public TestgenReport assertGenerated() {
        TestgenReport report = generate();
        if (report.specs().isEmpty()) {
            throw new AssertionError("forge.testgen has no spec to generate for: configure forge.api-discovery.specs");
        }
        if (!report.healthy()) {
            StringBuilder message = new StringBuilder("Test generation failed; see ").append(report.reportMarkdown());
            for (TestgenReport.Spec spec : report.specs()) {
                if (spec.failure() != null) {
                    message.append("\n- ").append(spec.spec()).append(": ").append(spec.failure());
                }
                for (EmitReport emit : spec.emits()) {
                    emit.errors().forEach(error -> message.append("\n- ").append(spec.spec()).append(" ")
                            .append(emit.target()).append(": ").append(error));
                }
            }
            throw new AssertionError(message.toString());
        }
        return report;
    }

    private TestgenReport.Spec generate(String id, String location, Path dir) {
        TestModel model;
        try {
            model = builder.build(new SpecDocument(id, location, parser.parse(new ApiSpecSource(id, location))),
                    properties.role());
        } catch (RuntimeException e) {
            return new TestgenReport.Spec(id, null, null, 0, null, List.of(), List.of(),
                    "the document could not be read: " + e.getMessage());
        }
        List<ScenarioDrafts.Outcome> scenarios = List.of();
        String drafts = properties.scenarioDrafts().get(id);
        if (drafts != null) {
            try {
                ScenarioDrafts.Merged merged = ScenarioDrafts.read(Path.of(drafts)).addTo(model, id);
                model = merged.model();
                scenarios = merged.outcomes();
            } catch (IllegalArgumentException e) {
                // nothing is written for the spec: half of a draft file would look like all of it
                return new TestgenReport.Spec(id, null, null, 0, null, List.of(), List.of(),
                        "the scenario drafts could not be used: " + e.getMessage());
            }
        }
        Path modelFile = dir.resolve(MODEL_FILE);
        Path baseline = properties.modelBaselineDir() == null ? modelFile
                : Path.of(properties.modelBaselineDir()).resolve(id).resolve(MODEL_FILE);
        List<ApiChange> changes = List.of();
        String comparedWith = null;
        if (Files.isRegularFile(baseline)) {
            try {
                changes = TestModelDiff.between(TestModelJson.read(baseline), model);
                comparedWith = baseline.toString();
            } catch (RuntimeException e) {
                return new TestgenReport.Spec(id, null, model.review().status(), needs(model), baseline.toString(),
                        List.of(), List.of(), "the baseline model could not be read: " + e.getMessage());
            }
        }
        TestModelJson.write(model, modelFile);
        List<EmitReport> emits = new ArrayList<>();
        for (String target : properties.targets()) {
            emits.add(switch (target) {
                case PythonPytestEmitter.TARGET -> new PythonPytestEmitter(properties.check(), properties.python())
                        .emit(model, dir.resolve(target));
                case TypeScriptPlaywrightEmitter.TARGET -> new TypeScriptPlaywrightEmitter(properties.check(),
                        properties.node()).emit(model, dir.resolve(target));
                case K6LoadEmitter.TARGET -> new K6LoadEmitter(properties.check(), properties.k6())
                        .emit(model, dir.resolve(target));
                default -> new JavaJunitEmitter(properties.basePackage(), properties.check())
                        .emit(model, dir.resolve(target));
            });
        }
        List<ApiChange> breaking = TestModelDiff.breaking(changes);
        String failure = properties.failOnBreakingChanges() && !breaking.isEmpty()
                ? breaking.size() + " change(s) break tests built on " + comparedWith : null;
        return new TestgenReport.Spec(id, modelFile.toString(), model.review().status(), needs(model), comparedWith,
                changes, emits, failure, scenarios);
    }

    private static int needs(TestModel model) {
        return model.review().items().stream().mapToInt(item -> item.needs().size()).sum();
    }

    private static String markdown(List<TestgenReport.Spec> specs) {
        StringBuilder out = new StringBuilder("# Test generation\n\n")
                .append("Generated is not verified: a test with a review marker fails until a person fills it in,")
                .append(" and generated tests never count as coverage.\n");
        for (TestgenReport.Spec spec : specs) {
            out.append("\n## ").append(spec.spec()).append("\n\n");
            if (spec.failure() != null) {
                out.append("- **failed**: ").append(spec.failure()).append('\n');
            }
            if (spec.review() != null) {
                out.append("- review: ").append(spec.review()).append(", ").append(spec.needs())
                        .append(" item(s) to fill in\n");
            }
            for (ScenarioDrafts.Outcome scenario : spec.scenarios()) {
                boolean blocked = scenario.chain() == null;
                out.append("- scenario draft ").append(scenario.id()).append(": ")
                        .append(blocked ? "**blocked**, no test" : scenario.status());
                if (!scenario.calls().isEmpty()) {
                    out.append(" — ").append(String.join(" → ", scenario.calls()));
                }
                out.append('\n');
                scenario.notes().forEach(note -> out.append("  - ").append(note).append('\n'));
            }
            for (EmitReport emit : spec.emits()) {
                out.append("- ").append(emit.target()).append(": ").append(emit.written().size()).append(" written, ")
                        .append(emit.kept().size()).append(" kept as the team has them, ")
                        .append(emit.skipped().size()).append(" chain(s) skipped\n");
                out.append("  - ").append(emit.target().equals(JavaJunitEmitter.TARGET) ? "compiled" : "checked")
                        .append(": ").append(emit.compiled() == null ? "not checked (" + emit.checkSkipped() + ")"
                        : emit.compiled() ? "yes" : "**no**");
                if (!emit.checks().isEmpty()) {
                    out.append(" — ").append(String.join(", ", emit.checks()));
                }
                if (emit.compiled() != null && emit.checkSkipped() != null) {
                    out.append("; not checked: ").append(emit.checkSkipped());
                }
                out.append('\n');
                emit.errors().forEach(error -> out.append("    - `").append(error.replace("`", "'")).append("`\n"));
                emit.skipped().forEach(chain -> out.append("  - skipped ").append(chain).append('\n'));
            }
            if (spec.comparedWith() != null) {
                out.append("\n### What changed for tests\n\n");
                if (spec.changes().isEmpty()) {
                    out.append("Nothing.\n");
                }
                spec.changes().forEach(change -> out.append("- ").append(change.impact()).append(" `")
                        .append(change.location().replace("`", "'")).append("`: ").append(change.detail())
                        .append('\n'));
            }
        }
        return out.toString();
    }

    private static void write(Path file, String content) {
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.writeString(file, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write " + file, e);
        }
    }
}
