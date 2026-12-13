package io.testforge.example;

import static org.assertj.core.api.Assertions.assertThat;

import io.testforge.artifact.ArtifactSink;
import io.testforge.load.LoadProcess;
import io.testforge.load.LoadReport;
import io.testforge.load.LoadRunner;
import io.testforge.load.TestForgeLoadAutoConfiguration;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** Offline wiring example: the process seam stands in for k6; real acceptance is module-load:k6Test. */
class LoadExampleTest {
    @TempDir Path dir;

    @Test void runsANativeScenarioAndPublishesItsVerdict() throws Exception {
        Path script = dir.resolve("orders.js");
        Files.writeString(script, "// In a real job use docs/examples/load-api.js\n");
        LoadProcess k6 = (command, cwd, env, timeout) -> {
            if (command.contains("version")) {
                return new LoadProcess.Result(0, false, "k6 v2.3.0 (example)");
            }
            Files.writeString(Path.of(env.get("TESTFORGE_LOAD_SUMMARY")), """
                    {"metrics": {
                      "iterations": {"values": {"count": 2}},
                      "http_reqs": {"values": {"count": 2, "rate": 1}},
                      "http_req_failed": {"values": {"rate": 0}, "thresholds": {"rate<0.01": {"ok": true}}}
                    }}
                    """);
            return new LoadProcess.Result(0, false, "");
        };
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(TestForgeLoadAutoConfiguration.class))
                .withBean(LoadProcess.class, () -> k6)
                .withBean(ArtifactSink.class, () -> ArtifactSink.NO_OP)
                .withPropertyValues("forge.load.enabled=true", "forge.load.script=" + script,
                        "forge.load.base-url=http://127.0.0.1:8080", "forge.load.output-dir=" + dir.resolve("runs"))
                .run(context -> {
                    LoadReport report = context.getBean(LoadRunner.class).assertHealthy();
                    assertThat(report.outcome()).isEqualTo(LoadReport.Outcome.PASSED);
                    assertThat(report.metrics().requests()).isEqualTo(2);
                });
    }

    /**
     * A capacity staircase (docs/examples/load-capacity.js): k6 tags each held step, the runner names the
     * last step that held the service level. Here a stand-in summary bends at 40 iterations/s.
     */
    @Test void readsACapacityStaircaseStepByStep() throws Exception {
        Path script = dir.resolve("capacity.js");
        Files.writeString(script, "// In a real job use docs/examples/load-capacity.js\n");
        String steps = String.join(",", step(10, 200, 110, 0), step(20, 400, 130, 0), step(40, 560, 2300, 0.12));
        LoadProcess k6 = (command, cwd, env, timeout) -> {
            if (command.contains("version")) {
                return new LoadProcess.Result(0, false, "k6 v2.3.0 (example)");
            }
            Files.writeString(Path.of(env.get("TESTFORGE_LOAD_SUMMARY")), """
                    {"metrics": {
                      "iterations": {"values": {"count": 1160}},
                      "http_reqs": {"values": {"count": 1160, "rate": 15}},
                      "dropped_iterations": {"values": {"count": 90}},
                      %s
                    }}
                    """.formatted(steps));
            return new LoadProcess.Result(0, false, "");
        };
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(TestForgeLoadAutoConfiguration.class))
                .withBean(LoadProcess.class, () -> k6)
                .withBean(ArtifactSink.class, () -> ArtifactSink.NO_OP)
                .withPropertyValues("forge.load.enabled=true", "forge.load.script=" + script,
                        "forge.load.base-url=http://127.0.0.1:8080", "forge.load.output-dir=" + dir.resolve("runs"),
                        // a stress run drops arrivals on purpose; the report marks those steps instead
                        "forge.load.policy.fail-on-dropped-iterations=false",
                        "forge.load.capacity.enabled=true", "forge.load.capacity.scenario=capacity",
                        "forge.load.capacity.rates=10,20,40", "forge.load.capacity.step-hold=20s",
                        "forge.load.capacity.max-p95-millis=500", "forge.load.capacity.required-rate=20")
                .run(context -> {
                    LoadReport report = context.getBean(LoadRunner.class).run();
                    assertThat(report.capacity().sustainedRate()).isEqualTo(20.0);
                    assertThat(report.capacity().breakingRate()).isEqualTo(40.0);
                    assertThat(report.capacity().requiredMet()).isTrue();
                    assertThat(report.capacity().steps().get(2).reasons())
                            .containsExactly("under-delivered", "p95 above limit", "errors above limit");
                    assertThat(Files.readString(Path.of(report.directory()).resolve("report.md")))
                            .contains("up to **20/s**", "k6 dropped 90 iterations");
                });
    }

    private static String step(int rate, long iterations, double p95, double errors) {
        String tags = "{scenario:capacity,step:" + rate + "}";
        return """
                "iterations%1$s": {"type": "counter", "values": {"count": %2$d}, "thresholds": {"count>=0": {"ok": true}}},
                "http_reqs%1$s": {"type": "counter", "values": {"count": %2$d}, "thresholds": {"count>=0": {"ok": true}}},
                "http_req_duration%1$s": {"type": "trend", "values": {"min": 1, "max": %3$s, "avg": 9, "p(95)": %3$s,
                  "p(99)": %3$s}, "thresholds": {"max>=0": {"ok": true}}},
                "http_req_failed%1$s": {"type": "rate", "values": {"rate": %4$s, "passes": 1, "fails": 1},
                  "thresholds": {"rate>=0": {"ok": true}}}
                """.formatted(tags, iterations, p95, errors);
    }
}
