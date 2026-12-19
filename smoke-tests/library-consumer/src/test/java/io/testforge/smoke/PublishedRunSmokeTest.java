package io.testforge.smoke;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * {@code testforge run} from the published module-run alone: the command starts in a JVM whose classpath is the
 * module and what its POM brings ({@code module-run.classpath}), and records one short job. The job is a Java file
 * started by this JVM's own {@code java}, so nothing has to be installed.
 */
class PublishedRunSmokeTest {

    private static final String CLASSPATH = System.getProperty("module-run.classpath");
    private static final String JAVA = Path.of(System.getProperty("java.home"), "bin", "java").toString();

    /** What the service returns and no file of the run may hold. */
    private static final String VALUE = "synthetic-value-0123456789abcdef";

    /** Any language would do: it reads one variable, calls the API and writes JUnit XML. */
    private static final String JOB = """
            import java.net.URI;
            import java.net.http.*;
            import java.nio.file.*;

            public class Job {
                public static void main(String[] args) throws Exception {
                    HttpResponse<String> tasks = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                            URI.create(System.getenv("TESTFORGE_BASE_URL") + "/api/v1/tasks")).build(),
                            HttpResponse.BodyHandlers.ofString());
                    Files.createDirectories(Path.of("reports"));
                    Files.writeString(Path.of("reports/TEST-job.xml"), "<testsuite name=\\"job\\" tests=\\"1\\">"
                            + "<testcase classname=\\"job\\" name=\\"lists_tasks\\" time=\\"0.1\\"/></testsuite>");
                    System.exit(tasks.statusCode() == 200 ? 0 : 1);
                }
            }
            """;

    @TempDir
    Path project;

    private final List<String> received = new CopyOnWriteArrayList<>();
    private HttpServer service;

    @BeforeEach
    void aServiceAndAJobForIt() throws Exception {
        service = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        service.createContext("/", exchange -> {
            received.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            byte[] body = ("{\"items\":[{\"id\":\"t-1\",\"title\":\"" + VALUE + "\"}]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        service.start();

        String upstream = "http://127.0.0.1:" + service.getAddress().getPort();
        Files.writeString(project.resolve("Job.java"), JOB);
        try (InputStream document = getClass().getResourceAsStream("/openapi/demo-api.yaml")) {
            Files.copy(document, project.resolve("tasks.yaml"));
        }
        Files.writeString(project.resolve("testforge-run.yml"), """
                forge:
                  api-discovery.specs.tasks.location: tasks.yaml
                  contract-guard: { enabled: true }
                  security.passive: { enabled: true }
                """);
        Files.writeString(project.resolve("testforge.yml"), """
                jobs:
                  api:
                    kind: command
                    traffic: active
                    targets: ["%s"]
                    command: ["%s", "Job.java"]
                    run:
                      upstream: %s
                      junit: [reports]
                      settings: testforge-run.yml
                """.formatted(upstream, JAVA, upstream));
    }

    @AfterEach
    void stopTheService() {
        service.stop(0);
    }

    @Test
    void thePublishedCommandRecordsADeclaredJobWithOnlyWhatItsPomBrings() throws Exception {
        Ran ran = testforge("run", "api", "--run-id", "smoke");

        assertThat(ran.exitCode()).as(ran.output()).isZero();
        assertThat(ran.output()).contains("measured: http-summary, contract-guard, api-coverage, security, junit")
                .doesNotContain("NOT MEASURED");
        assertThat(received).containsExactly("GET /api/v1/tasks");

        Path run = project.resolve("build/testforge-artifacts/smoke");
        JsonNode report = json(run.resolve("module-run/run.json"));
        assertThat(report.path("job").asText()).isEqualTo("api");
        assertThat(report.path("exchanges").asInt()).as("the request went through the proxy").isEqualTo(1);
        assertThat(report.path("notMeasured")).isEmpty();
        assertThat(json(run.resolve("module-http/http-summary.json")).path("operations")
                .findValuesAsText("operation")).containsExactly("GET /api/v1/tasks");
        assertThat(json(run.resolve("module-api-explorer/api-coverage.json")).path("uncalled").toString())
                .contains("tasks POST /api/v1/tasks").doesNotContain("tasks GET /api/v1/tasks\"");
        assertThat(run.resolve("module-api-explorer/contract-guard.json")).exists();
        assertThat(run.resolve("module-security/security-findings.json")).exists();
        assertThat(run.resolve("junit/1/TEST-job.xml")).exists();
        assertThat(json(run.resolve("manifest.json")).findValuesAsText("name")).contains("run.json",
                "http-summary.json", "contract-guard.json", "api-coverage.json", "security-findings.json");
        try (Stream<Path> files = Files.walk(run)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                assertThat(Files.readString(file, StandardCharsets.ISO_8859_1)).as(file.toString())
                        .doesNotContain(VALUE);
            }
        }
    }

    @Test
    void thePublishedCommandRefusesAJobNobodyDeclared() throws Exception {
        Ran ran = testforge("run", "other");

        assertThat(ran.exitCode()).as(ran.output()).isEqualTo(2);
        assertThat(ran.output()).contains("no job other in testforge.yml");
        assertThat(received).isEmpty();
        assertThat(project.resolve("build")).doesNotExist();
    }

    @Test
    void thePublishedAutoConfigurationIsOptIn() throws Exception {
        List<URL> jars = new ArrayList<>();
        for (String jar : CLASSPATH.split(File.pathSeparator)) {
            jars.add(Path.of(jar).toUri().toURL());
        }
        try (URLClassLoader published = new URLClassLoader(jars.toArray(URL[]::new), getClass().getClassLoader())) {
            StringBuilder listed = new StringBuilder();
            for (URL imports : Collections.list(published.findResources(
                    "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports"))) {
                try (InputStream in = imports.openStream()) {
                    listed.append(new String(in.readAllBytes(), StandardCharsets.UTF_8)).append('\n');
                }
            }
            String name = "io.testforge.run.TestForgeRunAutoConfiguration";
            assertThat(listed.toString().lines()).as("Spring Boot finds it by the list in the JAR").contains(name);
            ApplicationContextRunner context = new ApplicationContextRunner().withClassLoader(published)
                    .withUserConfiguration(published.loadClass(name));

            context.run(c -> assertThat(c).hasNotFailed().doesNotHaveBean("testforgeRun"));
            context.withPropertyValues("forge.run.enabled=true")
                    .run(c -> assertThat(c).hasNotFailed().hasBean("testforgeRun"));
        }
    }

    private record Ran(int exitCode, String output) {
    }

    /** The command as a person starts it in the project's directory, in a JVM of its own. */
    private Ran testforge(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of(JAVA, "-cp", CLASSPATH, "io.testforge.run.RunCli"));
        command.addAll(List.of(arguments));
        Path log = project.resolve("testforge.log");
        Process process = new ProcessBuilder(command).directory(project.toFile()).redirectErrorStream(true)
                .redirectOutput(log.toFile()).start();
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            throw new AssertionError("testforge did not finish: " + Files.readString(log));
        }
        return new Ran(process.exitValue(), Files.readString(log));
    }

    private static JsonNode json(Path file) throws Exception {
        return new ObjectMapper().readTree(file.toFile());
    }
}
