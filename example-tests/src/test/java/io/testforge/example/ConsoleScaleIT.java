package io.testforge.example;

import static org.assertj.core.api.Assertions.assertThat;

import com.microsoft.playwright.Page;
import io.testforge.web.playwright.PlaywrightPageExtension;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The console at the size the spec names: 1000 runs, each with the e2e run's real manifest, and 1000 history
 * entries. The list of runs and a run's page must each be drawn within a second, from navigation to the drawn
 * view, and no view may ask the console once per run. Timings are logged for the record.
 */
@Tag("browser")
@SpringBootTest(properties = {
    "forge.playwright.enabled=true", "forge.playwright.download-browsers=false",
    "forge.playwright.artifacts-on-failure=false" })
@ExtendWith(PlaywrightPageExtension.class)
class ConsoleScaleIT {

    static final Logger LOG = LoggerFactory.getLogger(ConsoleScaleIT.class);
    static final int RUNS = 1000;
    static final long SECOND = 1000;

    @TempDir
    static Path project;
    @TempDir
    static Path scratch;

    static ConfigurableApplicationContext console;
    static String base;

    @BeforeAll
    static void startTheConsoleOverAThousandRuns() throws Exception {
        ConsoleFixture.project(project, scratch);
        ConsoleFixture.scale(project, RUNS);
        console = ConsoleFixture.start(project);
        base = ConsoleFixture.base(console);
    }

    @AfterAll
    static void stop() {
        if (console != null) {
            console.close();
        }
    }

    /** The median of five answers after one to warm up, in milliseconds. */
    private static long answer(String path) throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        List<Long> times = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            long start = System.nanoTime();
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(base + path)).build(),
                    HttpResponse.BodyHandlers.ofString());
            long ms = (System.nanoTime() - start) / 1_000_000;
            assertThat(response.statusCode()).as(path).isEqualTo(200);
            if (i > 0) {
                times.add(ms);
            }
        }
        times.sort(null);
        return times.get(times.size() / 2);
    }

    @Test
    void theApiAnswersWithinASecondAtAThousandRuns() throws Exception {
        Map<String, Long> times = new LinkedHashMap<>();
        for (String path : List.of("/api/runs", "/api/history", "/api/runs/scale-0500", "/api/summary")) {
            times.put(path, answer(path));
        }
        LOG.info("API at {} runs, median ms: {}", RUNS, times);
        assertThat(times).allSatisfy((path, ms) -> assertThat(ms).as(path).isLessThan(SECOND));
    }

    @Test
    void theListOfRunsAndARunPageAreDrawnWithinASecondAndNoViewAsksOncePerRun(Page page) {
        AtomicInteger requests = new AtomicInteger();
        page.onRequest(r -> requests.incrementAndGet());
        page.navigate(base + "/#/overview");
        drawn(page);

        Map<String, Long> drawnIn = new LinkedHashMap<>();
        Map<String, Integer> asked = new LinkedHashMap<>();
        for (String view : List.of("runs", "runs/scale-0500", "history", "compare", "overview", "load", "quality",
                "coverage", "security", "modules", "generate")) {
            page.navigate(base + "/#/" + view);
            requests.set(0);
            long start = System.nanoTime();
            page.reload();
            drawn(page);
            drawnIn.put(view, (System.nanoTime() - start) / 1_000_000);
            asked.put(view, requests.get());
        }
        LOG.info("Views at {} runs, ms from reload to drawn: {}; requests: {}", RUNS, drawnIn, asked);

        assertThat(drawnIn.get("runs")).as("the list of runs").isLessThan(SECOND);
        assertThat(drawnIn.get("runs/scale-0500")).as("a run's page").isLessThan(SECOND);
        assertThat(asked).allSatisfy((view, count) -> assertThat(count).as(view + " requests").isLessThan(50));
    }

    private static void drawn(Page page) {
        page.waitForFunction("() => { const v = document.getElementById('view');"
                + " return v && v.textContent && !v.textContent.includes('Reading the reports'); }");
        assertThat(page.locator("#view").textContent()).doesNotContain("could not be drawn");
    }
}
