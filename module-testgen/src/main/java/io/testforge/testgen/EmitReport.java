package io.testforge.testgen;

import java.util.List;

/**
 * What one emitter run did.
 *
 * @param target the emitter, {@code java-junit} or {@code python-pytest}
 * @param outputDir where it wrote
 * @param written files written by this run, relative to {@code outputDir}: the scaffold and tests that did
 *        not exist yet, and everything under {@code generated/}
 * @param kept scaffold and test files that already existed and were left as the team has them
 * @param skipped chains not emitted, each with the reason (a {@code blocked} review item)
 * @param compiled whether the target's own check passed; {@code null} when it did not run
 * @param errors the check's errors, {@code file:line: message}
 * @param checkSkipped why the check, or a part of it, did not run; {@code null} when all of it ran
 * @param classesDir where the check put the compiled classes, or {@code null} for a target that compiles nothing
 * @param checks what the target's check ran, {@code javac} or {@code python syntax}, {@code pytest --collect-only},
 *        {@code ruff}; a part that could not run is named in {@code checkSkipped}
 */
public record EmitReport(
        String target,
        String outputDir,
        List<String> written,
        List<String> kept,
        List<String> skipped,
        Boolean compiled,
        List<String> errors,
        String checkSkipped,
        String classesDir,
        List<String> checks) {

    public EmitReport {
        checks = List.copyOf(checks);
        written = List.copyOf(written);
        kept = List.copyOf(kept);
        skipped = List.copyOf(skipped);
        errors = List.copyOf(errors);
    }

    /** Nothing the target's check refused. A check that did not run is not a failure; {@link #checkSkipped} says so. */
    public boolean healthy() {
        return !Boolean.FALSE.equals(compiled) && errors.isEmpty();
    }
}
