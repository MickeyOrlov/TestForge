package io.testforge.console;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;

/**
 * Starts a declared job, keeps the newest lines of its output, cancels it
 * with every process it started, and records each action in the audit log.
 * One job runs at a time: two load or audit jobs would measure each other.
 */
public class JobRunner implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(JobRunner.class);
    private static final Pattern ANSI = Pattern.compile("\u001B\\[[0-?]*[ -/]*[@-~]");
    static final int MAX_LINE = 4000;
    static final int KEEP_EXECUTIONS = 20;
    static final Duration GRACE = Duration.ofSeconds(5);

    public enum State { RUNNING, SUCCEEDED, FAILED, CANCELLED, TIMED_OUT, NOT_STARTED }

    public record Line(long seq, String text) {
    }

    /** Why a job did not start: the status to answer with, and what the page shows. */
    public static class Refused extends RuntimeException {
        private final int status;
        private final transient Map<String, Object> body;

        Refused(int status, String message, Map<String, Object> extra) {
            super(message);
            this.status = status;
            this.body = new LinkedHashMap<>(extra);
            this.body.put("error", message);
        }

        public int status() {
            return status;
        }

        public Map<String, Object> body() {
            return body;
        }
    }

    /** One start of a job: its state, the newest lines of its output, the runs it left. */
    public static final class Execution {
        private final String id;
        private final ConsoleJobs.Job job;
        private final Instant startedAt;
        private final Set<String> runsBefore;
        private final Deque<Line> lines = new ArrayDeque<>();
        private volatile State state = State.RUNNING;
        private volatile Instant finishedAt;
        private volatile Integer exitCode;
        private volatile String detail;
        private volatile List<String> newRuns = List.of();
        private long seq;
        private long dropped;
        private Process process;
        private ScheduledFuture<?> timeout;

        Execution(String id, ConsoleJobs.Job job, Instant startedAt, Set<String> runsBefore) {
            this.id = id;
            this.job = job;
            this.startedAt = startedAt;
            this.runsBefore = runsBefore;
        }

        public String id() {
            return id;
        }

        public ConsoleJobs.Job job() {
            return job;
        }

        public Instant startedAt() {
            return startedAt;
        }

        public Instant finishedAt() {
            return finishedAt;
        }

        public State state() {
            return state;
        }

        public Integer exitCode() {
            return exitCode;
        }

        public String detail() {
            return detail;
        }

        public List<String> newRuns() {
            return newRuns;
        }

        /** The kept lines after {@code after}, and how many older lines were dropped. */
        public synchronized Map<String, Object> log(long after) {
            List<Line> out = lines.stream().filter(l -> l.seq() > after).toList();
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("lines", out);
            result.put("last", seq);
            result.put("dropped", dropped);
            return result;
        }

        synchronized void add(String text, int keep) {
            String clean = ANSI.matcher(text).replaceAll("");
            if (clean.length() > MAX_LINE) {
                clean = clean.substring(0, MAX_LINE) + " …";
            }
            lines.addLast(new Line(++seq, clean));
            while (lines.size() > keep) {
                lines.removeFirst();
                dropped++;
            }
        }

        Optional<Long> pid() {
            Process p = process;
            return p == null ? Optional.empty() : Optional.of(p.pid());
        }
    }

    private final ConsoleProperties properties;
    private final Supplier<ConsoleJobs.Catalog> catalog;
    private final Supplier<Set<String>> runs;
    private final ConsoleAudit audit;
    private final ConsoleBusy busy;
    private final Clock clock;
    private final ScheduledExecutorService timer;
    private final Map<String, Execution> executions = new LinkedHashMap<>();

    public JobRunner(ConsoleProperties properties, Supplier<ConsoleJobs.Catalog> catalog,
                     Supplier<Set<String>> runs, ConsoleAudit audit, ConsoleBusy busy, Clock clock) {
        this.properties = properties;
        this.catalog = catalog;
        this.runs = runs;
        this.audit = audit;
        this.busy = busy;
        this.clock = clock;
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, r -> {
            Thread thread = new Thread(r, "testforge-console-timeout");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        this.timer = executor;
    }

    /**
     * Starts {@code jobId} if the catalog declares it, nothing else runs, and — for a
     * job with traffic — the caller confirmed its targets.
     */
    public synchronized Execution start(String jobId, boolean confirmed) {
        ConsoleJobs.Job job = catalog.get().job(jobId).orElse(null);
        if (job == null) {
            audit.record("refused", Map.of("job", String.valueOf(jobId), "reason", "not declared"));
            throw new Refused(404, "no job " + jobId + " is declared in " + properties.jobsFile(), Map.of());
        }
        Optional<Execution> running = executions.values().stream().filter(e -> e.state == State.RUNNING).findFirst();
        if (running.isPresent()) {
            audit.record("refused", Map.of("job", jobId, "reason", "another job is running",
                    "running", running.get().id));
            throw new Refused(409, running.get().job.id() + " is running: one job at a time",
                    Map.of("running", running.get().id));
        }
        if (job.traffic() != ConsoleJobs.Traffic.NONE && !confirmed) {
            audit.record("refused", Map.of("job", jobId, "reason", "traffic not confirmed",
                    "traffic", job.traffic().name(), "targets", job.targets()));
            throw new Refused(428, jobId + " sends " + job.traffic().name().toLowerCase() + " traffic: confirm its targets",
                    Map.of("confirm", true, "traffic", job.traffic().name(), "targets", job.targets()));
        }
        String holder = "job " + jobId;
        if (!busy.acquire(holder)) {
            audit.record("refused", Map.of("job", jobId, "reason", "busy: " + busy.holder()));
            throw new Refused(409, "the console is busy: " + busy.holder(), Map.of());
        }
        Execution execution = new Execution(UUID.randomUUID().toString(), job, clock.instant(),
                new LinkedHashSet<>(runs.get()));
        ProcessBuilder builder = new ProcessBuilder(job.command())
                .directory(properties.resolve(job.workdir()).toFile())
                .redirectErrorStream(true);
        builder.environment().putAll(job.env());
        try {
            execution.process = builder.start();
        } catch (IOException e) {
            execution.state = State.NOT_STARTED;
            execution.detail = "could not start " + job.command().getFirst() + ": " + e.getMessage();
            execution.finishedAt = clock.instant();
            busy.release(holder);
            remember(execution);
            audit.record("start", Map.of("job", jobId, "execution", execution.id, "outcome", "NOT_STARTED",
                    "detail", execution.detail));
            return execution;
        }
        remember(execution);
        audit.record("start", Map.of("job", jobId, "execution", execution.id, "kind", job.kind(),
                "traffic", job.traffic().name(), "targets", job.targets(), "confirmed", confirmed,
                "pid", execution.process.pid()));
        Thread reader = new Thread(() -> read(execution), "testforge-console-job-" + job.id());
        reader.setDaemon(true);
        reader.start();
        execution.timeout = timer.schedule(() -> stop(execution, State.TIMED_OUT, "console (timeout)"),
                job.timeout().toMillis(), TimeUnit.MILLISECONDS);
        execution.process.onExit().thenRun(() -> finished(execution));
        return execution;
    }

    /** Cancels a running execution and every process it started. */
    public Execution cancel(String id) {
        Execution execution = execution(id).orElseThrow(() -> new Refused(404, "no execution " + id, Map.of()));
        if (execution.state != State.RUNNING) {
            return execution;
        }
        stop(execution, State.CANCELLED, "console (cancel)");
        return execution;
    }

    public synchronized List<Execution> executions() {
        List<Execution> list = new ArrayList<>(executions.values());
        java.util.Collections.reverse(list);
        return list;
    }

    public synchronized Optional<Execution> execution(String id) {
        return Optional.ofNullable(executions.get(id));
    }

    @Override
    public void destroy() {
        for (Execution execution : executions()) {
            if (execution.state == State.RUNNING) {
                stop(execution, State.CANCELLED, "console (shutdown)");
            }
        }
        timer.shutdownNow();
    }

    private void remember(Execution execution) {
        executions.put(execution.id, execution);
        while (executions.size() > KEEP_EXECUTIONS) {
            String oldest = executions.keySet().iterator().next();
            if (executions.get(oldest).state == State.RUNNING) {
                break;
            }
            executions.remove(oldest);
        }
    }

    private void read(Execution execution) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(execution.process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                execution.add(line, properties.maxLogLines());
            }
        } catch (IOException e) {
            execution.add("[console] output closed: " + e.getMessage(), properties.maxLogLines());
        }
    }

    private void stop(Execution execution, State state, String by) {
        synchronized (execution) {
            if (execution.state != State.RUNNING) {
                return;
            }
            execution.state = state;
            execution.detail = "stopped by the " + by;
        }
        // recorded before the kill: the finish line the exit triggers comes after it
        audit.record(state == State.TIMED_OUT ? "timeout" : "cancel", Map.of("job", execution.job.id(),
                "execution", execution.id, "by", by));
        kill(execution.process);
    }

    /** Every descendant, then the process: politely, then by force after the grace period. */
    static void kill(Process process) {
        List<ProcessHandle> tree = new ArrayList<>(process.descendants().toList());
        tree.forEach(ProcessHandle::destroy);
        process.destroy();
        tree.add(process.toHandle());
        for (ProcessHandle handle : tree) {
            awaitExit(handle);
            if (handle.isAlive()) {
                handle.descendants().forEach(ProcessHandle::destroyForcibly);
                handle.destroyForcibly();
                awaitExit(handle);
            }
        }
    }

    private static void awaitExit(ProcessHandle handle) {
        try {
            handle.onExit().get(GRACE.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.debug("process {} still alive after {}", handle.pid(), GRACE);
        }
    }

    private void finished(Execution execution) {
        if (execution.timeout != null) {
            execution.timeout.cancel(false);
        }
        busy.release("job " + execution.job.id());
        execution.exitCode = execution.process.exitValue();
        execution.finishedAt = clock.instant();
        List<String> after = new ArrayList<>(runs.get());
        after.removeAll(execution.runsBefore);
        execution.newRuns = List.copyOf(after);
        synchronized (execution) {
            if (execution.state == State.RUNNING) {
                execution.state = execution.exitCode == 0 ? State.SUCCEEDED : State.FAILED;
            }
        }
        audit.record("finish", Map.of("job", execution.job.id(), "execution", execution.id,
                "outcome", execution.state.name(), "exitCode", execution.exitCode,
                "seconds", Duration.between(execution.startedAt, execution.finishedAt).toSeconds(),
                "newRuns", execution.newRuns));
    }

    Path auditFile() {
        return audit.file();
    }
}
