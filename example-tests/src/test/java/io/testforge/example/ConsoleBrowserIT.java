package io.testforge.example;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;
import io.testforge.a11y.A11y;
import io.testforge.a11y.A11yProperties;
import io.testforge.a11y.A11yResult;
import io.testforge.a11y.AxeEngine;
import io.testforge.console.ConsoleApplication;
import io.testforge.console.ConsoleExport;
import io.testforge.console.ConsoleProperties;
import io.testforge.load.CapacityProperties;
import io.testforge.load.LoadPolicyProperties;
import io.testforge.load.LoadProcess;
import io.testforge.load.LoadProperties;
import io.testforge.load.LoadReport;
import io.testforge.load.LoadRunner;
import io.testforge.quality.QualityStatus;
import io.testforge.quality.ReleaseReport;
import io.testforge.web.playwright.PlaywrightPageExtension;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The console judged by TestForge itself: every view drawn in a real browser over real reports, checked by axe
 * (module-a11y) at "serious" and above; a declared job started and a traffic job left unconfirmed from the page;
 * an acceptance previewed and written; the static export opened from disk. No request leaves the console.
 * Run with {@code ./gradlew :example-tests:consoleBrowserTest} after
 * {@code :module-web-playwright:playwrightInstall}.
 */
@Tag("browser")
@SpringBootTest(properties = {
    "forge.playwright.enabled=true", "forge.playwright.download-browsers=false",
    "forge.playwright.artifacts-on-failure=false" })
@ExtendWith(PlaywrightPageExtension.class)
class ConsoleBrowserIT {

    static final List<String> VIEWS = List.of("overview", "quality", "load", "security", "coverage", "release",
            "history", "compare", "runs", "modules", "jobs");

    @TempDir
    static Path project;
    @TempDir
    static Path evidence;

    static ConfigurableApplicationContext console;
    static String base;

    @BeforeAll
    static void startTheConsoleOverRealReports() throws Exception {
        copyFixture(project);
        loadRun(project.resolve("reports/runs/load-1"));
        release(project.resolve("reports/quality/release.json"));
        console = new SpringApplicationBuilder(ConsoleApplication.class).properties(Map.of(
                "forge.console.enabled", "true",
                "forge.console.root", project.toString(),
                "forge.console.quality-dir", "reports/quality",
                "forge.console.runs-dir", "reports/runs",
                "forge.console.history-dir", "reports/quality/history",
                "server.address", "127.0.0.1",
                "server.port", "0",
                // the console's own settings only, not this suite's application.yml
                "spring.config.location", "optional:classpath:/console-none/",
                "spring.main.banner-mode", "off")).run();
        base = "http://127.0.0.1:" + console.getEnvironment().getProperty("local.server.port");
    }

    @AfterAll
    static void stop() {
        if (console != null) {
            console.close();
        }
    }

    private A11y axe(String name) {
        return new A11y(new A11yProperties(true, null, null, "serious", null,
                evidence.resolve(name).toString(), null, null, null), new AxeEngine(), null);
    }

    private static void drawn(Page page) {
        page.waitForFunction("() => !document.getElementById('view').textContent.includes('Reading the reports')");
        assertThat(page.locator("#view").textContent()).doesNotContain("could not be drawn");
    }

    private static List<String> serious(A11yResult result, String view) {
        return result.violations().stream().map(f -> view + ": " + f.rule() + " " + f.impact() + " " + f.selector())
                .toList();
    }

    @Test
    void everyViewDrawsWithNoSeriousAccessibilityViolationAndNoRequestElsewhere(Page page) {
        List<String> requests = new CopyOnWriteArrayList<>();
        List<String> errors = new CopyOnWriteArrayList<>();
        page.onRequest(r -> requests.add(r.url()));
        page.onConsoleMessage(m -> {
            if ("error".equals(m.type())) {
                errors.add(m.text());
            }
        });
        page.onPageError(errors::add);
        A11y a11y = axe("views");
        List<String> violations = new ArrayList<>();

        for (String view : VIEWS) {
            page.navigate(base + "/#/" + view);
            drawn(page);
            violations.addAll(serious(a11y.check(page, "/console/" + view), view));
        }
        page.navigate(base + "/#/runs/e2e");
        drawn(page);
        page.getByRole(AriaRole.LINK, new Page.GetByRoleOptions().setName("access-matrix.json")).first().click();
        page.waitForFunction("() => document.getElementById('drawer-body').textContent.includes('VIOLATION')");
        violations.addAll(serious(a11y.check(page, "/console/drawer"), "drawer"));

        assertThat(violations).isEmpty();
        assertThat(errors).isEmpty();
        assertThat(requests).allMatch(url -> url.startsWith(base + "/"));
    }

    @Test
    void aDeclaredJobStartsFromThePageAndATrafficJobWaitsForConfirmation(Page page) throws IOException {
        page.navigate(base + "/#/jobs");
        drawn(page);

        page.getByRole(AriaRole.ROW).filter(new Locator.FilterOptions().setHasText("Shop load"))
                .getByRole(AriaRole.BUTTON).click();
        Locator dialog = page.getByRole(AriaRole.DIALOG);
        assertThat(dialog.textContent()).contains("http://127.0.0.1:9");
        assertThat(serious(axe("traffic-dialog").check(page, "/console/jobs/confirm"), "confirm")).isEmpty();
        dialog.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Cancel")).click();
        assertThat(page.getByRole(AriaRole.DIALOG).count()).isZero();
        assertThat(page.locator("#view").textContent()).doesNotContain("Recent runs of jobs");

        page.getByRole(AriaRole.ROW).filter(new Locator.FilterOptions().setHasText("Say hello"))
                .getByRole(AriaRole.BUTTON).click();
        page.waitForFunction("() => document.getElementById('view').textContent.includes('succeeded')");
        assertThat(page.locator("#view").textContent()).contains("hello from a declared job");

        String audit = Files.readString(project.resolve("build/testforge-console/audit.jsonl"));
        assertThat(audit).contains("\"hello\"").doesNotContain("shop-load");
    }

    @Test
    void anAcceptanceIsPreviewedAsADiffAndWrittenOnlyWhenConfirmed(Page page) throws IOException {
        String before = Files.readString(project.resolve("quality.yml"));
        page.navigate(base + "/#/quality/api-coverage");
        drawn(page);

        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Accept…")).first().click();
        page.locator("#d-reason").fill("TASK-1 created through the admin API");
        page.locator("#d-owner").fill("team-tasks");
        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Preview change")).click();
        Locator diff = page.getByLabel("Proposed change");
        diff.waitFor();
        assertThat(diff.textContent()).contains("api-coverage demo POST /api/v1/tasks", "owner team-tasks");
        assertThat(serious(axe("decision-dialog").check(page, "/console/quality/decision"), "decision")).isEmpty();
        assertThat(Files.readString(project.resolve("quality.yml"))).as("a preview writes nothing").isEqualTo(before);

        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Write to quality.yml")).click();
        page.getByRole(AriaRole.DIALOG).getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Done"))
                .waitFor();

        assertThat(Files.readString(project.resolve("quality.yml"))).contains(
                "api-coverage demo POST /api/v1/tasks  # TASK-1 created through the admin API; owner team-tasks, until ");
    }

    @Test
    void theStaticExportShowsTheViewsFromDiskAndAsksForNothing(Page page) throws IOException {
        Path file = evidence.resolve("console.html");
        new ConsoleExport(new ConsoleProperties(true, project.toString(), "reports/quality", "reports/runs",
                "reports/quality/history", null, null, null, null, null, null, null, null), new ObjectMapper(),
                Clock.systemUTC()).write(file, 5_000_000);
        List<String> requests = new CopyOnWriteArrayList<>();
        page.onRequest(r -> requests.add(r.url()));
        A11y a11y = axe("export");
        List<String> violations = new ArrayList<>();

        for (String view : List.of("coverage", "load", "quality", "modules", "jobs")) {
            page.navigate(file.toUri() + "#/" + view);
            drawn(page);
            violations.addAll(serious(a11y.check(page, "/export/" + view), view));
        }

        assertThat(page.locator("#project").textContent()).contains("Read-only export");
        assertThat(page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Start")).count()).isZero();
        assertThat(violations).isEmpty();
        assertThat(requests).allMatch(url -> url.startsWith("file:"));
    }

    // ---------- the project the console reads ----------

    private static void copyFixture(Path to) throws IOException, URISyntaxException {
        Path from = Path.of(ConsoleBrowserIT.class.getResource("/console-project").toURI());
        try (Stream<Path> files = Files.walk(from)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                Path target = to.resolve(from.relativize(file).toString());
                Files.createDirectories(target.getParent());
                Files.copy(file, target);
            }
        }
    }

    /** A staircase read by the real LoadRunner from a k6 summary: held at 10 and 20/s, broke at 40/s. */
    private static void loadRun(Path runDir) throws Exception {
        Path work = Files.createTempDirectory(evidence, "load");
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
