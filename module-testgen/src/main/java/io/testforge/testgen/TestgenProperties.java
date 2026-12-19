package io.testforge.testgen;

import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * @param enabled create {@link TestgenRunner} (default {@code false})
 * @param outputDir where each spec's model and generated tests go, {@code <output-dir>/<spec>/}
 * @param basePackage the package of the generated Java tests
 * @param role the role every chain acts as ({@code forge.auth.roles.<role>}); unset, the default role
 * @param specs which of {@code forge.api-discovery.specs} to generate for; empty means all
 * @param check compile the generated Java right after writing it (default {@code true})
 * @param modelBaselineDir a directory holding {@code <spec>/test-model.json} from the last accepted
 *        generation; unset, the previous run's own model is the baseline
 * @param failOnBreakingChanges fail a spec whose model breaks tests built on the baseline (default {@code false})
 * @param targets the emitters to run, {@code java-junit} (default), {@code python-pytest},
 *        {@code typescript-playwright} and {@code k6-load}; each writes {@code <output-dir>/<spec>/<target>/}
 * @param python the interpreter of the Python target's check, a name on the PATH or a path (default {@code python3})
 * @param node the Node.js of the TypeScript target's check, a name on the PATH or a path (default {@code node})
 * @param k6 the k6 of the load target's check, a name on the PATH or a path (default {@code k6})
 * @param scenarioDrafts by spec id, the {@code business-scenario-drafts.json} module-security wrote from that
 *        document, whose drafts become tests too ({@link ScenarioDrafts}); none by default
 */
@ConfigurationProperties(prefix = "forge.testgen")
public record TestgenProperties(
        Boolean enabled,
        String outputDir,
        String basePackage,
        String role,
        List<String> specs,
        Boolean check,
        String modelBaselineDir,
        Boolean failOnBreakingChanges,
        List<String> targets,
        String python,
        String node,
        String k6,
        Map<String, String> scenarioDrafts) {

    /** The emitters this version has. */
    public static final List<String> TARGETS = List.of(JavaJunitEmitter.TARGET, PythonPytestEmitter.TARGET,
            TypeScriptPlaywrightEmitter.TARGET, K6LoadEmitter.TARGET);

    @ConstructorBinding
    public TestgenProperties {
        if (enabled == null) {
            enabled = false;
        }
        if (outputDir == null || outputDir.isBlank()) {
            outputDir = "build/testgen";
        }
        if (basePackage == null || basePackage.isBlank()) {
            basePackage = "io.testforge.generated.tests";
        }
        if (!JavaText.validPackage(basePackage)) {
            throw new IllegalArgumentException("forge.testgen.base-package is not a valid Java package: "
                    + basePackage);
        }
        if (role != null && role.isBlank()) {
            role = null;
        }
        specs = specs == null ? List.of() : List.copyOf(specs);
        if (check == null) {
            check = true;
        }
        if (modelBaselineDir != null && modelBaselineDir.isBlank()) {
            modelBaselineDir = null;
        }
        if (failOnBreakingChanges == null) {
            failOnBreakingChanges = false;
        }
        targets = targets == null || targets.isEmpty() ? List.of(JavaJunitEmitter.TARGET)
                : List.copyOf(new java.util.LinkedHashSet<>(targets));
        for (String target : targets) {
            if (!TARGETS.contains(target)) {
                throw new IllegalArgumentException("forge.testgen.targets names " + target + "; the targets are "
                        + String.join(", ", TARGETS));
            }
        }
        if (python == null || python.isBlank()) {
            python = PythonPytestEmitter.DEFAULT_PYTHON;
        }
        if (node == null || node.isBlank()) {
            node = TypeScriptPlaywrightEmitter.DEFAULT_NODE;
        }
        if (k6 == null || k6.isBlank()) {
            k6 = K6LoadEmitter.DEFAULT_K6;
        }
        scenarioDrafts = scenarioDrafts == null ? Map.of() : Map.copyOf(scenarioDrafts);
    }

    public TestgenProperties(Boolean enabled, String outputDir, String basePackage) {
        this(enabled, outputDir, basePackage, null, null, null, null, null, null, null, null, null, null);
    }
}
