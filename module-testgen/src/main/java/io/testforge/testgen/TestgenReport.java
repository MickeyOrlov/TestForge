package io.testforge.testgen;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.testforge.api.discovery.ApiChange;
import java.util.List;

/**
 * One generation over the configured specs.
 *
 * @param specs one entry per spec
 * @param reportMarkdown {@code <output-dir>/report.md}
 */
public record TestgenReport(List<Spec> specs, String reportMarkdown) {

    public TestgenReport {
        specs = List.copyOf(specs);
    }

    public boolean healthy() {
        return specs.stream().allMatch(Spec::healthy);
    }

    /**
     * @param spec the spec id
     * @param model {@code <output-dir>/<spec>/test-model.json}, or {@code null} when it could not be built
     * @param review the model's review status
     * @param needs how many things a person still has to fill in
     * @param comparedWith the baseline model, or {@code null} on a first generation
     * @param changes what changed for tests since the baseline, worst first
     * @param emits one report per target: what it wrote and whether its own check passed
     * @param failure why the spec failed, or {@code null}
     * @param scenarios what became of each draft of {@code forge.testgen.scenario-drafts}; absent without any
     */
    public record Spec(
            String spec,
            String model,
            String review,
            int needs,
            String comparedWith,
            List<ApiChange> changes,
            List<EmitReport> emits,
            String failure,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<ScenarioDrafts.Outcome> scenarios) {

        public Spec {
            changes = List.copyOf(changes);
            emits = emits == null ? List.of() : List.copyOf(emits);
            scenarios = scenarios == null ? List.of() : List.copyOf(scenarios);
        }

        /** A spec generated from its document alone. */
        public Spec(String spec, String model, String review, int needs, String comparedWith,
                List<ApiChange> changes, List<EmitReport> emits, String failure) {
            this(spec, model, review, needs, comparedWith, changes, emits, failure, null);
        }

        public boolean healthy() {
            return failure == null && !emits.isEmpty() && emits.stream().allMatch(EmitReport::healthy);
        }

        /** The first target's report (Java unless {@code forge.testgen.targets} says otherwise), or {@code null}. */
        public EmitReport emit() {
            return emits.isEmpty() ? null : emits.getFirst();
        }

        /** The report of one target, or {@code null} when it did not run. */
        public EmitReport emit(String target) {
            return emits.stream().filter(emit -> emit.target().equals(target)).findFirst().orElse(null);
        }

        public List<ApiChange> breakingChanges() {
            return TestModelDiff.breaking(changes);
        }
    }
}
