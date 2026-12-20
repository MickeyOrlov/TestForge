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
import io.testforge.console.ConsoleExport;
import io.testforge.console.ConsoleProperties;
import io.testforge.web.playwright.PlaywrightPageExtension;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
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
            "history", "compare", "runs", "modules", "jobs", "generate");

    @TempDir
    static Path project;
    @TempDir
    static Path evidence;

    static ConfigurableApplicationContext console;
    static String base;

    @BeforeAll
    static void startTheConsoleOverRealReports() throws Exception {
        ConsoleFixture.project(project, evidence);
        ConsoleFixture.scenarioDrafts(project);
        console = ConsoleFixture.start(project);
        base = ConsoleFixture.base(console);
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
    void aGenerationIsPreviewedFileByFileAndWrittenOnlyWhenConfirmed(Page page) {
        Path written = project.resolve("generated-tests/tasks/python-pytest/tests/test_tasks_lifecycle.py");
        page.navigate(base + "/#/generate");
        drawn(page);

        page.locator("#g-api").selectOption("python-pytest");
        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Preview")).click();
        page.waitForFunction("() => document.getElementById('view').textContent.includes('What would be written')");
        assertThat(page.locator("#view").textContent()).contains("python-pytest/tests/test_tasks_lifecycle.py",
                "Each target's own check", "1 of 2 drafts became a test", "foreign-read", "no-cleanup",
                "generated write chain requires explicit cleanup operation");
        assertThat(page.getByLabel("Proposed change").textContent()).contains("+++ b/generated-tests/tasks/");
        assertThat(serious(axe("generate-preview").check(page, "/console/generate/preview"), "generate")).isEmpty();
        assertThat(page.locator("#project").textContent()).contains("history entries").doesNotContain("null");
        assertThat(written).as("a preview writes nothing").doesNotExist();

        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Write to generated-tests/tasks")).click();
        page.waitForFunction("() => document.getElementById('view').textContent.includes('Nothing is committed')");

        assertThat(written).exists();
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
        // an export writes nothing: Generate is neither a link nor a view in it
        assertThat(page.locator("nav a[data-view=generate]").count()).isZero();
        page.navigate(file.toUri() + "#/generate");
        drawn(page);
        assertThat(page.locator("#crumbs").textContent()).contains("Overview");
        assertThat(page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Start")).count()).isZero();
        assertThat(violations).isEmpty();
        assertThat(requests).allMatch(url -> url.startsWith("file:"));
    }
}
