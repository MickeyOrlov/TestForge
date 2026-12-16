package io.testforge.testgen;

import io.testforge.api.discovery.ApiDiscoveryProperties;
import io.testforge.api.discovery.OpenApiSpecParser;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

@AutoConfiguration(afterName = "io.testforge.api.discovery.TestForgeApiDiscoveryAutoConfiguration")
@EnableConfigurationProperties({TestgenProperties.class, ApiDiscoveryProperties.class})
@ConditionalOnProperty(prefix = "forge.testgen", name = "enabled", havingValue = "true")
public class TestForgeTestgenAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public TestgenRunner testgenRunner(
            OpenApiSpecParser parser, ApiDiscoveryProperties discoveryProperties, TestgenProperties properties) {
        return new TestgenRunner(parser, discoveryProperties, properties);
    }
}
