package io.testforge.run;

import java.nio.file.Path;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/** Inert unless {@code forge.run.enabled=true}: starting a job is never a side effect of having the jar. */
@AutoConfiguration
@EnableConfigurationProperties(RunProperties.class)
@ConditionalOnProperty(prefix = "forge.run", name = "enabled", havingValue = "true")
public class TestForgeRunAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public TestforgeRun testforgeRun(RunProperties properties) {
        // library code writes no stream: the caller reads the Result; the command prints it
        return new TestforgeRun(Path.of(properties.project()), Path.of(properties.artifactsRoot()), null);
    }
}
