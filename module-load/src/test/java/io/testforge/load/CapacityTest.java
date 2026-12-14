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

/** A staircase read from k6's per-step sub-metrics: the sustained rate, the first failing step and why. */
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

    private final Map<String, String> seen = new java.util.HashMap<>();

    private LoadReport run(String summary, CapacityProperties capacity) throws Exception {
        Path script = dir.resolve("staircase.js");
        Files.writeString(script, "// native fixture");
        LoadProcess process = (command, cwd, env, timeout) -> {
            if (command.contains("version")) return new LoadProcess.Result(0, false, "k6 v2.3.0 (fixture)");
            seen.putAll(env);
            Files.writeString(Path.of(env.get("TESTFORGE_LOAD_SUMMARY")), summary);
            return new LoadProcess.Result(0, false, "");
        };
        LoadProperties properties = new LoadProperties(true, "k6", null, script.toString(), "http://127.0.0.1",
                dir.resolve("runs").toString(), Duration.ofSeconds(3), Map.of(), false, null,
                new LoadPolicyProperties(true, true, false), capacity);
        return new LoadRunner(properties, process, null).run();
    }

    private static CapacityProperties steps(String scenario, Double... rates) {
        return required(scenario, null, rates);
    }

    private static CapacityProperties required(String scenario, Double requiredRate, Double... rates) {
        return new CapacityProperties(true, null, scenario, List.of(rates), Duration.ofSeconds(20), 500.0, 0.01, null,
                requiredRate);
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
        LoadReport report = run(json, steps("checkout", 10.0, 20.0, 40.0));

        assertThat(report.outcome()).isEqualTo(LoadReport.Outcome.PASSED);
        LoadReport.Capacity capacity = report.capacity();
        assertThat(capacity.steps()).extracting(LoadReport.Step::offeredRate).containsExactly(10.0, 20.0, 40.0);
        assertThat(capacity.sustainedRate()).isEqualTo(20.0);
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
        assertThat(capacity.deliveredFrom()).isEqualTo("iterations");
        assertThat(capacity.peakOkRequestsPerSecond()).isEqualTo(24.0);
        assertThat(capacity.peakRate()).isEqualTo(40.0);
        assertThat(Files.readString(Path.of(report.directory()).resolve("report.json")))
                .contains("\"sustainedRate\" : 20.0", "\"breakingRate\" : 40.0", "\"peakOkRequestsPerSecond\" : 24.0");
    }

    @Test void aStaircaseThatRanOutBeforeTheSystemDidSaysSo() throws Exception {
        LoadReport report = run(summary(
                step("step:5", 100, 100, 50, 60, 0),
                step("step:10", 200, 200, 52, 64, 0)), steps(null, 5.0, 10.0));
        assertThat(report.capacity().sustainedRate()).isEqualTo(10.0);
        assertThat(report.capacity().breakingRate()).isNull();
        assertThat(Files.readString(Path.of(report.directory()).resolve("report.md")))
                .contains("the staircase ran out before the system did");
    }

    @Test void aLaterStepThatHoldsAgainDoesNotMoveTheSustainedRate() throws Exception {
        LoadReport report = run(summary(
                step("step:10", 200, 200, 50, 60, 0),
                step("step:20", 400, 400, 900, 950, 0),
                step("step:30", 600, 600, 60, 70, 0)), steps(null, 10.0, 20.0, 30.0));
        assertThat(report.capacity().sustainedRate()).isEqualTo(10.0);
        assertThat(report.capacity().breakingRate()).isEqualTo(20.0);
        assertThat(report.capacity().steps().get(2).held()).isTrue();
    }

    @Test void aFirstStepThatAlreadyFailsLeavesNoSustainedRate() throws Exception {
        LoadReport report = run(summary(step("step:10", 200, 200, 900, 950, 0)), steps(null, 10.0));
        assertThat(report.capacity().sustainedRate()).isNull();
        assertThat(report.capacity().breakingRate()).isEqualTo(10.0);
        assertThat(Files.readString(Path.of(report.directory()).resolve("report.md")))
                .contains("No step held the service level");
    }

    @Test void anEnabledReadingWithoutStepsIsAnInvalidResultNotAPass() throws Exception {
        LoadReport report = run(summary(step("scenario:browse,step:20", 400, 400, 3, 4, 0)), steps("checkout", 20.0));
        assertThat(report.outcome()).isEqualTo(LoadReport.Outcome.INVALID_RESULT);
        assertThat(report.detail()).contains("No staircase step", "step:<rate>");
        assertThat(report.capacity()).isNull();
    }

    @Test void withoutPerStepIterationsDeliveryIsCountedFromRequestsAndSaysSo() throws Exception {
        String json = summary(step("step:10", 200, 200, 50, 60, 0), step("step:20", 300, 300, 900, 950, 0))
                .replace("iterations{step:", "vus{step:");
        LoadReport report = run(json, steps(null, 10.0, 20.0));
        assertThat(report.outcome()).isEqualTo(LoadReport.Outcome.PASSED);
        assertThat(report.capacity().deliveredFrom()).isEqualTo("http_reqs");
        assertThat(report.capacity().steps().get(1).deliveredRate()).isEqualTo(15.0);
        assertThat(report.capacity().sustainedRate()).isEqualTo(10.0);
        assertThat(Files.readString(Path.of(report.directory()).resolve("report.md")))
                .contains("completed requests (the script exports no per-step iterations");

        LoadReport mixed = run(summary(step("step:10", 200, 200, 50, 60, 0), step("step:20", 400, 400, 50, 60, 0))
                .replace("iterations{step:20}", "vus{step:20}"), steps(null, 10.0, 20.0));
        assertThat(mixed.outcome()).isEqualTo(LoadReport.Outcome.INVALID_RESULT);
        assertThat(mixed.detail()).contains("Every staircase step needs an iterations sub-metric");

        LoadReport several = run(summary(step("step:10", 200, 600, 50, 60, 0)).replace("iterations{step:", "vus{step:"),
                steps(null, 10.0));
        assertThat(several.outcome()).isEqualTo(LoadReport.Outcome.INVALID_RESULT);
        assertThat(several.detail()).contains("several requests per iteration").doesNotContain("600");
    }

    @Test void theHeaviestStepNamesWhatTheSystemGetsThroughWhenPushed() throws Exception {
        // pool exhaustion: offered keeps rising, successful requests flatten and then fall
        LoadReport report = run(summary(
                step("step:25", 500, 500, 40, 60, 0),
                step("step:50", 900, 1140, 2246, 3000, 0),
                step("step:75", 800, 1100, 9000, 9900, 0.05)), steps(null, 25.0, 50.0, 75.0));
        LoadReport.Capacity capacity = report.capacity();
        assertThat(capacity.sustainedRate()).isEqualTo(25.0);
        assertThat(capacity.peakOkRequestsPerSecond()).isEqualTo(57.0);
        assertThat(capacity.peakRate()).isEqualTo(50.0);
        assertThat(Files.readString(Path.of(report.directory()).resolve("report.md")))
                .contains("Peak throughput: **57 successful requests/s**, at the 50/s step, beyond the service level");
    }

    @Test void aBystanderThatCollapsesFailsTheStepEvenWhenTheStaircaseHolds() throws Exception {
        CapacityProperties capacity = new CapacityProperties(true, null, "checkout", List.of(10.0, 20.0),
                Duration.ofSeconds(20), 500.0, 0.01, null, null, List.of("browse"));
        String json = summary(
                step("scenario:checkout,step:10", 200, 200, 110, 130, 0),
                step("scenario:checkout,step:20", 400, 400, 120, 180, 0),
                step("scenario:browse,step:10", 1000, 1000, 3, 4, 0),
                step("scenario:browse,step:20", 1000, 1000, 2140, 4000, 0));
        LoadReport report = run(json, capacity);
        assertThat(report.outcome()).isEqualTo(LoadReport.Outcome.PASSED);
        assertThat(report.capacity().sustainedRate()).isEqualTo(10.0);
        assertThat(report.capacity().breakingRate()).isEqualTo(20.0);
        LoadReport.Step step = report.capacity().steps().get(1);
        assertThat(step.reasons()).containsExactly("browse: p95 above limit");
        assertThat(step.bystanders()).singleElement().satisfies(browse -> {
            assertThat(browse.scenario()).isEqualTo("browse");
            assertThat(browse.p95Millis()).isEqualTo(2140.0);
            assertThat(browse.held()).isFalse();
        });
        assertThat(Files.readString(Path.of(report.directory()).resolve("report.md")))
                .contains("| Offered/s | browse p95 ms | browse errors |", "| 20 | 2140 | 0.0% |",
                        "no: browse: p95 above limit");

        LoadReport missing = run(summary(
                step("scenario:checkout,step:10", 200, 200, 110, 130, 0),
                step("scenario:checkout,step:20", 400, 400, 120, 180, 0),
                step("scenario:browse,step:10", 1000, 1000, 3, 4, 0)), capacity);
        assertThat(missing.outcome()).isEqualTo(LoadReport.Outcome.INVALID_RESULT);
        assertThat(missing.detail()).contains("bystander scenario browse must export");

        assertThatThrownBy(() -> new CapacityProperties(true, null, null, List.of(10.0), Duration.ofSeconds(20),
                500.0, null, null, null, List.of("browse"))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("bystanders");
        assertThatThrownBy(() -> new CapacityProperties(true, null, "checkout", List.of(10.0),
                Duration.ofSeconds(20), 500.0, null, null, null, List.of("checkout")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("bystanders");
    }

    @Test void theScriptReceivesThePlanAndTheSummaryMustCarryExactlyThatPlan() throws Exception {
        String three = summary(step("step:10", 200, 200, 50, 60, 0), step("step:12.5", 250, 250, 50, 60, 0),
                step("step:20", 400, 400, 50, 60, 0));
        assertThat(run(three, steps(null, 10.0, 12.5, 20.0)).outcome()).isEqualTo(LoadReport.Outcome.PASSED);
        assertThat(seen).containsEntry("TESTFORGE_LOAD_STEP_RATES", "10,12.5,20")
                .containsEntry("TESTFORGE_LOAD_STEP_HOLD_SECONDS", "20");

        LoadReport missing = run(three, steps(null, 10.0, 12.5, 20.0, 40.0));
        assertThat(missing.outcome()).isEqualTo(LoadReport.Outcome.INVALID_RESULT);
        assertThat(missing.detail()).contains("planned step 40/s is not in the k6 summary");

        LoadReport unplanned = run(three, steps(null, 10.0, 20.0));
        assertThat(unplanned.outcome()).isEqualTo(LoadReport.Outcome.INVALID_RESULT);
        assertThat(unplanned.detail()).contains("does not plan").doesNotContain("12.5");
    }

    @Test void aStepNoSampleReachedFailsAsNoSamplesAndKeepsTheTable() throws Exception {
        String empty = """
                "iterations{step:20}": {"type": "counter", "values": {"count": 0, "rate": 0},
                  "thresholds": {"count>=0": {"ok": true}}},
                "http_reqs{step:20}": {"type": "counter", "values": {"count": 0, "rate": 0},
                  "thresholds": {"count>=0": {"ok": true}}},
                "http_req_duration{step:20}": {"type": "trend", "values": {"min": 0, "max": 0, "avg": 0,
                  "p(95)": 0, "p(99)": 0}, "thresholds": {"max>=0": {"ok": true}}},
                "http_req_failed{step:20}": {"type": "rate", "values": {"rate": 0, "passes": 0, "fails": 0},
                  "thresholds": {"rate>=0": {"ok": true}}}
                """;
        // fail-on-empty-thresholds is on by default: a step is not a tag typo, it is a step that did not hold
        LoadReport report = run(summary(step("step:10", 200, 200, 50, 60, 0), empty), steps(null, 10.0, 20.0));
        assertThat(report.outcome()).isEqualTo(LoadReport.Outcome.PASSED);
        assertThat(report.capacity().sustainedRate()).isEqualTo(10.0);
        assertThat(report.capacity().breakingRate()).isEqualTo(20.0);
        LoadReport.Step step = report.capacity().steps().get(1);
        assertThat(step.reasons()).containsExactly("no samples");
        assertThat(step.p95Millis()).as("an empty trend is not a 0 ms p95").isNull();
        assertThat(Files.readString(Path.of(report.directory()).resolve("report.md")))
                .contains("| 20 | 0 | 0.0% | — | — | — | — | no: no samples |");
    }

    @Test void aRequiredRateTheRunDidNotReachFailsItsThresholds() throws Exception {
        String json = summary(step("step:10", 200, 200, 50, 60, 0), step("step:20", 400, 400, 900, 950, 0),
                step("step:40", 800, 800, 2000, 2500, 0));
        LoadReport met = run(json, required(null, 10.0, 10.0, 20.0, 40.0));
        assertThat(met.outcome()).isEqualTo(LoadReport.Outcome.PASSED);
        assertThat(met.capacity().requiredMet()).isTrue();

        LoadReport below = run(json, required(null, 20.0, 10.0, 20.0, 40.0));
        assertThat(below.outcome()).isEqualTo(LoadReport.Outcome.THRESHOLDS_FAILED);
        assertThat(below.detail()).isEqualTo("Capacity: the service level held only up to 10/s, below the required 20/s");
        assertThat(below.capacity().requiredMet()).isFalse();
        assertThat(Files.readString(Path.of(below.directory()).resolve("report.md")))
                .contains("Required: at least 20/s — **not met**", "The limit lies between the two");
    }

    @Test void theReadingIsOffByDefaultAndNeedsItsPlanAndLimitsWhenOn() throws Exception {
        assertThat(run(summary(step("step:10", 200, 200, 50, 60, 0)), null).capacity()).isNull();
        assertThat(seen).doesNotContainKey("TESTFORGE_LOAD_STEP_RATES");
        List<Double> rates = List.of(10.0, 20.0);
        Duration hold = Duration.ofSeconds(20);
        assertThatThrownBy(() -> new CapacityProperties(true, null, null, rates, null, 500.0, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("step-hold");
        assertThatThrownBy(() -> new CapacityProperties(true, null, null, rates, hold, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("max-p95-millis");
        assertThatThrownBy(() -> new CapacityProperties(true, null, null, null, hold, 500.0, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("rates");
        assertThatThrownBy(() -> new CapacityProperties(true, null, null, rates, Duration.ofMillis(2500), 500.0,
                null, null, null)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("whole seconds");
        assertThatThrownBy(() -> new CapacityProperties(true, null, null, List.of(20.0, 10.0), hold, 500.0, null,
                null, null)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("strictly increasing");
        assertThatThrownBy(() -> new CapacityProperties(true, null, null, rates, hold, 500.0, null, null, 40.0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("above the top step");
        assertThatThrownBy(() -> new CapacityProperties(false, null, null, null, null, null, null, 1.5, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CapacityProperties(false, "step}", null, null, null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
