package io.testforge.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JobsTest {

    @TempDir
    Path project;

    private ConsoleProperties properties;
    private JobRunner runner;
    private final ConsoleBusy busy = new ConsoleBusy();

    @BeforeEach
    void declare() throws IOException {
        Files.writeString(project.resolve("testforge.yml"), """
                jobs:
                  hello:
                    title: Say hello
                    kind: command
                    command: ["sh", "-c", "echo hello; echo second"]
                  zap:
                    kind: security-audit
                    traffic: active
                    targets: ["http://127.0.0.1:9"]
                    command: ["sh", "-c", "echo scanning"]
                  sleeper:
                    kind: command
                    command: ["sh", "-c", "sleep 30 & sleep 30 & wait"]
                  chatty:
                    kind: command
                    command: ["sh", "-c", "i=0; while [ $i -lt 50 ]; do echo line$i; i=$((i+1)); done"]
                  slow:
                    kind: command
                    timeout: 1s
                    command: ["sleep", "30"]
                  env-check:
                    kind: command
                    env: { GREETING: "hi there" }
                    command: ["sh", "-c", "echo $GREETING"]
                  shell-line:
                    kind: command
                    command: "rm -rf /"
                  quiet-load:
                    kind: load
                    command: ["k6", "run", "x.js"]
                  no-targets:
                    kind: command
                    traffic: passive
                    command: ["true"]
                  outside:
                    kind: command
                    workdir: ..
                    command: ["true"]
                  typo:
                    kind: command
                    comand: ["true"]
                """);
        properties = new ConsoleProperties(true, project.toString(), null, null, null, null, null, null, null, 10, null,
                null, null);
        ConsoleAudit audit = new ConsoleAudit(properties.resolve(properties.auditFile()), new ObjectMapper(),
                Clock.systemUTC());
        runner = new JobRunner(properties, () -> ConsoleJobs.read(properties), Set::of, audit, busy,
                Clock.systemUTC());
    }

    @AfterEach
    void stop() {
        runner.destroy();
    }

    @Test
    void theCatalogIsWhatTheFileDeclaresAndSaysWhyAJobIsLeftOut() {
        ConsoleJobs.Catalog catalog = ConsoleJobs.read(properties);

        assertThat(catalog.jobs()).extracting(ConsoleJobs.Job::id)
                .containsExactly("hello", "zap", "sleeper", "chatty", "slow", "env-check");
        assertThat(catalog.problems()).hasSize(5).anySatisfy(p -> assertThat(p).startsWith("shell-line: command is a"))
                .anySatisfy(p -> assertThat(p).startsWith("quiet-load: a load job says its traffic"))
                .anySatisfy(p -> assertThat(p).startsWith("no-targets: a job with passive traffic lists its targets"))
                .anySatisfy(p -> assertThat(p).startsWith("outside: workdir is a directory inside the project"))
                .anySatisfy(p -> assertThat(p).startsWith("typo: unknown key comand"));
        assertThat(catalog.job("zap").orElseThrow().traffic()).isEqualTo(ConsoleJobs.Traffic.ACTIVE);
        assertThat(ConsoleJobs.read(ConsoleProperties.of(project.resolve("none").toString())).present()).isFalse();
    }

    @Test
    void aRecordedJobForwardsOnlyToOneOfItsTargets() throws IOException {
        Path other = Files.createDirectories(project.resolve("other"));
        Files.writeString(other.resolve("testforge.yml"), """
                jobs:
                  api:
                    kind: command
                    traffic: active
                    targets: ["http://localhost:8080/api"]
                    command: ["pytest"]
                    run:
                      upstream: http://LOCALHOST:8080/api/v1
                      junit: [reports]
                      har: [test-results, e2e/run.har]
                      settings: testforge-run.yml
                  defaults:
                    kind: command
                    traffic: passive
                    targets: ["https://shop.test"]
                    command: ["pytest"]
                    run: { upstream: "https://shop.test:443" }
                  elsewhere:
                    kind: command
                    traffic: active
                    targets: ["http://localhost:8080"]
                    command: ["pytest"]
                    run: { upstream: "http://localhost:8081" }
                  silent:
                    kind: command
                    targets: ["http://localhost:8080"]
                    command: ["pytest"]
                    run: { upstream: "http://localhost:8080" }
                  escape:
                    kind: command
                    command: ["pytest"]
                    run: { junit: ["../reports"] }
                  har-escape:
                    kind: command
                    traffic: active
                    targets: ["http://localhost:8080"]
                    command: ["npx", "playwright", "test"]
                    run: { upstream: "http://localhost:8080", har: ["../other/run.har"] }
                  har-alone:
                    kind: command
                    command: ["npx", "playwright", "test"]
                    run: { har: [test-results] }
                  typo:
                    kind: command
                    command: ["pytest"]
                    run: { upstrem: "http://localhost:8080" }
                """);

        ConsoleJobs.Catalog catalog = ConsoleJobs.read(other);

        assertThat(catalog.jobs()).extracting(ConsoleJobs.Job::id).containsExactly("api", "defaults");
        assertThat(catalog.job("api").orElseThrow().run())
                .isEqualTo(new ConsoleJobs.Run("http://LOCALHOST:8080/api/v1", List.of("reports"),
                        List.of("test-results", "e2e/run.har"), "testforge-run.yml"));
        assertThat(catalog.job("defaults").orElseThrow().run().junit()).containsExactly("build/test-results");
        assertThat(catalog.job("defaults").orElseThrow().run().har()).isEmpty();
        assertThat(catalog.problems()).hasSize(6)
                .anySatisfy(p -> assertThat(p).startsWith("har-escape: run.har lists paths inside"))
                .anySatisfy(p -> assertThat(p).startsWith("har-alone: run.har needs run.upstream"))
                .anySatisfy(p -> assertThat(p).startsWith("elsewhere: run.upstream is an http(s) URL with the origin"))
                .anySatisfy(p -> assertThat(p).startsWith("silent: a job with run.upstream sends traffic"))
                .anySatisfy(p -> assertThat(p).startsWith("escape: run.junit lists paths inside"))
                .anySatisfy(p -> assertThat(p).startsWith("typo: unknown key run.upstrem"));
        assertThat(ConsoleJobs.read(properties).job("hello").orElseThrow().run()).isNull();
    }

    @Test
    void anUndeclaredCommandCannotRun() throws IOException {
        assertThatThrownBy(() -> runner.start("shell-line", false)).isInstanceOf(JobRunner.Refused.class)
                .satisfies(e -> assertThat(((JobRunner.Refused) e).status()).isEqualTo(404));
        assertThatThrownBy(() -> runner.start("../../bin/sh", false)).isInstanceOf(JobRunner.Refused.class);

        assertThat(runner.executions()).isEmpty();
        assertThat(audit()).anySatisfy(line -> assertThat(line).contains("\"action\":\"refused\"")
                .contains("\"reason\":\"not declared\""));
    }

    @Test
    void aTrafficJobWithoutConfirmationDoesNotStart() {
        assertThatThrownBy(() -> runner.start("zap", false)).isInstanceOf(JobRunner.Refused.class)
                .satisfies(e -> {
                    JobRunner.Refused refused = (JobRunner.Refused) e;
                    assertThat(refused.status()).isEqualTo(428);
                    assertThat(refused.body()).containsEntry("targets", List.of("http://127.0.0.1:9"));
                });
        assertThat(runner.executions()).as("nothing started").isEmpty();

        JobRunner.Execution confirmed = runner.start("zap", true);
        await().atMost(Duration.ofSeconds(10)).until(() -> confirmed.state() != JobRunner.State.RUNNING);
        assertThat(confirmed.state()).isEqualTo(JobRunner.State.SUCCEEDED);
        assertThat(lines(confirmed)).containsExactly("scanning");
    }

    @Test
    void cancelLeavesNoProcess() throws IOException {
        JobRunner.Execution execution = runner.start("sleeper", false);
        long pid = execution.pid().orElseThrow();
        ProcessHandle shell = ProcessHandle.of(pid).orElseThrow();
        await().atMost(Duration.ofSeconds(10)).until(() -> shell.descendants().count() >= 2);
        List<ProcessHandle> tree = new ArrayList<>(shell.descendants().toList());
        tree.add(shell);

        runner.cancel(execution.id());

        await().atMost(Duration.ofSeconds(15)).until(() -> tree.stream().noneMatch(ProcessHandle::isAlive));
        assertThat(execution.state()).isEqualTo(JobRunner.State.CANCELLED);
        await().atMost(Duration.ofSeconds(5)).until(() -> execution.finishedAt() != null);
        assertThat(audit()).anySatisfy(line -> assertThat(line).contains("\"action\":\"cancel\""));
    }

    @Test
    void oneJobRunsAtATime() {
        JobRunner.Execution sleeper = runner.start("sleeper", false);

        assertThatThrownBy(() -> runner.start("hello", false)).isInstanceOf(JobRunner.Refused.class)
                .satisfies(e -> assertThat(((JobRunner.Refused) e).status()).isEqualTo(409));

        runner.cancel(sleeper.id());
        await().atMost(Duration.ofSeconds(15)).until(() -> sleeper.finishedAt() != null);
        JobRunner.Execution hello = runner.start("hello", false);
        await().atMost(Duration.ofSeconds(10)).until(() -> hello.state() == JobRunner.State.SUCCEEDED);
        assertThat(lines(hello)).containsExactly("hello", "second");
        assertThat(hello.exitCode()).isZero();
    }

    @Test
    void noJobStartsWhileABaselinePreviewRuns() {
        assertThat(busy.acquire("baseline preview")).isTrue();

        assertThatThrownBy(() -> runner.start("hello", false)).isInstanceOf(JobRunner.Refused.class)
                .hasMessageContaining("baseline preview");

        busy.release("baseline preview");
        JobRunner.Execution hello = runner.start("hello", false);
        await().atMost(Duration.ofSeconds(10)).until(() -> hello.state() == JobRunner.State.SUCCEEDED);
        await().atMost(Duration.ofSeconds(5)).until(() -> busy.holder() == null);
    }

    @Test
    void theLogKeepsTheNewestLinesAndCountsTheRest() {
        JobRunner.Execution chatty = runner.start("chatty", false);
        await().atMost(Duration.ofSeconds(10)).until(() -> chatty.state() == JobRunner.State.SUCCEEDED);
        await().atMost(Duration.ofSeconds(5)).until(() -> ((Number) chatty.log(0).get("last")).longValue() == 50);

        Map<String, Object> log = chatty.log(0);
        assertThat(lines(chatty)).hasSize(10).startsWith("line40").endsWith("line49");
        assertThat(log.get("dropped")).isEqualTo(40L);
        assertThat(chatty.log(48).get("lines")).asList().hasSize(2);
    }

    @Test
    void aJobPastItsTimeoutIsStopped() throws IOException {
        JobRunner.Execution slow = runner.start("slow", false);
        ProcessHandle process = ProcessHandle.of(slow.pid().orElseThrow()).orElseThrow();

        await().atMost(Duration.ofSeconds(15)).until(() -> slow.state() == JobRunner.State.TIMED_OUT
                && !process.isAlive());
        assertThat(audit()).anySatisfy(line -> assertThat(line).contains("\"action\":\"timeout\""));
    }

    @Test
    void theDeclaredEnvironmentIsAddedAndAFinishIsAudited() throws IOException {
        JobRunner.Execution env = runner.start("env-check", false);
        await().atMost(Duration.ofSeconds(10)).until(() -> env.finishedAt() != null);
        await().atMost(Duration.ofSeconds(5)).until(() -> !lines(env).isEmpty());

        assertThat(lines(env)).containsExactly("hi there");
        assertThat(audit()).anySatisfy(line -> assertThat(line).contains("\"action\":\"finish\"")
                .contains("\"outcome\":\"SUCCEEDED\"")).noneSatisfy(line -> assertThat(line).contains("hi there"));
    }

    @SuppressWarnings("unchecked")
    private static List<String> lines(JobRunner.Execution execution) {
        return ((List<JobRunner.Line>) execution.log(0).get("lines")).stream().map(JobRunner.Line::text).toList();
    }

    private List<String> audit() throws IOException {
        Path file = properties.resolve(properties.auditFile());
        return Files.isRegularFile(file) ? Files.readAllLines(file) : List.of();
    }
}
