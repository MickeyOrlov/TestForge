package io.testforge.example;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.testforge.api.discovery.ApiSpecSource;
import io.testforge.api.discovery.OpenApiSpecParser;
import io.testforge.auth.TestForgeAuthAutoConfiguration;
import io.testforge.console.ConsoleApplication;
import io.testforge.core.TestForgeCoreAutoConfiguration;
import io.testforge.http.TestForgeHttpAutoConfiguration;
import io.testforge.load.CapacityProperties;
import io.testforge.load.LoadPolicyProperties;
import io.testforge.load.LoadProcess;
import io.testforge.load.LoadProperties;
import io.testforge.load.LoadReport;
import io.testforge.load.LoadRunner;
import io.testforge.quality.QualityStatus;
import io.testforge.quality.ReleaseReport;
import io.testforge.security.BusinessScenarioGenerator;
import io.testforge.security.BusinessScenarioSeed;
import io.testforge.security.BusinessSecuritySuite;
import io.testforge.security.TestForgeSecurityAutoConfiguration;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * A project for the console to read, made of real reports: the e2e run and the quality history in
 * {@code console-project}, a capacity staircase read by the real {@link LoadRunner}, and the release verdict
 * written by module-quality's own record. Shared by {@link ConsoleBrowserIT} and {@link ConsoleContractTest}.
 */
final class ConsoleFixture {

    private ConsoleFixture() {
    }

    /** Lays the project out under {@code project}; {@code scratch} holds the load runner's own files. */
    static void project(Path project, Path scratch) throws Exception {
        copy(project);
        loadRun(project.resolve("reports/runs/load-1"), scratch);
        release(project.resolve("reports/quality/release.json"));
        testgen(project.resolve(TESTGEN));
    }

    /** The project's testforge-testgen, as {@code forge.console.testgen-command} names it. */
    static final String TESTGEN = "bin/testforge-testgen";

    /**
     * testforge-testgen of this build, as {@code :module-testgen:installDist} would install it: the same main class
     * on the classpath this suite runs with, started by the same Java.
     */
    private static void testgen(Path launcher) throws IOException {
        Files.createDirectories(launcher.getParent());
        String jvm = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Files.writeString(launcher, "#!/bin/sh\nexec '" + jvm + "' -cp '" + System.getProperty("java.class.path")
                + "' io.testforge.testgen.TestgenCli \"$@\"\n");
        Files.setPosixFilePermissions(launcher, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    /**
     * Two business scenario drafts for the project's document, written by module-security's generator and named in
     * its testgen.yml: {@code foreign-read} gives a test, {@code no-cleanup} is blocked.
     */
    static void scenarioDrafts(Path project) throws IOException {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TestForgeCoreAutoConfiguration.class,
                        TestForgeHttpAutoConfiguration.class, TestForgeAuthAutoConfiguration.class,
                        TestForgeSecurityAutoConfiguration.class))
                .withPropertyValues("forge.security.output-dir=" + project.resolve("reports/security"))
                .run(context -> context.getBean(BusinessScenarioGenerator.class).generate(
                        new OpenApiSpecParser().parse(new ApiSpecSource("tasks",
                                project.resolve("openapi/tasks.yaml").toUri().toString())),
                        List.of(foreignRead("foreign-read", "DELETE /api/v1/tasks/{taskId}"),
                                foreignRead("no-cleanup", null))));
        Path config = project.resolve("testgen.yml");
        Files.writeString(config, Files.readString(config).stripTrailing() + """

                    scenario-drafts:
                      tasks: reports/security/scenario-drafts/business-scenario-drafts.json
                """);
    }

    private static BusinessScenarioSeed foreignRead(String id, String cleanup) {
        return new BusinessScenarioSeed(id, "v1", BusinessSecuritySuite.Kind.OBJECT_ACCESS, "POST /api/v1/tasks",
                "GET /api/v1/tasks/{taskId}", "owner", "other", List.of(), cleanup);
    }

    /**
     * {@code count} more runs and as many history entries, each a copy of the e2e run's real manifest and of a
     * real history entry, one minute apart and newest last: the size the spec's "a list of 1000 runs" asks for.
     */
    static void scale(Path project, int count) throws IOException {
        Path runs = project.resolve("reports/runs");
        Path history = project.resolve("reports/quality/history");
        String manifest = Files.readString(runs.resolve("e2e/manifest.json"));
        Path sample;
        try (Stream<Path> entries = Files.list(history)) {
            sample = entries.filter(p -> p.getFileName().toString().startsWith("run-ci-")).sorted().findFirst()
                    .orElseThrow();
        }
        com.fasterxml.jackson.databind.node.ObjectNode entry =
                (com.fasterxml.jackson.databind.node.ObjectNode) new ObjectMapper().readTree(sample.toFile());
        java.time.Instant start = java.time.Instant.parse("2026-10-01T00:00:00Z");
        for (int i = 1; i <= count; i++) {
            String id = "%s-%04d".formatted("scale", i);
            Path dir = Files.createDirectories(runs.resolve(id));
            Files.writeString(dir.resolve("manifest.json"),
                    manifest.replaceFirst("\"runId\"\\s*:\\s*\"e2e\"", "\"runId\": \"" + id + "\""));
            entry.put("runId", id);
            entry.put("recordedAt", start.plusSeconds(60L * i).toString());
            entry.put("revision", Integer.toHexString(0x1000000 + i));
            Files.writeString(history.resolve("run-" + id + ".json"), entry.toString());
        }
    }

    /** The console over {@code project} on a free loopback port, with none of this suite's settings. */
    static ConfigurableApplicationContext start(Path project) {
        // the launcher's own settings, then this project and a free port
        Map<String, Object> settings = new java.util.HashMap<>(ConsoleApplication.DEFAULTS);
        settings.putAll(Map.of(
                "forge.console.root", project.toString(),
                "forge.console.quality-dir", "reports/quality",
                "forge.console.runs-dir", "reports/runs",
                "forge.console.history-dir", "reports/quality/history",
                "forge.console.testgen-command", TESTGEN,
                "server.port", "0",
                "spring.config.location", "optional:classpath:/console-none/"));
        return new SpringApplicationBuilder(ConsoleApplication.class).properties(settings).run();
    }

    static String base(ConfigurableApplicationContext console) {
        return "http://127.0.0.1:" + console.getEnvironment().getProperty("local.server.port");
    }

    private static void copy(Path to) throws IOException, URISyntaxException {
        Path from = Path.of(ConsoleFixture.class.getResource("/console-project").toURI());
        try (Stream<Path> files = Files.walk(from)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                Path target = to.resolve(from.relativize(file).toString());
                Files.createDirectories(target.getParent());
                Files.copy(file, target);
            }
        }
    }

    /** A staircase read by the real LoadRunner from a k6 summary: held at 10 and 20/s, broke at 40/s. */
    private static void loadRun(Path runDir, Path scratch) throws Exception {
        Path work = Files.createTempDirectory(scratch, "load");
        Path script = work.resolve("staircase.js");
        Files.writeString(script, "// native k6 staircase, see docs/examples/load-capacity.js");
        String summary = "{\"metrics\": {"
                + "\"iterations\": {\"type\": \"counter\", \"values\": {\"count\": 1300}},"
                + "\"http_reqs\": {\"type\": \"counter\", \"values\": {\"count\": 1300, \"rate\": 21}},"
                + "\"http_req_failed\": {\"type\": \"rate\", \"values\": {\"rate\": 0.05},"
                + " \"thresholds\": {\"rate<0.1\": {\"ok\": true}}},"
                + step("scenario:checkout,step:10", 200, 110, 130, 0) + ","
                + step("scenario:checkout,step:20", 399, 120, 180, 0.005) + ","
                + step("scenario:checkout,step:40", 600, 2400, 5100, 0.2) + "}}";
        LoadProcess k6 = (command, cwd, env, timeout) -> {
            if (command.contains("version")) {
                return new LoadProcess.Result(0, false, "k6 v2.3.0 (example)");
            }
            Files.writeString(Path.of(env.get("TESTFORGE_LOAD_SUMMARY")), summary);
            return new LoadProcess.Result(0, false, "");
        };
        LoadProperties properties = new LoadProperties(true, "k6", null, script.toString(), "http://127.0.0.1",
                work.resolve("runs").toString(), Duration.ofSeconds(3), Map.of(), false, null,
                new LoadPolicyProperties(true, true, false),
                new CapacityProperties(true, null, "checkout", List.of(10.0, 20.0, 40.0), Duration.ofSeconds(20),
                        500.0, 0.01, null, null));
        LoadReport report = new LoadRunner(properties, k6, null).run();
        Files.createDirectories(runDir);
        Files.copy(Path.of(report.directory()).resolve("report.json"), runDir.resolve("report.json"));
        Files.writeString(runDir.resolve("manifest.json"), """
                {"runId":"load-1","artifactCount":1,"reportingProblems":[],"artifacts":[
                 {"source":"module-load","category":"load","name":"report.json","path":"report.json",
                  "mediaType":"application/json"}]}""");
    }

    private static String step(String tags, long count, double p95, double p99, double errors) {
        return ("\"iterations{%1$s}\": {\"type\": \"counter\", \"values\": {\"count\": %2$d, \"rate\": 1},"
                + " \"thresholds\": {\"count>=0\": {\"ok\": true}}},"
                + "\"http_reqs{%1$s}\": {\"type\": \"counter\", \"values\": {\"count\": %2$d, \"rate\": 1},"
                + " \"thresholds\": {\"count>=0\": {\"ok\": true}}},"
                + "\"http_req_duration{%1$s}\": {\"type\": \"trend\", \"values\": {\"min\": 1, \"max\": %4$s,"
                + " \"avg\": 2, \"p(95)\": %3$s, \"p(99)\": %4$s}, \"thresholds\": {\"max>=0\": {\"ok\": true}}},"
                + "\"http_req_failed{%1$s}\": {\"type\": \"rate\", \"values\": {\"rate\": %5$s, \"passes\": 1,"
                + " \"fails\": 1}, \"thresholds\": {\"rate>=0\": {\"ok\": true}}}")
                .formatted(tags, count, p95, p99, errors);
    }

    /** The release verdict of the e2e run, as module-quality's record writes it. */
    private static void release(Path file) throws IOException {
        ReleaseReport report = new ReleaseReport("e2e", ReleaseReport.Verdict.NOT_READY,
                List.of("authorization: 1 open issue (GET /api/v1/admin/audit as member)"),
                List.of("functional", "load"),
                List.of(new ReleaseReport.Dimension("authorization", QualityStatus.FAIL, 80, "required", 1),
                        new ReleaseReport.Dimension("security", QualityStatus.WARN, 92, "blocking", 0),
                        new ReleaseReport.Dimension("functional", QualityStatus.NOT_MEASURED, null, "required", 0)),
                List.of(new ReleaseReport.Risk("security", "missing-hsts GET /api/v1/tasks", "team-platform",
                        "TLS ends at the gateway", "2099-01-01", false)),
                "release.md", "release.json");
        Files.createDirectories(file.getParent());
        new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(file.toFile(), report);
    }
}
