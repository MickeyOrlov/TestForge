package io.testforge.testgen;

import java.util.List;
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
        Boolean failOnBreakingChanges) {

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
    }

    public TestgenProperties(Boolean enabled, String outputDir, String basePackage) {
        this(enabled, outputDir, basePackage, null, null, null, null, null);
    }
}
