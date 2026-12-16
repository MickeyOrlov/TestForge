package io.testforge.run;

import io.testforge.api.discovery.ApiDiscoveryProperties;
import io.testforge.api.explorer.ContractGuardProperties;
import io.testforge.security.SecurityProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

/**
 * The {@code forge.*} settings a run's analysis reads — the same keys, with the same defaults, a Java suite's
 * {@code application.yml} holds, so a recorded run and a Java run configured alike are judged alike.
 *
 * <pre>
 * forge:
 *   api-discovery.specs.orders.location: openapi/orders.yaml   # relative to the directory testforge runs in
 *   contract-guard: { enabled: true, specs: [orders] }
 *   security.passive: { enabled: true, session-cookies: [SESSION] }
 * </pre>
 *
 * The security reports go to the run directory unless {@code forge.security.output-dir} says otherwise.
 */
record RunSettings(ApiDiscoveryProperties discovery, ContractGuardProperties guard, SecurityProperties security) {

    /** The guard reads documents only when it is on and at least one is registered, as in a Java run. */
    boolean guarded() {
        return guard.enabled() && !discovery.specs().isEmpty();
    }

    boolean passive() {
        return security.passive().enabled();
    }

    /**
     * @param file              the job's {@code run.settings}, or {@code null} for the defaults
     * @param securityOutputDir where the security reports go when the file does not say
     */
    static RunSettings load(Path file, Path securityOutputDir) {
        StandardEnvironment environment = new StandardEnvironment();
        // only the file and the run's own default: no system property or variable of the shell changes the verdict
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        if (file != null) {
            if (!Files.isRegularFile(file)) {
                throw new IllegalArgumentException("run.settings " + file + " is not a file");
            }
            try {
                for (PropertySource<?> source : new YamlPropertySourceLoader().load(file.toString(),
                        new FileSystemResource(file))) {
                    environment.getPropertySources().addLast(source);
                }
            } catch (IOException | RuntimeException e) {
                throw new IllegalArgumentException("run.settings " + file + " is not readable YAML: " + e.getMessage(),
                        e);
            }
        }
        environment.getPropertySources().addLast(new MapPropertySource("testforge run defaults",
                Map.of("forge.security.output-dir", securityOutputDir.toString())));
        Binder binder = Binder.get(environment);
        return new RunSettings(binder.bindOrCreate("forge.api-discovery", ApiDiscoveryProperties.class),
                binder.bindOrCreate("forge.contract-guard", ContractGuardProperties.class),
                binder.bindOrCreate("forge.security", SecurityProperties.class));
    }
}
