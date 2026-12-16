package io.testforge.testgen;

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
     * @param emit what the Java target wrote and whether it compiled
     * @param failure why the spec failed, or {@code null}
     */
    public record Spec(
            String spec,
            String model,
            String review,
            int needs,
            String comparedWith,
            List<ApiChange> changes,
            EmitReport emit,
            String failure) {

        public Spec {
            changes = List.copyOf(changes);
        }

        public boolean healthy() {
            return failure == null && emit != null && emit.healthy();
        }

        public List<ApiChange> breakingChanges() {
            return TestModelDiff.breaking(changes);
        }
    }
}
