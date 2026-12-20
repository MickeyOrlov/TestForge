package io.testforge.run;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.testforge.api.discovery.OpenApiSpecParser;
import io.testforge.api.explorer.ContractGuard;
import io.testforge.api.explorer.ContractGuardReporter;
import io.testforge.api.explorer.OperationSelector;
import io.testforge.api.explorer.ResponseContractChecker;
import io.testforge.console.ConsoleJobs;
import io.testforge.http.HttpTrafficSummary;
import io.testforge.reporting.ArtifactManifestWriter;
import io.testforge.reporting.ArtifactReportingLifecycle;
import io.testforge.reporting.ArtifactRunLayout;
import io.testforge.reporting.ArtifactSummaryWriter;
import io.testforge.reporting.RunArtifactSink;
import io.testforge.security.PassiveSecurityChecks;
import io.testforge.security.SecurityCollector;
import io.testforge.security.SecurityRunner;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * {@code testforge run <job>}: runs a command {@code testforge.yml} declares and leaves the run directory a Java
 * run leaves, so module-quality judges the two the same way — whatever language the tests are written in.
 *
 * <ol>
 *   <li>With {@code run.upstream}, an embedded WireMock reverse proxy on {@code 127.0.0.1} forwards to that one
 *       target of the job; the command gets its address as {@code TESTFORGE_BASE_URL}.</li>
 *   <li>The command runs in the job's workdir with the job's env and {@code TESTFORGE_RUN_ID}, its output on
 *       this process's, within the job's timeout.</li>
 *   <li>Each exchange the proxy completed fed {@code http-summary}, the contract guard and {@code api-coverage},
 *       and the passive security checks — the existing Java producers, configured by {@code run.settings}.
 *       Bodies stay in memory; every report is value-free, as in a Java run. With {@code run.har}, the calls the
 *       browser tests' HAR files show and the proxy did not see go the same way ({@link HarTraffic}).</li>
 *   <li>The JUnit XML the command wrote is copied to {@code <run>/junit}; {@code run.json} says what was and
 *       was not measured; module-reporting writes the manifest.</li>
 * </ol>
 *
 * Without {@code run.upstream} only the JUnit XML is collected: functional and stability are measured, every
 * traffic dimension is NOT MEASURED.
 */
public class TestforgeRun {

    static final String SOURCE = "module-run";
    static final String BASE_URL = "TESTFORGE_BASE_URL";
    static final String RUN_ID = "TESTFORGE_RUN_ID";
    private static final String NO_BODY = "the HAR does not hold the response body (recorded without content:"
            + " \"embed\", or the page closed before it read it)";

    /**
     * What a run left.
     *
     * @param exitCode   the command's exit code; {@code -1} when it timed out
     * @param exchanges  requests judged: those the proxy forwarded and, with {@code run.har}, the HAR's calls
     * @param har        what the HAR files gave, or {@code null} when the job declares none
     * @param notMeasured report → why it is not in the run
     */
    public record Result(String job, String runId, Path runDirectory, Path junitDirectory, int exitCode,
                         boolean timedOut, Duration duration, long exchanges, int junitFiles, int staleJunitFiles,
                         List<String> measured, Map<String, String> notMeasured, Har har) {

        public boolean passed() {
            return exitCode == 0 && !timedOut;
        }
    }

    /**
     * What the HAR files of {@code run.har} held, in numbers only: no URL, no name, no value.
     *
     * @param files           HAR files read
     * @param staleFiles      older than the command: a previous run's, left alone
     * @param leftOut         reason → files written by this run that gave nothing
     * @param judged          entries handed to the producers
     * @param throughProxy    entries the recording proxy had already counted
     * @param elsewhere       entries for any other origin, or outside the base path of {@code run.upstream}
     * @param pageTraffic     navigations, static assets and preflights of {@code run.upstream}
     * @param answeredLocally answered by the test ({@code route.fulfill}) or the browser's cache
     * @param noResponse      aborted or blocked by the browser: nothing to judge
     * @param withoutBody     judged entries whose response body the HAR does not hold
     */
    public record Har(int files, int staleFiles, Map<String, Integer> leftOut, long judged,
                      long throughProxy, long elsewhere, long pageTraffic, long answeredLocally, long noResponse,
                      long withoutBody) {
    }

    /** The job cannot run as declared; nothing was started. */
    public static class Refused extends RuntimeException {
        public Refused(String message) {
            super(message);
        }
    }

    private final Path project;
    private final Path artifactsRoot;
    private final PrintStream log;

    /**
     * @param project       the directory holding {@code testforge.yml}
     * @param artifactsRoot where run directories go; relative to {@code project}
     */
    public TestforgeRun(Path project, Path artifactsRoot, PrintStream log) {
        this.project = project.toAbsolutePath().normalize();
        this.artifactsRoot = this.project.resolve(artifactsRoot).normalize();
        this.log = log == null ? new PrintStream(PrintStream.nullOutputStream()) : log;
    }

    /** @param runId {@code null} for a fresh time-sortable id */
    public Result run(String jobId, String runId) throws IOException, InterruptedException {
        ConsoleJobs.Catalog catalog = ConsoleJobs.read(project);
        if (!catalog.present()) {
            throw new Refused("no " + catalog.file() + " in " + project);
        }
        ConsoleJobs.Job job = catalog.job(jobId).orElseThrow(() -> new Refused("no job " + jobId + " in "
                + catalog.file() + catalog.problems().stream().filter(p -> p.startsWith(jobId + ": "))
                .map(p -> " (" + p + ")").findFirst().orElse("")));
        ConsoleJobs.Run spec = job.run() != null ? job.run()
                : new ConsoleJobs.Run(null, List.of("build/test-results"), List.of(), null);
        Path workdir = project.resolve(job.workdir()).normalize();

        ArtifactRunLayout layout = new ArtifactRunLayout(artifactsRoot, runId);
        RunArtifactSink sink = new RunArtifactSink(layout);
        ArtifactReportingLifecycle reporting = new ArtifactReportingLifecycle(sink, layout,
                new ArtifactManifestWriter(), new ArtifactSummaryWriter());
        reporting.start();
        RunSettings settings;
        try {
            settings = RunSettings.load(spec.settings() == null ? null : project.resolve(spec.settings()),
                    sink.directoryFor("module-security"));
        } catch (RuntimeException e) {
            throw new Refused(e.getMessage());
        }

        HttpTrafficSummary summary = new HttpTrafficSummary(sink);
        ContractGuard guard = settings.guarded() ? new ContractGuard(new OpenApiSpecParser(), new OperationSelector(),
                new ResponseContractChecker(new ObjectMapper()), settings.discovery(), settings.guard()) : null;
        SecurityCollector collector = new SecurityCollector(settings.security().maxEntries());
        PassiveSecurityChecks passive = settings.passive()
                ? new PassiveSecurityChecks(settings.security().passive(), collector) : null;
        TrafficAnalysis analysis = spec.upstream() == null ? null
                : new TrafficAnalysis(spec.upstream(), summary, guard, passive, collector);

        Instant started = Instant.now();
        int exitCode;
        boolean timedOut = false;
        RecordingProxy proxy = analysis == null ? null : RecordingProxy.start(spec.upstream(), analysis);
        try {
            ProcessBuilder builder = new ProcessBuilder(job.command()).directory(workdir.toFile()).inheritIO();
            builder.environment().putAll(job.env());
            builder.environment().put(RUN_ID, layout.runId());
            if (proxy != null) {
                builder.environment().put(BASE_URL, proxy.baseUrl());
                log.println("testforge run " + job.id() + ": " + BASE_URL + "=" + proxy.baseUrl()
                        + " forwards to " + spec.upstream() + " only");
            }
            Process process;
            try {
                process = builder.start();
            } catch (IOException e) {
                throw new Refused("could not start " + job.command().getFirst() + ": " + e.getMessage());
            }
            if (process.waitFor(job.timeout().toMillis(), TimeUnit.MILLISECONDS)) {
                exitCode = process.exitValue();
            } else {
                timedOut = true;
                exitCode = -1;
                stop(process);
                log.println("testforge run " + job.id() + ": timed out after " + job.timeout());
            }
        } finally {
            if (proxy != null) {
                // waits for exchanges in flight, so every one reaches the analysis before the reports
                proxy.close();
            }
        }
        Duration duration = Duration.between(started, Instant.now());
        Har har = proxy == null || spec.har().isEmpty() ? null
                : HarTraffic.collect(workdir, spec.har(), started, spec.upstream(), proxy, analysis);

        List<String> measured = new ArrayList<>();
        Map<String, String> notMeasured = new LinkedHashMap<>();
        if (analysis == null) {
            String why = "the job declares no run.upstream: the tests' traffic did not pass the recording proxy";
            List.of("http-summary", "contract-guard", "api-coverage", "security").forEach(r -> notMeasured.put(r, why));
        } else {
            summary.stop();
            if (analysis.exchanges() == 0) {
                notMeasured.put("http-summary", "no request reached the proxy"
                        + (har == null ? "" : " and no HAR entry was a call to run.upstream"));
            } else {
                measured.add("http-summary");
            }
            if (guard == null) {
                String why = "forge.contract-guard.enabled is off or no forge.api-discovery spec is registered";
                notMeasured.put("contract-guard", why);
                notMeasured.put("api-coverage", why);
            } else if (guard.checkedResponses() == 0) {
                String why = analysis.withoutBody() == 0 ? "no response was checked"
                        : "no response was checked: " + NO_BODY;
                notMeasured.put("contract-guard", why);
                notMeasured.put("api-coverage", why);
            } else {
                new ContractGuardReporter(guard, sink).stop();
                measured.add("contract-guard");
                measured.add("api-coverage");
            }
            if (passive == null) {
                notMeasured.put("security", "forge.security.passive.enabled is off");
            } else {
                try {
                    if (new SecurityRunner(settings.security(), collector, sink).run().measured()) {
                        measured.add("security");
                    } else {
                        notMeasured.put("security", "no response was inspected");
                    }
                } catch (RuntimeException e) {
                    notMeasured.put("security", "the security reports could not be written: " + e.getMessage());
                }
            }
            if (analysis.unanalysed() > 0) {
                notMeasured.put("exchanges", analysis.unanalysed() + " of " + analysis.exchanges()
                        + " exchanges could not be analysed; the reports undercount them");
            }
            if (har != null) {
                judgeHar(har, spec, measured, notMeasured);
            }
        }

        Path junit = layout.runRoot().resolve("junit");
        JunitCollector.Collected collected = JunitCollector.collect(workdir, spec.junit(), started, junit);
        if (collected.files() == 0) {
            notMeasured.put("junit", "no JUnit XML written during the run under " + spec.junit());
        } else {
            measured.add("junit");
        }

        Result result = new Result(job.id(), layout.runId(), layout.runRoot(), junit, exitCode, timedOut, duration,
                analysis == null ? 0 : analysis.exchanges(), collected.files(), collected.stale(),
                List.copyOf(measured), Map.copyOf(notMeasured), har);
        writeRunReport(sink, job, spec, result);
        reporting.stop();
        return result;
    }

    /** The HAR is measured only when every file the run wrote was read and held a call to the service. */
    private static void judgeHar(Har har, ConsoleJobs.Run spec, List<String> measured,
                                 Map<String, String> notMeasured) {
        if (!har.leftOut().isEmpty()) {
            int leftOut = har.leftOut().values().stream().mapToInt(Integer::intValue).sum();
            String reasons = new java.util.TreeMap<>(har.leftOut()).entrySet().stream()
                    .map(e -> e.getValue() + " " + e.getKey()).collect(java.util.stream.Collectors.joining(", "));
            notMeasured.put("har", leftOut + " of " + (har.files() + leftOut) + " HAR files left out (" + reasons
                    + "); the reports undercount their calls");
        } else if (har.files() == 0) {
            notMeasured.put("har", "no HAR file written during the run under " + spec.har()
                    + (har.staleFiles() == 0 ? "" : "; " + har.staleFiles() + " older than the run left out"));
        } else if (har.judged() == 0) {
            notMeasured.put("har", "no HAR entry was a call to run.upstream that the proxy had not counted");
        } else {
            measured.add("har");
        }
        if (har.withoutBody() > 0) {
            notMeasured.put("har-bodies", har.withoutBody() + " of " + har.judged() + " HAR calls are in http-summary"
                    + " only: " + NO_BODY);
        }
    }

    /** {@code run.json}: what ran and what the run measured — counts and names, never a value or an env entry. */
    private static void writeRunReport(RunArtifactSink sink, ConsoleJobs.Job job, ConsoleJobs.Run spec, Result result) {
        try {
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("formatVersion", 1);
            report.put("job", job.id());
            report.put("kind", job.kind());
            report.put("traffic", job.traffic().name().toLowerCase(java.util.Locale.ROOT));
            report.put("upstream", spec.upstream());
            report.put("exitCode", result.exitCode());
            report.put("timedOut", result.timedOut());
            report.put("durationMillis", result.duration().toMillis());
            report.put("exchanges", result.exchanges());
            if (result.har() != null) {
                report.put("har", result.har());
            }
            report.put("junitFiles", result.junitFiles());
            report.put("staleJunitFiles", result.staleJunitFiles());
            report.put("measured", result.measured());
            report.put("notMeasured", new java.util.TreeMap<>(result.notMeasured()));
            Path file = sink.newFile(SOURCE, "run.json");
            Files.createDirectories(file.getParent());
            new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(file.toFile(), report);
            sink.registerFile(SOURCE, "run", "run.json", file, "application/json",
                    Map.of("healthy", String.valueOf(result.passed()), "job", job.id(),
                            "exchanges", String.valueOf(result.exchanges())));
        } catch (IOException | RuntimeException e) {
            // best effort, as every report of the run index: the command's result stands without it
        }
    }

    /** The command and every process it started: a timed-out job leaves nothing running. */
    private static void stop(Process process) throws InterruptedException {
        List<ProcessHandle> tree = process.descendants().toList();
        tree.forEach(ProcessHandle::destroy);
        process.destroy();
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            tree.forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }
        tree.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
    }
}
