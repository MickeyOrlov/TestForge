package io.testforge.run;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Where a {@link TestforgeRun} bean finds the project and writes its runs — for a console or a build that starts
 * recorded jobs in-process rather than through the {@code testforge} command.
 *
 * <pre>
 * forge:
 *   run:
 *     enabled: true
 *     project: .                            # the directory holding testforge.yml
 *     artifacts-root: build/testforge-artifacts
 * </pre>
 */
@ConfigurationProperties(prefix = "forge.run")
public record RunProperties(boolean enabled, String project, String artifactsRoot) {

    public RunProperties {
        project = project == null || project.isBlank() ? "." : project;
        artifactsRoot = artifactsRoot == null || artifactsRoot.isBlank() ? "build/testforge-artifacts" : artifactsRoot;
    }
}
