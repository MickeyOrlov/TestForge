package io.testforge.security.audit;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The process {@link TrivyAuditAdapter} starts: it runs the pinned Trivy image once on one prepared
 * artifact and prints a security v1 report on stdout, nothing else. Trivy runs with no network, a
 * read-only root, no capabilities, an unprivileged user and a read-only vulnerability database the
 * application downloaded beforehand: it cannot fetch a database, a check bundle or an image. An image
 * is scanned only if the local Docker daemon already holds it under its digest; the bridge never pulls.
 *
 * <p>Findings are keyed by what Trivy found (advisory and package, misconfiguration check, secret
 * rule) against the single target {@value #TARGET}; file paths, package locations and matched secret
 * text never reach the report. A missing or stale database, an end-of-life distribution, a failed or
 * timed-out scan, or more findings than the report can hold leave the scanner not_measured.
 *
 * <p>Exit codes: 0 a report was printed (a failed scan prints an incomplete one), 2 the job is
 * invalid, 3 anything else.
 */
public final class TrivyAuditBridge {
    static final String TARGET = "artifact";
    static final int MAX_FINDINGS = 5000;
    private static final int MAX_JOB_BYTES = 64 * 1024;
    private static final int MAX_TRIVY_BYTES = 64 * 1024 * 1024;
    private static final List<String> SEVERITIES =
            List.of("critical", "high", "medium", "low", "info");
    private static final String IMAGE_REFERENCE =
            "([a-z0-9.-]+(:[0-9]{1,5})?/)?[a-z0-9._/-]+@sha256:[a-f0-9]{64}";

    /** One external command. Exit -1 means it was stopped at its timeout. */
    interface Commands {
        Result run(List<String> command, long timeoutNanos) throws Exception;
    }

    record Result(int exit, byte[] stdout) {}

    record Job(
            String kind,
            String location,
            String docker,
            String image,
            String version,
            String cacheDir,
            String workDir,
            int maxDatabaseAgeHours,
            List<String> failOn,
            int timeBudgetSeconds) {}

    private TrivyAuditBridge() {}

    public static void main(String[] args) {
        PrintStream report = System.out;
        // Nothing but the report may reach stdout, whatever a library prints.
        System.setOut(System.err);
        int code = run(System.in, report, new ProcessCommands(), Clock.systemUTC());
        report.flush();
        System.exit(code);
    }

    static int run(InputStream in, OutputStream out, Commands commands, Clock clock) {
        Job job;
        try {
            job = job(in.readNBytes(MAX_JOB_BYTES + 1));
        } catch (IllegalArgumentException | JsonProcessingException e) {
            return 2;
        } catch (Exception e) {
            return 3;
        }
        try {
            out.write(
                    mapper().writerWithDefaultPrettyPrinter()
                            .writeValueAsBytes(scan(job, commands, clock)));
            out.flush();
            return 0;
        } catch (Exception e) {
            return 3;
        }
    }

    static Job job(byte[] bytes) throws Exception {
        if (bytes.length > MAX_JOB_BYTES) throw invalid("Trivy job exceeds its bounds");
        JsonNode node = mapper().readTree(bytes);
        Set<String> fields =
                Set.of(
                        "kind",
                        "location",
                        "docker",
                        "image",
                        "version",
                        "cacheDir",
                        "workDir",
                        "maxDatabaseAgeHours",
                        "failOn",
                        "timeBudgetSeconds");
        if (node == null || !node.isObject() || node.size() != fields.size())
            throw invalid("Trivy job has missing or unknown fields");
        node.fieldNames()
                .forEachRemaining(
                        f -> {
                            if (!fields.contains(f)) throw invalid("Trivy job has unknown fields");
                        });
        Job job = mapper().treeToValue(node, Job.class);
        var kind = SecurityAuditProfile.TargetKind.valueOf(String.valueOf(job.kind()));
        if (kind != SecurityAuditProfile.TargetKind.IMAGE
                && kind != SecurityAuditProfile.TargetKind.REPOSITORY)
            throw invalid("Trivy scans images and repositories");
        SecurityAuditTargets.location(kind, job.location());
        for (String path : List.of(job.docker(), job.cacheDir(), job.workDir()))
            SecurityAuditTargets.localPath(path);
        // Bind mounts are written as --mount key=value lists; keep their paths unambiguous.
        var mounted = new ArrayList<>(List.of(job.cacheDir(), job.workDir()));
        if (kind == SecurityAuditProfile.TargetKind.REPOSITORY) mounted.add(job.location());
        if (mounted.stream().anyMatch(p -> p.contains(",") || p.contains("=")))
            throw invalid("Trivy mount paths may not contain ',' or '='");
        if (!Files.isExecutable(Path.of(job.docker())))
            throw invalid("Trivy job needs an executable Docker CLI");
        if (job.image() == null || !job.image().matches(IMAGE_REFERENCE))
            throw invalid("Trivy image must be pinned by digest");
        new SecurityAuditProfile.EnginePolicy(
                SecurityAuditProfile.Engine.TRIVY, true, job.version());
        if (job.failOn() == null
                || job.failOn().size() > SEVERITIES.size()
                || !SEVERITIES.containsAll(job.failOn()))
            throw invalid("Trivy failOn must list severities");
        if (job.maxDatabaseAgeHours() < 1
                || job.maxDatabaseAgeHours() > 24 * 30
                || job.timeBudgetSeconds() < 1
                || job.timeBudgetSeconds() > 3600)
            throw invalid("Trivy job budgets exceed their bounds");
        return job;
    }

    private static ObjectNode scan(Job job, Commands commands, Clock clock) throws Exception {
        boolean image = job.kind().equals("IMAGE");
        List<String> rows =
                image ? List.of("vuln", "secret") : List.of("vuln", "misconfig", "secret");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(job.timeBudgetSeconds());
        String databaseProblem =
                database(Path.of(job.cacheDir()), job.maxDatabaseAgeHours(), clock);
        var scanners = new ArrayList<>(rows);
        if (databaseProblem != null) scanners.remove("vuln");
        if (image) {
            // Present locally under this digest, or not scanned: the bridge never pulls.
            Result inspect =
                    commands.run(
                            List.of(
                                    job.docker(),
                                    "image",
                                    "inspect",
                                    "--format",
                                    "{{.Id}}",
                                    job.location()),
                            remaining(deadline));
            if (inspect.exit() != 0)
                return failed(
                        rows, "image is not present locally under its digest; it is never pulled");
            Result save =
                    commands.run(
                            List.of(
                                    job.docker(),
                                    "save",
                                    "-o",
                                    Path.of(job.workDir(), "image.tar").toString(),
                                    job.location()),
                            remaining(deadline));
            if (save.exit() != 0) return failed(rows, "image could not be exported for scanning");
        }
        String name = "testforge-trivy-" + UUID.randomUUID();
        var command =
                new ArrayList<>(
                        List.of(
                                job.docker(),
                                "run",
                                "--rm",
                                "--name",
                                name,
                                "--pull",
                                "never",
                                "--network",
                                "none",
                                "--read-only",
                                "--tmpfs",
                                "/tmp",
                                "--cap-drop",
                                "ALL",
                                "--security-opt",
                                "no-new-privileges",
                                "--user",
                                "65534:65534",
                                "--mount",
                                "type=bind,source=" + job.cacheDir() + ",target=/cache,readonly",
                                "--mount",
                                "type=bind,source="
                                        + (image ? job.workDir() : job.location())
                                        + ",target=/scan,readonly",
                                job.image(),
                                "--cache-dir",
                                "/cache",
                                image ? "image" : "fs",
                                "--skip-db-update",
                                "--skip-java-db-update",
                                "--skip-check-update",
                                "--skip-version-check",
                                "--disable-telemetry",
                                "--offline-scan",
                                "--cache-backend",
                                "memory",
                                "--scanners",
                                String.join(",", scanners),
                                "--format",
                                "json",
                                "--quiet"));
        command.addAll(image ? List.of("--input", "/scan/image.tar") : List.of("/scan"));
        Result scan;
        try {
            scan = commands.run(command, remaining(deadline));
        } finally {
            // A stopped docker CLI does not stop its container.
            commands.run(List.of(job.docker(), "rm", "-f", name), TimeUnit.SECONDS.toNanos(30));
        }
        if (scan.exit() == -1) return failed(rows, "Trivy did not finish within its time budget");
        if (scan.exit() != 0) return failed(rows, "Trivy exited with a failure");
        JsonNode trivy;
        try {
            trivy = trivyMapper().readTree(scan.stdout());
        } catch (Exception e) {
            return failed(rows, "Trivy output is not a readable JSON report");
        }
        if (trivy == null
                || trivy.path("SchemaVersion").asInt() != 2
                || !job.version().equals(trivy.path("Trivy").path("Version").asText()))
            return failed(rows, "Trivy report schema or engine version does not match the pin");
        return normalize(trivy, rows, databaseProblem, Set.copyOf(job.failOn()));
    }

    /** Null when the database is present and young enough; else why vulnerabilities are unmeasured. */
    static String database(Path cache, int maxAgeHours, Clock clock) {
        try {
            if (!Files.isRegularFile(cache.resolve("db").resolve("trivy.db")))
                return "vulnerability database is missing";
            JsonNode metadata =
                    mapper().readTree(
                                    Files.readAllBytes(
                                            cache.resolve("db").resolve("metadata.json")));
            Instant updated = Instant.parse(metadata.path("UpdatedAt").asText());
            if (Duration.between(updated, clock.instant()).toHours() >= maxAgeHours)
                return "vulnerability database is older than the configured limit";
            return null;
        } catch (Exception e) {
            return "vulnerability database is missing";
        }
    }

    static ObjectNode normalize(
            JsonNode trivy, List<String> rows, String databaseProblem, Set<String> failOn) {
        var findings = new TreeMap<String, ObjectNode>();
        boolean packages = false, configs = false;
        for (JsonNode result : trivy.path("Results")) {
            String type = result.path("Class").asText();
            packages |= type.equals("os-pkgs") || type.equals("lang-pkgs");
            configs |= type.equals("config");
            for (JsonNode v : result.path("Vulnerabilities"))
                add(
                        findings,
                        "trivy-"
                                + v.path("VulnerabilityID").asText()
                                + "-"
                                + v.path("PkgName").asText(),
                        v.path("Severity").asText(),
                        cwe(v.path("CweIDs")),
                        "vulnerable package "
                                + v.path("PkgName").asText()
                                + " "
                                + v.path("InstalledVersion").asText());
            for (JsonNode m : result.path("Misconfigurations"))
                if (m.path("Status").asText().equals("FAIL"))
                    add(
                            findings,
                            "trivy-config-" + m.path("ID").asText(),
                            m.path("Severity").asText(),
                            null,
                            "misconfiguration " + m.path("ID").asText());
            for (JsonNode s : result.path("Secrets"))
                // The matched text stays out: Trivy masks it, and the report never carries it.
                add(
                        findings,
                        "trivy-secret-" + s.path("RuleID").asText(),
                        s.path("Severity").asText(),
                        "CWE-798",
                        "secret rule " + s.path("RuleID").asText());
        }
        var ordered = new ArrayList<>(findings.values());
        ordered.sort(
                Comparator.comparingInt(
                                (ObjectNode f) -> SEVERITIES.indexOf(f.path("severity").asText()))
                        .thenComparing(f -> f.path("check").asText()));
        boolean truncated = ordered.size() > MAX_FINDINGS;
        if (truncated) ordered = new ArrayList<>(ordered.subList(0, MAX_FINDINGS));
        boolean eosl = trivy.path("Metadata").path("OS").path("EOSL").asBoolean(false);
        var coverage = new LinkedHashMap<String, String>();
        for (String row : rows) {
            String reason =
                    switch (row) {
                        case "vuln" ->
                                databaseProblem != null
                                        ? databaseProblem
                                        : eosl
                                                ? "the distribution is end of life; its advisories"
                                                        + " are no longer complete"
                                                : packages ? null : "";
                        case "misconfig" -> configs ? null : "";
                        default -> null;
                    };
            if (truncated && reason == null) reason = "more findings than the report can hold";
            coverage.put(row, reason);
        }
        return report(ordered, coverage, failOn);
    }

    private static void add(
            Map<String, ObjectNode> findings,
            String rawCheck,
            String severity,
            String owasp,
            String evidence) {
        String check = check(rawCheck);
        String level =
                switch (severity) {
                    case "CRITICAL" -> "critical";
                    case "HIGH" -> "high";
                    case "MEDIUM" -> "medium";
                    case "LOW" -> "low";
                    default -> "info";
                };
        ObjectNode existing = findings.get(check);
        // The same advisory in one package found twice (two lockfiles) is one finding, worst kept.
        if (existing != null
                && SEVERITIES.indexOf(existing.path("severity").asText())
                        <= SEVERITIES.indexOf(level)) return;
        ObjectNode finding = mapper().createObjectNode();
        finding.put("id", check + " " + TARGET)
                .put("check", check)
                .put("severity", level)
                .put("target", TARGET)
                .put("evidence", evidence.length() > 512 ? evidence.substring(0, 512) : evidence)
                .put("owasp", owasp)
                .put("status", "new")
                .putNull("reason");
        findings.put(check, finding);
    }

    /** Lower-case, dash-separated, at most 96 characters; a long name keeps a hash of the original. */
    static String check(String raw) {
        String check =
                raw.toLowerCase(Locale.ROOT)
                        .replaceAll("[^a-z0-9]+", "-")
                        .replaceAll("^-+|-+$", "");
        if (check.length() <= 96) return check;
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(raw.getBytes(StandardCharsets.UTF_8));
            return check.substring(0, 87).replaceAll("-+$", "")
                    + "-"
                    + HexFormat.of().formatHex(digest, 0, 4);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String cwe(JsonNode ids) {
        for (JsonNode id : ids) if (id.asText().matches("CWE-[0-9]{1,6}")) return id.asText();
        return null;
    }

    private static ObjectNode failed(List<String> rows, String reason) {
        var coverage = new LinkedHashMap<String, String>();
        rows.forEach(r -> coverage.put(r, reason));
        return report(List.of(), coverage, Set.of());
    }

    /** Coverage values: null measured, empty not_applicable, otherwise the not_measured reason. */
    private static ObjectNode report(
            List<ObjectNode> findings, Map<String, String> coverage, Set<String> failOn) {
        ObjectNode report = mapper().createObjectNode();
        boolean measured = coverage.values().stream().anyMatch(r -> r == null);
        boolean complete =
                measured && coverage.values().stream().allMatch(r -> r == null || r.isEmpty());
        boolean healthy =
                complete
                        && findings.stream()
                                .noneMatch(
                                        f ->
                                                failOn.contains(f.path("severity").asText())
                                                        || f.path("check")
                                                                .asText()
                                                                .startsWith("trivy-secret-"));
        report.put("formatVersion", 1)
                .put("enabled", true)
                .put("measured", measured)
                .put("complete", complete)
                .put("healthy", healthy);
        report.putArray("findings").addAll(findings);
        var rows = report.putArray("coverage");
        coverage.forEach(
                (scanner, reason) -> {
                    ObjectNode row =
                            rows.addObject()
                                    .put("check", "trivy-" + scanner)
                                    .put("target", TARGET);
                    row.putNull("role");
                    row.put(
                            "status",
                            reason == null
                                    ? "measured"
                                    : reason.isEmpty() ? "not_applicable" : "not_measured");
                    if (reason == null) row.putNull("reason");
                    else
                        row.put(
                                "reason",
                                reason.isEmpty() ? "nothing of this kind was found to scan" : reason);
                });
        ObjectNode counts = report.putObject("newCounts");
        SEVERITIES.forEach(
                s ->
                        counts.put(
                                s,
                                findings.stream()
                                        .filter(f -> f.path("severity").asText().equals(s))
                                        .count()));
        return report;
    }

    private static long remaining(long deadline) {
        return Math.max(1, deadline - System.nanoTime());
    }

    private static ObjectMapper mapper() {
        return new ObjectMapper(
                        JsonFactory.builder()
                                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                                .streamReadConstraints(
                                        StreamReadConstraints.builder().maxNestingDepth(16).build())
                                .build())
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);
    }

    private static ObjectMapper trivyMapper() {
        return new ObjectMapper(
                JsonFactory.builder()
                        .streamReadConstraints(
                                StreamReadConstraints.builder()
                                        .maxNestingDepth(64)
                                        .maxStringLength(MAX_TRIVY_BYTES)
                                        .build())
                        .build());
    }

    private static IllegalArgumentException invalid(String message) {
        return SecurityAuditProfile.invalid(message);
    }

    /** Real processes: stderr discarded, stdout bounded, stopped forcibly at the timeout. */
    static final class ProcessCommands implements Commands {
        @Override
        public Result run(List<String> command, long timeoutNanos) throws Exception {
            Process process =
                    new ProcessBuilder(command)
                            .redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile()))
                            .redirectError(ProcessBuilder.Redirect.DISCARD)
                            .start();
            var stdout = new ByteArrayOutputStream();
            var overflow = new AtomicBoolean();
            Thread reader =
                    Thread.ofVirtual()
                            .start(
                                    () -> {
                                        try (InputStream in = process.getInputStream()) {
                                            byte[] buffer = new byte[65536];
                                            for (int n; (n = in.read(buffer)) != -1; ) {
                                                if (stdout.size() + n > MAX_TRIVY_BYTES) {
                                                    overflow.set(true);
                                                    process.destroyForcibly();
                                                    return;
                                                }
                                                stdout.write(buffer, 0, n);
                                            }
                                        } catch (Exception ignored) {
                                            // the exit code tells what happened
                                        }
                                    });
            if (!process.waitFor(timeoutNanos, TimeUnit.NANOSECONDS)) {
                process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
                reader.join(Duration.ofSeconds(10));
                return new Result(-1, new byte[0]);
            }
            reader.join(Duration.ofSeconds(10));
            return new Result(overflow.get() ? 1 : process.exitValue(), stdout.toByteArray());
        }
    }
}
