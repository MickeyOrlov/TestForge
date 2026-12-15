package io.testforge.quality;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.testforge.artifact.ArtifactSink;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Judges a finished run: reads its JUnit XML and run index, scores the
 * dimensions, writes {@code quality.md} / {@code quality.json} and registers
 * them in the current run's index.
 *
 * <pre>{@code
 * @Test
 * void theBuildIsAcceptable() {
 *     qualityRunner.assertAcceptable();
 * }
 * }</pre>
 *
 * Run it in a CI step after the test jobs, with their results in place.
 */
public class QualityRunner {

    static final String SOURCE = "module-quality";
    /** Runs without a FAIL, this one included, before the report suggests promoting the baseline. */
    static final int STEADY_RUNS = 5;
    private static final List<String> REVISION_VARIABLES = List.of("GITHUB_SHA", "CI_COMMIT_SHA", "GIT_COMMIT");
    private static final List<String> BRANCH_VARIABLES = List.of("GITHUB_REF_NAME", "CI_COMMIT_REF_NAME",
            "GIT_BRANCH", "BRANCH_NAME");
    private static final List<String> JOB_VARIABLES = List.of("GITHUB_RUN_ID", "CI_JOB_ID", "BUILD_NUMBER");

    /**
     * {@code "; owner <name>,"} in an accepted entry's reason — the form module-console writes
     * ({@code "ORD-12 sandbox; owner team-orders, until 2027-01-31"}): who carries the risk. Only that
     * form: "owner" in other prose ("the owner approved") leaves the component's owner.
     */
    static final java.util.regex.Pattern ACCEPTED_OWNER = java.util.regex.Pattern.compile(
            "(?:^|;)\\s*owner\\s+([A-Za-z0-9@][A-Za-z0-9._@/-]{0,63})\\s*(?:,|$)");

    private final QualityProperties properties;
    private final ObjectMapper mapper;
    private final ArtifactSink sink;
    private final java.time.Clock clock;
    private final java.util.function.UnaryOperator<String> environment;

    public QualityRunner(QualityProperties properties, ObjectMapper mapper, ArtifactSink sink) {
        this(properties, mapper, sink, java.time.Clock.systemUTC());
    }

    /** @param clock today's date, for accepted entries that expire */
    QualityRunner(QualityProperties properties, ObjectMapper mapper, ArtifactSink sink, java.time.Clock clock) {
        this(properties, mapper, sink, clock, System::getenv);
    }

    /** @param environment the CI's variables (revision, branch, job) by name; {@code System::getenv} outside tests */
    QualityRunner(QualityProperties properties, ObjectMapper mapper, ArtifactSink sink, java.time.Clock clock,
                  java.util.function.UnaryOperator<String> environment) {
        this.properties = properties;
        this.mapper = mapper;
        this.sink = sink == null ? ArtifactSink.NO_OP : sink;
        this.clock = clock;
        this.environment = environment;
    }

    /** Assesses and writes the report; never fails on a bad product, only on unreadable inputs. */
    public QualityReport run() {
        return run(tests());
    }

    private JunitResults.Read tests() {
        return JunitResults.read(properties.junitResults().stream().map(Path::of).toList(),
                properties.resultsNotBefore());
    }

    private QualityReport run(JunitResults.Read read) {
        return run(read, true);
    }

    /** @param record add this run to the history; false for a proposal, which leaves the history as it was */
    private QualityReport run(JunitResults.Read read, boolean record) {
        List<JunitResults.TestCase> tests = read.tests();
        Path artifacts = Path.of(properties.artifactsRoot());
        RunIndex index = RunIndex.find(artifacts, properties.runId(), mapper).orElse(null);
        Path baselineFile = Path.of(properties.baselineFile());
        QualityBaseline baseline = QualityBaseline.read(baselineFile, mapper).orElse(null);
        List<String> inputs = new ArrayList<>(properties.junitResults());
        read.stale().forEach(file -> inputs.add(file + " (dropped: older than " + properties.resultsNotBefore() + ")"));
        inputs.add(index == null ? properties.artifactsRoot() + " (no run index)" : index.manifest().toString());
        inputs.add(baseline == null ? baselineFile + " (no baseline: every issue is new)" : baselineFile.toString());
        String runId = index == null ? null : index.runId();
        QualityProperties.HistoryProperties historyProperties = properties.history();
        String revision = revision();
        QualityHistory history = historyProperties.enabled()
                ? QualityHistory.read(Path.of(historyProperties.dir()), runId, historyProperties.window(), mapper)
                : QualityHistory.empty();
        if (historyProperties.enabled()) {
            inputs.add(historyProperties.dir() + " (history: " + history.entries().size() + " earlier runs"
                    + (revision == null ? ", revision unknown" : ", revision " + revision)
                    + (history.skipped().isEmpty() ? "" : ", skipped " + String.join(", ", history.skipped())) + ")");
        }
        QualityReport assessed = QualityAssessor.assess(runId, tests, index, baseline, inputs, properties, mapper,
                history, revision);
        java.time.LocalDate today = java.time.LocalDate.now(clock);
        Map<String, String> fingerprints = new java.util.HashMap<>();
        tests.stream().filter(t -> t.outcome() == JunitResults.Outcome.FAILED && t.fingerprint() != null)
                .forEach(t -> fingerprints.put(t.id(), t.fingerprint()));
        QualityReport compared = assessed.withDimensions(baseline == null ? null : baseline.runId(),
                assessed.dimensions().stream()
                        .map(d -> d.withDelta(QualityBaseline.compare(d, baseline, properties.accepted(),
                                properties.acceptedUntil(), today,
                                QualityDimension.FUNCTIONAL.equals(d.name()) ? fingerprints : Map.of())))
                        .toList());
        List<String> notes = new ArrayList<>(acceptedNotes(compared, today, fingerprints));
        notes.addAll(HistoryDimensions.baselineNotes(compared, history, baseline != null, STEADY_RUNS));
        breaches(compared).stream().filter(b -> dryRun(b.dimension()))
                .forEach(b -> notes.add("dry run — the gate would fail on " + b.note()));
        compared = compared.withNotes(notes).withLabels(labels(revision))
                .withComponents(QualityComponents.assign(compared.dimensions(), properties.components(),
                        properties.codeowners() == null ? null : CodeOwners.read(Path.of(properties.codeowners()))));
        compared = compared.withGate(gate(compared));
        QualityReport report = QualityReportWriter.write(Path.of(properties.outputDir()), compared, mapper,
                properties.metrics().runIds());
        if (historyProperties.enabled() && record) {
            QualityHistory.record(Path.of(historyProperties.dir()),
                    QualityHistory.of(report, tests, revision, Instant.now(), latencies(index), capacity(index)),
                    historyProperties.keep(), mapper);
        }
        Map<String, String> metadata = Map.of("overall", report.overall().name());
        sink.registerFile(SOURCE, "quality", QualityReportWriter.MARKDOWN, Path.of(report.reportMarkdown()),
                "text/markdown", metadata);
        sink.registerFile(SOURCE, "quality", QualityReportWriter.JSON, Path.of(report.reportJson()),
                "application/json", metadata);
        Path output = Path.of(report.reportJson()).getParent();
        sink.registerFile(SOURCE, "quality", QualityReportWriter.SUMMARY, output.resolve(QualityReportWriter.SUMMARY),
                "text/markdown", metadata);
        sink.registerFile(SOURCE, "quality", QualityReportWriter.METRICS, output.resolve(QualityReportWriter.METRICS),
                "application/openmetrics-text", metadata);
        return report;
    }

    /**
     * Accepted entries that stopped letting their issue through (expired) or no longer match an
     * issue of this run — candidates to delete from {@code forge.quality.accepted}.
     */
    private List<String> acceptedNotes(QualityReport report, java.time.LocalDate today,
                                       Map<String, String> fingerprints) {
        java.util.Set<String> present = new java.util.HashSet<>();
        report.dimensions().forEach(d -> d.issues().forEach(issue -> present.add(d.name() + " " + issue)));
        List<String> notes = new ArrayList<>();
        for (String entry : properties.accepted()) {
            String key = QualityBaseline.acceptedKey(entry);
            String pinned = QualityBaseline.acceptedFingerprint(entry);
            java.time.LocalDate until = properties.acceptedUntil().get(entry);
            String failedWith = key.startsWith(QualityDimension.FUNCTIONAL + " ")
                    ? fingerprints.get(key.substring(QualityDimension.FUNCTIONAL.length() + 1)) : null;
            if (QualityBaseline.expired(until, today) && present.contains(key)) {
                notes.add("accepted until " + until + ", expired — counted as new: " + key);
            } else if (pinned != null && present.contains(key) && !pinned.equals(failedWith)) {
                notes.add("accepted for fingerprint " + pinned + ", failed "
                        + (failedWith == null ? "without one" : "with " + failedWith) + " — counted as new: " + key);
            } else if (!present.contains(key)) {
                notes.add("accepted but not seen in this run — delete it once that holds: " + key);
            }
        }
        return notes;
    }

    /** Revision, branch and CI job from the CI's own variables, then {@code run-labels} on top. */
    private Map<String, String> labels(String revision) {
        Map<String, String> labels = new java.util.TreeMap<>();
        if (revision != null) {
            labels.put("revision", revision);
        }
        firstSet(BRANCH_VARIABLES).ifPresent(branch -> labels.put("branch", branch));
        firstSet(JOB_VARIABLES).ifPresent(job -> labels.put("job", job));
        labels.putAll(properties.runLabels());
        return labels;
    }

    private java.util.Optional<String> firstSet(List<String> variables) {
        return variables.stream().map(environment).filter(v -> v != null && !v.isBlank()).findFirst();
    }

    /** A history entry keeps no latency it cannot read; a report of an unknown layout is just left out. */
    private java.util.Map<String, Long> latencies(RunIndex index) {
        try {
            return ModuleDimensions.latencies(index, mapper);
        } catch (RuntimeException e) {
            return java.util.Map.of();
        }
    }

    /** Nor a capacity it cannot read: the load dimension already says why. */
    private java.util.Map<String, QualityHistory.Capacity> capacity(RunIndex index) {
        try {
            return ModuleDimensions.capacity(ModuleDimensions.loadRuns(index, mapper, properties.load().reports(),
                    properties.resultsNotBefore()).runs());
        } catch (RuntimeException e) {
            return java.util.Map.of();
        }
    }

    /** The commit this run tested: configured, or what the CI exposes; {@code null} when neither says. */
    private String revision() {
        if (properties.history().revision() != null) {
            return properties.history().revision();
        }
        return firstSet(REVISION_VARIABLES).orElse(null);
    }

    /**
     * Whether this build can ship: {@link #run()}, then absolute rules from {@code forge.quality.release}
     * instead of the baseline comparison — an issue the baseline already knew still counts, a required
     * dimension that was not measured makes the verdict UNKNOWN, and accepted issues are listed as the
     * risks the release carries, with owner, reason and expiry. Writes {@code release.md} and
     * {@code release.json} beside the quality report; never fails, the verdict says it.
     */
    public ReleaseReport release() {
        QualityReport report = run();
        QualityProperties.ReleaseProperties release = properties.release();
        java.time.LocalDate today = java.time.LocalDate.now(clock);
        java.util.Set<String> blocking = new java.util.LinkedHashSet<>(release.required());
        blocking.addAll(properties.failOn());
        blocking.addAll(release.limits().keySet());
        List<String> blockers = new ArrayList<>();
        List<String> unmeasured = new ArrayList<>();
        List<ReleaseReport.Dimension> dimensions = new ArrayList<>();
        if (report.overall() == QualityStatus.NOT_MEASURED) {
            unmeasured.add("nothing measured");
        }
        // the delta files an issue the baseline knew under "known" even when it is accepted too: for the
        // release an issue is covered by any live acceptance (a pinned one that failed otherwise is new)
        java.util.Set<String> liveAccepted = new java.util.HashSet<>();
        for (String entry : properties.accepted()) {
            if (!QualityBaseline.expired(properties.acceptedUntil().get(entry), today)) {
                liveAccepted.add(QualityBaseline.acceptedKey(entry));
            }
        }
        for (QualityDimension dimension : report.dimensions()) {
            String name = dimension.name();
            String role = release.required().contains(name) ? "required"
                    : blocking.contains(name) ? "blocking" : "report only";
            List<String> accepted = dimension.delta() == null ? List.of() : dimension.delta().acceptedIssues();
            List<String> known = dimension.delta() == null ? List.of() : dimension.delta().knownIssues();
            List<String> open = dimension.issues().stream().filter(issue -> !accepted.contains(issue)
                    && !(known.contains(issue) && liveAccepted.contains(name + " " + issue))).toList();
            dimensions.add(new ReleaseReport.Dimension(name, dimension.status(), dimension.score(), role, open.size()));
            if (dimension.status() == QualityStatus.NOT_MEASURED) {
                if (release.required().contains(name)) {
                    unmeasured.add(name + " (" + dimension.facts().getFirst() + ")");
                }
                continue;
            }
            if (!blocking.contains(name)) {
                continue;
            }
            // a FAIL whose every issue is accepted ships as a risk; a FAIL without issue keys (a rate) cannot
            if (dimension.status() == QualityStatus.FAIL && (dimension.issues().isEmpty() || !open.isEmpty())) {
                blockers.add(name + " FAIL (" + (open.isEmpty() ? dimension.facts().getFirst()
                        : open.size() + " open: " + String.join(", ", open.subList(0, Math.min(3, open.size())))
                        + (open.size() > 3 ? ", …" : "")) + ")");
            }
            QualityProperties.ReleaseLimit limit = release.limits().get(name);
            if (limit != null && limit.maxIssues() != null && open.size() > limit.maxIssues()) {
                blockers.add(name + " (" + open.size() + " open issues, the release allows " + limit.maxIssues() + ")");
            }
            if (limit != null && limit.minScore() != null && dimension.score() < limit.minScore()) {
                blockers.add(name + " (score " + dimension.score() + " below the release minimum "
                        + limit.minScore() + ")");
            }
        }
        List<ReleaseReport.Risk> risks = new ArrayList<>();
        for (String entry : properties.accepted()) {
            String key = QualityBaseline.acceptedKey(entry);
            QualityDimension dimension = report.dimensions().stream()
                    .filter(d -> key.startsWith(d.name() + " ")).findFirst().orElse(null);
            if (dimension == null || !dimension.issues().contains(key.substring(dimension.name().length() + 1))) {
                continue;
            }
            java.time.LocalDate until = properties.acceptedUntil().get(entry);
            // the acceptance names its owner ("…; owner team-orders, until …"); else the component's
            java.util.regex.Matcher named = ACCEPTED_OWNER.matcher(
                    java.util.Objects.requireNonNullElse(properties.acceptedReasons().get(entry), ""));
            String owner = named.find() ? named.group(1) : report.components().stream()
                    .filter(c -> c.issues().contains(key))
                    .map(c -> c.owner() == null ? c.name() : c.owner()).findFirst().orElse(null);
            risks.add(new ReleaseReport.Risk(dimension.name(), key.substring(dimension.name().length() + 1),
                    owner, properties.acceptedReasons().get(entry), until == null ? null : until.toString(),
                    QualityBaseline.expired(until, today)));
        }
        ReleaseReport.Verdict verdict = !blockers.isEmpty() ? ReleaseReport.Verdict.NOT_READY
                : !unmeasured.isEmpty() ? ReleaseReport.Verdict.UNKNOWN : ReleaseReport.Verdict.READY;
        return ReleaseReportWriter.write(Path.of(properties.outputDir()), new ReleaseReport(report.runId(), verdict,
                blockers, unmeasured, dimensions, risks, null, null), mapper);
    }

    /**
     * Promotes this run to the baseline the next runs are compared with —
     * always an explicit call in a reviewed change, never a side effect of
     * the check.
     */
    public QualityReport writeBaseline() {
        return writeBaseline(Path.of(properties.baselineFile()), true);
    }

    /**
     * The baseline {@link #writeBaseline()} would write, written to {@code to} instead, from the same
     * inputs — the history and the current baseline included — without adding this run to the history:
     * what a reviewer sees before the baseline is promoted. The reports go to {@code output-dir} as usual.
     */
    public QualityReport proposeBaseline(Path to) {
        return writeBaseline(to, false);
    }

    private QualityReport writeBaseline(Path to, boolean record) {
        JunitResults.Read read = tests();
        QualityReport report = run(read, record);
        // a run that measured nothing, or not what is required, would replace the accepted baseline with blanks
        if (report.overall() == QualityStatus.NOT_MEASURED) {
            throw new QualityException("Nothing was measured: the baseline " + properties.baselineFile()
                    + " is unchanged. See " + report.reportMarkdown());
        }
        List<String> missing = report.dimensions().stream()
                .filter(d -> d.status() == QualityStatus.NOT_MEASURED && properties.required().contains(d.name()))
                .map(QualityDimension::name).toList();
        if (!missing.isEmpty()) {
            throw new QualityException("Required dimensions not measured (" + String.join(", ", missing)
                    + "): the baseline " + properties.baselineFile() + " is unchanged. See " + report.reportMarkdown());
        }
        QualityBaseline.of(report, read.tests()).write(to, mapper);
        return report;
    }

    /**
     * {@link #run()}, then fails when a {@code fail-on} dimension FAILed with
     * an issue that is new — not in the baseline, not accepted — or nothing
     * could be measured. A dimension whose {@code gate} entry is a dry run never fails it: the
     * report notes what would have. Fails closed while
     * {@code forge.quality.enabled} is false: a gate job that forgot it is
     * told, not silently green.
     */
    public QualityReport assertAcceptable() {
        if (!properties.enabled()) {
            throw new QualityException("The quality gate is disabled: set forge.quality.enabled=true in the job "
                    + "that runs it (run() reports without the gate)");
        }
        QualityReport report = run();
        if (report.overall() == QualityStatus.NOT_MEASURED) {
            throw new QualityException("Nothing to assess: no executed tests in " + properties.junitResults()
                    + " and no run index under " + properties.artifactsRoot() + ". See " + report.reportMarkdown());
        }
        List<Breach> enforced = breaches(report).stream().filter(b -> !dryRun(b.dimension())).toList();
        List<String> missing = reasons(enforced, Breach.Kind.REQUIRED);
        if (!missing.isEmpty()) {
            throw new QualityException("Required dimensions not measured: " + String.join("; ", missing)
                    + ". See " + report.reportMarkdown());
        }
        if (!reasons(enforced, Breach.Kind.SECURITY_INCOMPLETE).isEmpty()) {
            throw new QualityException("Security measurement incomplete: the security gate needs complete coverage. "
                    + "See " + report.reportMarkdown());
        }
        List<String> failed = reasons(enforced, Breach.Kind.FAILED);
        if (!failed.isEmpty()) {
            throw new QualityException("Quality gate failed on " + String.join("; ", failed) + ". See "
                    + report.reportMarkdown());
        }
        return report;
    }

    /** The verdict {@link #assertAcceptable()} reaches on {@code report}, written into it. */
    private QualityReport.Gate gate(QualityReport report) {
        List<Breach> breaches = breaches(report);
        List<String> failures = new ArrayList<>();
        if (report.overall() == QualityStatus.NOT_MEASURED) {
            failures.add("nothing measured");
        }
        breaches.stream().filter(b -> !dryRun(b.dimension())).forEach(b -> failures.add(b.note()));
        return new QualityReport.Gate(failures.isEmpty() ? QualityStatus.PASS : QualityStatus.FAIL, failures,
                breaches.stream().filter(b -> dryRun(b.dimension())).map(Breach::note).toList(), roles(report));
    }

    /**
     * One reason the gate fails, and the dimension it belongs to: a {@code required} dimension not
     * measured, an incomplete security run under {@code fail-on}, or a FAIL / limit breach.
     */
    private record Breach(String dimension, Kind kind, String reason) {

        enum Kind { REQUIRED, SECURITY_INCOMPLETE, FAILED }

        String note() {
            return switch (kind) {
                case REQUIRED -> reason + ", required but not measured";
                case SECURITY_INCOMPLETE -> reason + ": measurement incomplete";
                case FAILED -> reason;
            };
        }
    }

    private static List<String> reasons(List<Breach> breaches, Breach.Kind kind) {
        return breaches.stream().filter(b -> b.kind() == kind).map(Breach::reason).toList();
    }

    private boolean dryRun(String dimension) {
        QualityProperties.GateProperties gate = properties.gate().get(dimension);
        return gate != null && gate.dryRun();
    }

    /** Everything the gate fails on, dry run or not — except a run where nothing was measured at all. */
    private List<Breach> breaches(QualityReport report) {
        List<Breach> breaches = new ArrayList<>();
        report.dimensions().stream()
                .filter(d -> d.status() == QualityStatus.NOT_MEASURED && properties.required().contains(d.name()))
                .forEach(d -> breaches.add(new Breach(d.name(), Breach.Kind.REQUIRED,
                        d.name() + " (" + d.facts().getFirst() + ")")));
        // an incomplete security run never passes a gate that asked for security, baseline or not
        boolean securityIncomplete = report.dimension(QualityDimension.SECURITY)
                .filter(d -> d.issues().contains(ModuleDimensions.SECURITY_INCOMPLETE)).isPresent();
        if (properties.failOn().contains(QualityDimension.SECURITY) && securityIncomplete) {
            breaches.add(new Breach(QualityDimension.SECURITY, Breach.Kind.SECURITY_INCOMPLETE,
                    QualityDimension.SECURITY));
        }
        // too few executed tests is not a failure anyone can accept or budget for: it fails on its own
        report.dimension(QualityDimension.FUNCTIONAL)
                .filter(d -> properties.failOn().contains(d.name())
                        && d.issues().contains(QualityAssessor.TOO_FEW_TESTS))
                .ifPresent(d -> breaches.add(new Breach(d.name(), Breach.Kind.FAILED,
                        d.name() + " (" + d.facts().getFirst() + ")")));
        report.dimensions().stream()
                .filter(d -> d.status() == QualityStatus.FAIL && properties.failOn().contains(d.name()))
                .filter(d -> !d.issues().contains(QualityAssessor.TOO_FEW_TESTS))
                // a FAIL with no issue key (a rate over its limit) cannot be "known": it fails
                .filter(d -> d.issues().isEmpty() || !d.newIssues().isEmpty())
                // a budget lets a FAIL through while its new issues stay within it
                .filter(d -> d.issues().isEmpty() || !withinBudget(d))
                .forEach(d -> breaches.add(new Breach(d.name(), Breach.Kind.FAILED, describe(d))));
        breaches.addAll(policyFailures(report));
        return breaches;
    }

    private boolean withinBudget(QualityDimension dimension) {
        QualityProperties.GateProperties gate = properties.gate().get(dimension.name());
        return gate != null && gate.maxNewIssues() != null && dimension.newIssues().size() <= gate.maxNewIssues();
    }

    /**
     * {@code forge.quality.gate}: a score below {@code min-score} or new issues beyond
     * {@code max-new-issues}, whatever the status. A NOT MEASURED dimension is left to {@code required}.
     */
    private List<Breach> policyFailures(QualityReport report) {
        List<Breach> failures = new ArrayList<>();
        properties.gate().forEach((name, gate) -> report.dimension(name)
                .filter(d -> d.status() != QualityStatus.NOT_MEASURED)
                .ifPresent(d -> {
                    if (gate.minScore() != null && d.score() < gate.minScore()) {
                        failures.add(new Breach(name, Breach.Kind.FAILED,
                                name + " (score " + d.score() + " below the gate's " + gate.minScore() + ")"));
                    }
                    if (gate.maxNewIssues() != null && d.newIssues().size() > gate.maxNewIssues()
                            && !(d.status() == QualityStatus.FAIL && properties.failOn().contains(name))) {
                        failures.add(new Breach(name, Breach.Kind.FAILED, name + " (" + d.newIssues().size()
                                + " new issues, budget " + gate.maxNewIssues() + ")"));
                    }
                }));
        return failures;
    }

    /**
     * {@code contracts (2 new: a, b — 26 API responses checked …)}: what is wrong first, the dimension's
     * first fact — often the size of the sample — after it. A FAIL without issue keys gives the fact alone.
     */
    private static String describe(QualityDimension dimension) {
        List<String> fresh = dimension.newIssues();
        if (fresh.isEmpty()) {
            return dimension.name() + " (" + dimension.facts().getFirst() + ")";
        }
        return dimension.name() + " (" + fresh.size() + " new: " + String.join(", ",
                fresh.subList(0, Math.min(5, fresh.size()))) + (fresh.size() > 5 ? " (+" + (fresh.size() - 5) + ")" : "")
                + " — " + dimension.facts().getFirst() + ")";
    }

    /** {@code enforced}, {@code dry-run} or {@code report only}: what each dimension can do to the gate. */
    private java.util.Map<String, String> roles(QualityReport report) {
        java.util.Map<String, String> roles = new java.util.LinkedHashMap<>();
        for (QualityDimension dimension : report.dimensions()) {
            String name = dimension.name();
            QualityProperties.GateProperties gate = properties.gate().get(name);
            boolean enforced = properties.failOn().contains(name) || properties.required().contains(name)
                    || gate != null && (gate.minScore() != null || gate.maxNewIssues() != null);
            roles.put(name, dryRun(name) ? QualityReport.Gate.DRY_RUN
                    : enforced ? QualityReport.Gate.ENFORCED : QualityReport.Gate.REPORT_ONLY);
        }
        return roles;
    }
}
