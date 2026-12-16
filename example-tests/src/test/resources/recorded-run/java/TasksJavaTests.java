package recorded;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.testforge.api.explorer.TestForgeContractGuardAutoConfiguration;
import io.testforge.core.TestForgeCoreAutoConfiguration;
import io.testforge.http.ApiClient;
import io.testforge.http.TestForgeHttpAutoConfiguration;
import io.testforge.reporting.TestForgeReportingAutoConfiguration;
import io.testforge.security.SecurityRunner;
import io.testforge.security.TestForgeSecurityAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;

/**
 * The same task API tests as foreign/TasksTests.java, as a Java suite on the modules writes them: ApiClient, the
 * contract guard and the passive security checks as REST Assured filters, the run index from module-reporting.
 * RecordedRunExampleTest compiles it and starts it in its own JVM.
 */
@SpringBootTest(classes = TasksJavaTests.Config.class, webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                // not the application.yml of the example suite on the same classpath
                "spring.config.name=recorded-run",
                "forge.http.base-url=${TESTFORGE_BASE_URL}",
                "forge.reporting.artifacts.enabled=true",
                "forge.reporting.artifacts.dir=${TESTFORGE_ARTIFACTS}",
                "forge.reporting.artifacts.run-id=${TESTFORGE_RUN_ID}",
                "forge.api-discovery.specs.tasks.location=${TESTFORGE_SPEC}",
                "forge.contract-guard.enabled=true",
                "forge.security.passive.enabled=true",
                "forge.security.output-dir=${TESTFORGE_ARTIFACTS}/${TESTFORGE_RUN_ID}/module-security"})
class TasksJavaTests {

    @SpringBootConfiguration
    @ImportAutoConfiguration({TestForgeCoreAutoConfiguration.class, TestForgeReportingAutoConfiguration.class,
            TestForgeHttpAutoConfiguration.class, TestForgeContractGuardAutoConfiguration.class,
            TestForgeSecurityAutoConfiguration.class})
    static class Config {

        /** The suite's security report when it ends, before the run index is written. */
        @Bean
        SmartLifecycle securityReport(SecurityRunner security) {
            return new SmartLifecycle() {
                private volatile boolean running;

                @Override
                public void start() {
                    running = true;
                }

                @Override
                public void stop() {
                    security.run();
                    running = false;
                }

                @Override
                public boolean isRunning() {
                    return running;
                }

                @Override
                public int getPhase() {
                    return 0;
                }
            };
        }
    }

    @Autowired
    ApiClient api;

    @Test
    void createsATask() {
        assertEquals(201, api.request().contentType("application/json").body("{\"title\":\"write\"}")
                .post("/api/v1/tasks").statusCode());
    }

    @Test
    void readsATask() {
        assertEquals(200, api.request().get("/api/v1/tasks/t-1").statusCode());
    }

    @Test
    void readsAMissingTask() {
        assertEquals(200, api.request().get("/api/v1/tasks/missing").statusCode());
    }

    @Test
    void survivesAServerError() {
        assertEquals(500, api.request().get("/api/v1/tasks/boom").statusCode());
    }
}
