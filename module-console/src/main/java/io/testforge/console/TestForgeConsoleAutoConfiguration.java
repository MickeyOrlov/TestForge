package io.testforge.console;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * The console, only where it is asked for ({@code forge.console.enabled}, set
 * by the {@code testforge-console} launcher) and only in a servlet web
 * application: a test context that happens to have this module stays as it was.
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(prefix = "forge.console", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(ConsoleProperties.class)
public class TestForgeConsoleAutoConfiguration {

    static final String UI = "classpath:/io/testforge/console/ui/";

    @Bean
    @ConditionalOnMissingBean
    public ConsoleFiles consoleFiles(ConsoleProperties properties, ObjectProvider<ObjectMapper> mapper) {
        return new ConsoleFiles(properties, mapper.getIfAvailable(ObjectMapper::new));
    }

    @Bean
    @ConditionalOnMissingBean
    public ConsoleModules consoleModules(ConsoleProperties properties, ObjectProvider<ObjectMapper> mapper) {
        return new ConsoleModules(properties, mapper.getIfAvailable(ObjectMapper::new));
    }

    @Bean
    public ConsoleController consoleController(ConsoleFiles files, ConsoleModules modules) {
        return new ConsoleController(files, modules);
    }

    /** Holds the session token a page reads from {@code /api/session}; new on every start. */
    public record ConsoleSession(String token) {
        static ConsoleSession create() {
            byte[] bytes = new byte[32];
            new java.security.SecureRandom().nextBytes(bytes);
            return new ConsoleSession(java.util.HexFormat.of().formatHex(bytes));
        }
    }

    @Bean
    public ConsoleSession consoleSession() {
        return ConsoleSession.create();
    }

    @Bean
    @ConditionalOnMissingBean
    public ConsoleAudit consoleAudit(ConsoleProperties properties, ObjectProvider<ObjectMapper> mapper) {
        return new ConsoleAudit(properties.resolve(properties.auditFile()), mapper.getIfAvailable(ObjectMapper::new),
                java.time.Clock.systemUTC());
    }

    @Bean
    public ConsoleBusy consoleBusy() {
        return new ConsoleBusy();
    }

    @Bean
    @ConditionalOnMissingBean
    public JobRunner jobRunner(ConsoleProperties properties, ConsoleFiles files, ConsoleAudit audit,
                               ConsoleBusy busy) {
        return new JobRunner(properties, () -> ConsoleJobs.read(properties), () -> {
            java.util.Set<String> dirs = new java.util.LinkedHashSet<>();
            files.runs().forEach(run -> dirs.add(run.path("dir").asText()));
            return dirs;
        }, audit, busy, java.time.Clock.systemUTC());
    }

    @Bean
    @ConditionalOnMissingBean
    public ConsoleDecisions consoleDecisions(ConsoleProperties properties, ConsoleFiles files, ConsoleAudit audit,
                                             ConsoleBusy busy) {
        return new ConsoleDecisions(properties, files, audit, busy, java.time.Clock.systemUTC());
    }

    @Bean
    public DecisionController decisionController(ConsoleDecisions decisions) {
        return new DecisionController(decisions);
    }

    @Bean
    @ConditionalOnMissingBean
    public ConsoleGenerate consoleGenerate(ConsoleProperties properties, ConsoleAudit audit, ConsoleBusy busy) {
        return new ConsoleGenerate(properties, audit, busy, java.time.Clock.systemUTC());
    }

    @Bean
    public GenerateController generateController(ConsoleGenerate generate) {
        return new GenerateController(generate);
    }

    @Bean
    public JobController jobController(ConsoleProperties properties, JobRunner runner, ConsoleSession session) {
        return new JobController(properties, runner, session.token());
    }

    @Bean
    public FilterRegistrationBean<ConsoleGuardFilter> consoleGuardFilter(ConsoleProperties properties,
                                                                          ConsoleSession session) {
        FilterRegistrationBean<ConsoleGuardFilter> registration =
                new FilterRegistrationBean<>(new ConsoleGuardFilter(properties.allowedHosts(), session.token()));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        registration.addUrlPatterns("/*");
        return registration;
    }

    @Bean
    public WebMvcConfigurer consoleUi() {
        return new WebMvcConfigurer() {
            @Override
            public void addResourceHandlers(ResourceHandlerRegistry registry) {
                registry.addResourceHandler("/ui/**").addResourceLocations(UI);
            }

            @Override
            public void addViewControllers(ViewControllerRegistry registry) {
                registry.addViewController("/").setViewName("forward:/ui/index.html");
            }
        };
    }
}
