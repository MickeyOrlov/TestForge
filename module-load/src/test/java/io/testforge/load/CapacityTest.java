package io.testforge.load;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A staircase read from k6's per-step sub-metrics: the knee, the first failing step and why. */
class CapacityTest {
    @TempDir Path dir;

    /** One step's four sub-metrics, as k6 writes them when a no-op threshold names each of them. */
    private static String step(String tags, long iterations, long requests, double p95, double p99, double errors) {
        return """
                "iterations{%1$s}": {"type": "counter", "values": {"count": %2$d, "rate": 1},
                  "thresholds": {"count>=0": {"ok": true}}},
                "http_reqs{%1$s}": {"type": "counter", "values": {"count": %3$d, "rate": 1},
                  "thresholds": {"count>=0": {"ok": true}}},
                "http_req_duration{%1$s}": {"type": "trend", "values": {"min": 1, "max": %5$s, "avg": 2,
                  "p(95)": %4$s, "p(99)": %5$s}, "thresholds": {"max>=0": {"ok": true}}},
                "http_req_failed{%1$s}": {"type": "rate", "values": {"rate": %6$s, "passes": 1, "fails": 1},
                  "thresholds": {"rate>=0": {"ok": true}}}
                """.formatted(tags, iterations, requests, p95, p99, errors);
    }

    private static String summary(String... steps) {
        List<String> parts = new ArrayList<>(List.of("""
                "iterations": {"type": "counter", "values": {"count": 3000}},
                "http_reqs": {"type": "counter", "values": {"count": 3000, "rate": 30}},
                "dropped_iterations": {"type": "counter", "values": {"count": 120}}
                """));
        parts.addAll(List.of(steps));
        return "{\"metrics\": {" + String.join(",", parts) + "}}";
    }

    private LoadReport run(String summary, CapacityProperties capacity) throws Exception {
        Path script = dir.resolve("staircase.js");
        Files.writeString(script, "// native fixture");
        LoadProcess process = (command, cwd, env, timeout) -> {
            if (command.contains("version")) return new LoadProcess.Result(0, false, "k6 v2.3.0 (fixture)");
            Files.writeString(Path.of(env.get("TESTFORGE_LOAD_SUMMARY")), summary);
            return new LoadProcess.Result(0, false, "");
        };
        LoadProperties properties = new LoadProperties(true, "k6", null, script.toString(), "http://127.0.0.1",
                dir.resolve("runs").toString(), Duration.ofSeconds(3), Map.of(), false, null,
                new LoadPolicyProperties(true, true, false), capacity);
        return new LoadRunner(properties, process, null).run();
    }

    private static CapacityProperties steps(String scenario) {
        return new CapacityProperties(true, null, scenario, Duration.ofSeconds(20), 500.0, 0.01, null);
    }

    @Test void namesTheLastStepThatHeldTheServiceLevelAndWhyTheNextOneDidNot() throws Exception {
        String json = summary(
                step("scenario:checkout,step:10", 200, 200, 110, 130, 0),
                step("scenario:checkout,step:20", 399, 399, 120, 180, 0.005),
                // the system bends: 30 of 40 offered/s completed, latency and errors went past the limits
                step("scenario:checkout,step:40", 600, 600, 2400, 5100, 0.2),
                // samples between steps and other scenarios are not checkout steps
                step("scenario:checkout,step:ramp", 50, 50, 900, 900, 0),
                step("scenario:browse,step:20", 400, 400, 3, 4, 0));
        LoadReport report = run(json, steps("checkout"));

        assertThat(report.outcome()).isEqualTo(LoadReport.Outcome.PASSED);
        LoadReport.Capacity capacity = report.capacity();
        assertThat(capacity.steps()).extracting(LoadReport.Step::offeredRate).containsExactly(10.0, 20.0, 40.0);
        assertThat(capacity.kneeRate()).isEqualTo(20.0);
        assertThat(capacity.breakingRate()).isEqualTo(40.0);
        LoadReport.Step broken = capacity.steps().get(2);
        assertThat(broken.deliveredRate()).isEqualTo(30.0);
        assertThat(broken.deliveredShare()).isEqualTo(0.75);
        assertThat(broken.okRequestsPerSecond()).isEqualTo(24.0);
        assertThat(broken.reasons()).containsExactly("under-delivered", "p95 above limit", "errors above limit");
        assertThat(capacity.steps().get(1).held()).as("399 of 400 is within the 95% delivered").isTrue();

        String markdown = Files.readString(Path.of(report.directory()).resolve("report.md"));
        assertThat(markdown).contains("## Capacity — scenario checkout", "up to **20/s**",
                "| 40 | 30 | 75.0% | 24 | 2400 | 5100 | 20.0% | no: under-delivered, p95 above limit, errors above limit |",
                "k6 dropped 120 iterations");
        assertThat(Files.readString(Path.of(report.directory()).resolve("report.json")))
                .contains("\"kneeRate\" : 20.0", "\"breakingRate\" : 40.0");
    }

    @Test void aStaircaseThatRanOutBeforeTheSystemDidSaysSo() throws Exception {
        LoadReport report = run(summary(
                step("step:5", 100, 100, 50, 60, 0),
                step("step:10", 200, 200, 52, 64, 0)), steps(null));
        assertThat(report.capacity().kneeRate()).isEqualTo(10.0);
        assertThat(report.capacity().breakingRate()).isNull();
        assertThat(Files.readString(Path.of(report.directory()).resolve("report.md")))
                .contains("the staircase ran out before the system did");
    }

    @Test void aLaterStepThatHoldsAgainDoesNotMoveTheKnee() throws Exception {
        LoadReport report = run(summary(
                step("step:10", 200, 200, 50, 60, 0),
                step("step:20", 400, 400, 900, 950, 0),
                step("step:30", 600, 600, 60, 70, 0)), steps(null));
        assertThat(report.capacity().kneeRate()).isEqualTo(10.0);
        assertThat(report.capacity().breakingRate()).isEqualTo(20.0);
        assertThat(report.capacity().steps().get(2).held()).isTrue();
    }

    @Test void aFirstStepThatAlreadyFailsLeavesNoKnee() throws Exception {
        LoadReport report = run(summary(step("step:10", 200, 200, 900, 950, 0)), steps(null));
        assertThat(report.capacity().kneeRate()).isNull();
        assertThat(report.capacity().breakingRate()).isEqualTo(10.0);
        assertThat(Files.readString(Path.of(report.directory()).resolve("report.md")))
                .contains("No step held the service level");
    }

    @Test void anEnabledReadingWithoutStepsIsAnInvalidResultNotAPass() throws Exception {
        LoadReport report = run(summary(step("scenario:browse,step:20", 400, 400, 3, 4, 0)), steps("checkout"));
        assertThat(report.outcome()).isEqualTo(LoadReport.Outcome.INVALID_RESULT);
        assertThat(report.detail()).contains("No staircase step", "step:<rate>");
        assertThat(report.capacity()).isNull();
    }

    @Test void aStepWithoutItsIterationsCannotSayWhatWasDelivered() throws Exception {
        String json = summary(step("step:10", 200, 200, 50, 60, 0)).replace("iterations{step:10}", "vus{step:10}");
        LoadReport report = run(json, steps(null));
        assertThat(report.outcome()).isEqualTo(LoadReport.Outcome.INVALID_RESULT);
        assertThat(report.detail()).contains("no iterations sub-metric");
    }

    @Test void theReadingIsOffByDefaultAndNeedsItsLimitsWhenOn() throws Exception {
        assertThat(run(summary(step("step:10", 200, 200, 50, 60, 0)), null).capacity()).isNull();
        assertThatThrownBy(() -> new CapacityProperties(true, null, null, null, 500.0, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("step-hold");
        assertThatThrownBy(() -> new CapacityProperties(true, null, null, Duration.ofSeconds(20), null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("max-p95-millis");
        assertThatThrownBy(() -> new CapacityProperties(false, null, null, null, null, null, 1.5))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CapacityProperties(false, "step}", null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
