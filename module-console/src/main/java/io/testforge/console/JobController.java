package io.testforge.console;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Jobs: the declared catalog, starting one, its live log, cancelling it.
 * The two {@code POST}s are the only requests that change anything; the
 * guard lets them through only with the session token from the same origin.
 */
@RestController
@RequestMapping("/api")
public class JobController {

    private final ConsoleProperties properties;
    private final JobRunner runner;
    private final String token;

    public JobController(ConsoleProperties properties, JobRunner runner, String token) {
        this.properties = properties;
        this.runner = runner;
        this.token = token;
    }

    /** The token a state-changing request carries; readable only by a same-origin page. */
    @GetMapping("/session")
    public Map<String, Object> session() {
        return Map.of("token", token);
    }

    @GetMapping("/jobs")
    public Map<String, Object> jobs() {
        ConsoleJobs.Catalog catalog = ConsoleJobs.read(properties);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("file", catalog.file());
        out.put("present", catalog.present());
        out.put("problems", catalog.problems());
        out.put("jobs", catalog.jobs().stream().map(JobController::job).toList());
        out.put("executions", runner.executions().stream().map(JobController::execution).toList());
        return out;
    }

    @PostMapping("/jobs/{job}/start")
    public Map<String, Object> start(@PathVariable("job") String job,
                                     @RequestBody(required = false) Map<String, Object> body) {
        boolean confirmed = body != null && Boolean.TRUE.equals(body.get("confirmTraffic"));
        return execution(runner.start(job, confirmed));
    }

    @GetMapping("/executions/{id}")
    public ResponseEntity<Map<String, Object>> execution(@PathVariable("id") String id,
                                                         @RequestParam(name = "after", defaultValue = "0") long after) {
        return runner.execution(id).map(e -> {
            Map<String, Object> out = execution(e);
            out.putAll(e.log(after));
            return ResponseEntity.ok(out);
        }).orElseGet(() -> ResponseEntity.status(404).body(Map.of("error", "no execution " + id)));
    }

    @PostMapping("/executions/{id}/cancel")
    public Map<String, Object> cancel(@PathVariable("id") String id) {
        return execution(runner.cancel(id));
    }

    @ExceptionHandler(JobRunner.Refused.class)
    public ResponseEntity<Map<String, Object>> refused(JobRunner.Refused e) {
        return ResponseEntity.status(e.status()).contentType(MediaType.APPLICATION_JSON).body(e.body());
    }

    static Map<String, Object> job(ConsoleJobs.Job job) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", job.id());
        out.put("title", job.title());
        out.put("kind", job.kind());
        out.put("command", job.command());
        out.put("environment", job.environment());
        out.put("traffic", job.traffic().name());
        out.put("targets", job.targets());
        out.put("timeout", job.timeout().toString());
        out.put("workdir", job.workdir());
        out.put("env", List.copyOf(job.env().keySet()));
        out.put("description", job.description());
        return out;
    }

    static Map<String, Object> execution(JobRunner.Execution e) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", e.id());
        out.put("job", e.job().id());
        out.put("title", e.job().title());
        out.put("traffic", e.job().traffic().name());
        out.put("state", e.state().name());
        out.put("startedAt", e.startedAt().toString());
        out.put("finishedAt", e.finishedAt() == null ? null : e.finishedAt().toString());
        out.put("seconds", Duration.between(e.startedAt(), e.finishedAt() == null ? java.time.Instant.now()
                : e.finishedAt()).toSeconds());
        out.put("exitCode", e.exitCode());
        out.put("detail", e.detail());
        out.put("newRuns", e.newRuns());
        return out;
    }
}
