package io.testforge.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(classes = ConsoleApplication.class, properties = "forge.console.enabled=true")
@AutoConfigureMockMvc
class ConsoleApiTest {

    @TempDir
    static Path project;

    @Autowired
    MockMvc mvc;

    @DynamicPropertySource
    static void root(DynamicPropertyRegistry registry) throws IOException {
        Path quality = Files.createDirectories(project.resolve("build/quality"));
        Files.writeString(quality.resolve("quality.json"), "{\"runId\":\"r1\",\"overall\":\"WARN\",\"meanScore\":76}");
        Path run = Files.createDirectories(project.resolve("build/testforge-artifacts/r1"));
        Files.writeString(run.resolve("report.json"), "{\"outcome\":\"PASSED\"}");
        Files.writeString(run.resolve("k6-report.html"), "<html></html>");
        Files.writeString(run.resolve("manifest.json"), """
                {"runId":"r1","artifacts":[
                 {"source":"module-load","category":"load","name":"report.json","path":"report.json"},
                 {"source":"module-load","category":"load","name":"k6-report.html","path":"k6-report.html"}]}""");
        Files.writeString(project.resolve("testforge.yml"), """
                jobs:
                  hello:
                    kind: command
                    command: ["sh", "-c", "echo hello"]
                """);
        registry.add("forge.console.root", project::toString);
    }

    @Test
    void reportsAreServedAsTheModulesWroteThem() throws Exception {
        mvc.perform(get("/api/quality")).andExpect(status().isOk())
                .andExpect(jsonPath("$.overall").value("WARN"))
                .andExpect(jsonPath("$.meanScore").value(76));
        mvc.perform(get("/api/runs")).andExpect(jsonPath("$[0].dir").value("r1"));
        mvc.perform(get("/api/runs/r1")).andExpect(jsonPath("$.artifacts[1].served").value(false));
        mvc.perform(get("/api/runs/r1/artifacts/0")).andExpect(status().isOk())
                .andExpect(content().json("{\"outcome\":\"PASSED\"}"));
        mvc.perform(get("/api/summary")).andExpect(jsonPath("$.quality").value(true))
                .andExpect(jsonPath("$.release").value(false));
        mvc.perform(get("/api/modules")).andExpect(status().isOk())
                .andExpect(jsonPath("$.modules[0].id").value("core"))
                .andExpect(jsonPath("$.modules[0].used").value(false));
    }

    @Test
    void whatIsMissingIsSaidNotGuessed() throws Exception {
        mvc.perform(get("/api/release")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("no release.json: run testforge-quality release"));
        mvc.perform(get("/api/runs/r1/artifacts/1")).andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.error").exists());
        mvc.perform(get("/api/runs/nope")).andExpect(status().isNotFound());
    }

    @Test
    void thePageComesFromTheConsoleItselfUnderAStrictPolicy() throws Exception {
        mvc.perform(get("/")).andExpect(forwardedUrl("/ui/index.html"))
                .andExpect(header().string("Content-Security-Policy", ConsoleGuardFilter.CONTENT_SECURITY_POLICY))
                .andExpect(header().string("X-Frame-Options", "DENY"));
        mvc.perform(get("/ui/index.html")).andExpect(status().isOk());
        mvc.perform(get("/ui/app.js")).andExpect(status().isOk());
        mvc.perform(get("/ui/history.js")).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("export function compare")));
    }

    @Test
    void onlyReadsAndOnlyOnItsLoopbackName() throws Exception {
        mvc.perform(post("/api/quality")).andExpect(status().isMethodNotAllowed())
                .andExpect(header().string("Allow", "GET, HEAD"));
        mvc.perform(get("/api/quality").header("Host", "attacker.example:8787")).andExpect(status().isForbidden());
        mvc.perform(get("/api/quality").header("Host", "127.0.0.1:8787")).andExpect(status().isOk());
    }

    @Test
    void aJobStartsOnlyFromTheConsolesOwnPageWithItsToken() throws Exception {
        String token = com.jayway.jsonpath.JsonPath.read(mvc.perform(get("/api/session")).andReturn().getResponse()
                .getContentAsString(), "$.token");
        mvc.perform(get("/api/jobs")).andExpect(jsonPath("$.jobs[0].id").value("hello"))
                .andExpect(jsonPath("$.jobs[0].traffic").value("NONE"));

        mvc.perform(post("/api/jobs/hello/start")).andExpect(status().isForbidden());
        mvc.perform(post("/api/jobs/hello/start").header("X-Console-Token", "guess")).andExpect(status().isForbidden());
        mvc.perform(post("/api/jobs/hello/start").header("X-Console-Token", token)
                .header("Origin", "http://attacker.example")).andExpect(status().isForbidden());
        mvc.perform(post("/api/jobs/hello/start").header("X-Console-Token", token)
                .header("Sec-Fetch-Site", "cross-site")).andExpect(status().isForbidden());
        mvc.perform(post("/api/jobs/missing/start").header("X-Console-Token", token)).andExpect(status().isNotFound());

        String started = mvc.perform(post("/api/jobs/hello/start").header("X-Console-Token", token)
                        .header("Origin", "http://localhost").header("Sec-Fetch-Site", "same-origin"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.job").value("hello"))
                .andReturn().getResponse().getContentAsString();
        String id = com.jayway.jsonpath.JsonPath.read(started, "$.id");
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).until(() ->
                mvc.perform(get("/api/executions/" + id)).andReturn().getResponse().getContentAsString()
                        .contains("\"state\":\"SUCCEEDED\""));
        mvc.perform(get("/api/executions/" + id)).andExpect(jsonPath("$.lines[0].text").value("hello"));
        mvc.perform(post("/api/runs/r1/artifacts/0").header("X-Console-Token", token))
                .andExpect(status().isMethodNotAllowed());
        mvc.perform(post("/api/decisions/preview").contentType("application/json").content("{\"kind\":\"baseline\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/decisions/preview").header("X-Console-Token", token).contentType("application/json")
                .content("{\"kind\":\"accept\",\"dimension\":\"x\",\"issue\":\"y\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error").value(org.hamcrest.Matchers
                        .containsString("quality.yml")));
        mvc.perform(get("/api/decisions")).andExpect(jsonPath("$.present").value(false));
    }

    @Test
    void aGenerationIsPreviewedAndWrittenOnlyFromTheConsolesOwnPage() throws Exception {
        String token = com.jayway.jsonpath.JsonPath.read(mvc.perform(get("/api/session")).andReturn().getResponse()
                .getContentAsString(), "$.token");
        String request = "{\"spec\":\"tasks\",\"api\":\"python-pytest\"}";

        mvc.perform(post("/api/generate/preview").contentType("application/json").content(request))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/generate/preview").header("X-Console-Token", token).header("Origin",
                "http://attacker.example").contentType("application/json").content(request))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/generate/" + java.util.UUID.randomUUID() + "/apply").header("Sec-Fetch-Site",
                "cross-site").header("X-Console-Token", token)).andExpect(status().isForbidden());
        // only the two Generate actions pass the guard: anything else under /api/generate is not a POST route
        mvc.perform(post("/api/generate").header("X-Console-Token", token)).andExpect(status().isMethodNotAllowed());
        mvc.perform(post("/api/generate/run").header("X-Console-Token", token)).andExpect(status().isMethodNotAllowed());
        mvc.perform(post("/api/generate/not-a-uuid/apply").header("X-Console-Token", token))
                .andExpect(status().isMethodNotAllowed());

        mvc.perform(post("/api/generate/preview").header("X-Console-Token", token).contentType("application/json")
                .content(request)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("testgen.yml")));
        mvc.perform(post("/api/generate/" + java.util.UUID.randomUUID() + "/apply").header("X-Console-Token", token))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/generate")).andExpect(jsonPath("$.present").value(false))
                .andExpect(jsonPath("$.command").value(false))
                .andExpect(jsonPath("$.kinds.api[1]").value("python-pytest"));
    }

    @Test
    void anyOtherApplicationWithThisModuleIsLeftAlone() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TestForgeConsoleAutoConfiguration.class))
                .run(context -> assertThat(context).doesNotHaveBean(ConsoleController.class));
    }

    @Test
    void aBareFirstArgumentIsTheProjectDirectory() {
        assertThat(ConsoleApplication.arguments(new String[] {"../shop", "--server.port=9000"}))
                .containsExactly("--forge.console.root=../shop", "--server.port=9000");
        assertThat(ConsoleGuardFilter.hostName("[::1]:8787")).isEqualTo("[::1]");
        assertThat(ConsoleGuardFilter.hostName("LocalHost:1")).isEqualTo("localhost");
    }
}
