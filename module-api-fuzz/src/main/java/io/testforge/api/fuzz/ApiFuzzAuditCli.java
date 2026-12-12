package io.testforge.api.fuzz;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.testforge.api.discovery.ApiDiscoveryProperties;

import org.springframework.core.io.DefaultResourceLoader;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The process bridge module-security-audit runs for its Schemathesis engine: this module's fuzz run
 * ({@link ApiFuzzRunner}: generated config with the method policy, command, process, NDJSON ingestion),
 * unchanged, started as a command. Private job input arrives on stdin; a security v1 report leaves on
 * stdout and nothing else does — library logging is moved to stderr before it starts.
 *
 * <p>Input (strict JSON, at most 64 KiB): {@code target} (base URL), {@code openApi} (absolute path of
 * a local OpenAPI document), {@code schemathesis} (absolute path of the CLI), {@code version} (the exact
 * release it must report), {@code operations} (the read-only {@code "METHOD /template"} operations the
 * document declares), {@code maxExamples}, {@code seed} and {@code timeoutSeconds}. Only GET, HEAD and
 * OPTIONS are sent; credentials are never passed.
 *
 * <p>Report: one coverage row {@code schemathesis-api-fuzz} per declared operation, measured only when
 * the run completed and Schemathesis finished at least one scenario for it. Each failing check on an
 * operation is a {@code low} finding {@code schemathesis-<check>}: a schema violation or server error
 * is a defect to read, not proof of an exploitable vulnerability. Messages, requests and responses are
 * never reported. A different release, a failed or timed-out run, or a finding on an operation outside
 * the declared set leaves every operation not_measured. Exit 0 with a report, 2 on invalid input, 3 when
 * no report could be produced.
 */
public final class ApiFuzzAuditCli {
    static final int MAX_INPUT = 64 * 1024;
    static final int MAX_OPERATIONS = 1000;
    static final String COVERAGE = "schemathesis-api-fuzz";
    private static final String SPEC = "audit";
    private static final List<String> SEVERITIES =
            List.of("critical", "high", "medium", "low", "info");
    private static final Set<String> FIELDS =
            Set.of(
                    "target",
                    "openApi",
                    "schemathesis",
                    "version",
                    "operations",
                    "maxExamples",
                    "seed",
                    "timeoutSeconds");

    private ApiFuzzAuditCli() {}

    /** The fuzz run's own seam; production runs the real CLI through {@link DefaultProcessRunner}. */
    @FunctionalInterface
    interface Processes {
        ProcessRunner create();
    }

    record Job(
            String target,
            Path openApi,
            Path schemathesis,
            String version,
            Set<String> operations,
            int maxExamples,
            long seed,
            int timeoutSeconds) {}

    static int run(InputStream in, OutputStream out, Path workDirectory, Processes processes) {
        Job job;
        try {
            job = job(in.readNBytes(MAX_INPUT + 1));
        } catch (Exception e) {
            return 2;
        }
        if (job == null) return 2;
        try {
            out.write(
                    mapper().writerWithDefaultPrettyPrinter()
                            .writeValueAsBytes(assess(job, workDirectory, processes)));
            out.flush();
            return 0;
        } catch (Exception e) {
            return 3;
        }
    }

    private static ObjectNode assess(Job job, Path workDirectory, Processes processes)
            throws Exception {
        ProcessRunner runner = processes.create();
        String cli = job.schemathesis().toString();
        try {
            if (!job.version().equals(new SchemathesisExecutor(runner, cli).probeVersion().semver()))
                return report(job, null, null, "Schemathesis does not report the pinned release");
        } catch (ApiFuzzException e) {
            return report(job, null, null, "Schemathesis does not report the pinned release");
        }
        Path output = Files.createDirectory(workDirectory.resolve("api-fuzz"));
        var properties =
                new ApiFuzzProperties(
                        true,
                        output.toString(),
                        List.of(SPEC),
                        job.target(),
                        ApiFuzzProperties.SAFE_METHODS,
                        false,
                        null,
                        job.seed(),
                        job.maxExamples(),
                        null,
                        null,
                        job.timeoutSeconds(),
                        cli,
                        null,
                        false);
        var discovery =
                new ApiDiscoveryProperties(
                        false,
                        null,
                        null,
                        null,
                        null,
                        Map.of(SPEC, new ApiDiscoveryProperties.Spec(job.openApi().toUri().toString())));
        ApiFuzzReport fuzz =
                new ApiFuzzRunner(
                                new FuzzSpecMaterializer(discovery, new DefaultResourceLoader(), output),
                                new SchemathesisExecutor(runner, cli),
                                new NdjsonReportParser(),
                                new FuzzEvidenceWriter(),
                                discovery,
                                properties)
                        .run();
        Path ndjson = fuzz.artifacts().get(SPEC + "/report.ndjson");
        if ((fuzz.outcome() != ApiFuzzOutcome.PASSED && fuzz.outcome() != ApiFuzzOutcome.FINDINGS)
                || ndjson == null)
            return report(job, null, null, "Schemathesis did not complete the run");
        for (ApiFuzzFinding finding : fuzz.findings())
            if (finding.operationLabel() == null
                    || !job.operations().contains(finding.operationLabel()))
                return report(
                        job, null, null, "Schemathesis reported an operation outside the declared set");
        return report(job, exercised(ndjson), fuzz.findings(), null);
    }

    /** The operations Schemathesis finished at least one scenario for. */
    static Set<String> exercised(Path ndjson) throws Exception {
        var labels = new HashSet<String>();
        ObjectMapper mapper = mapper();
        try (BufferedReader lines = Files.newBufferedReader(ndjson)) {
            String line;
            while ((line = lines.readLine()) != null) {
                if (line.isBlank()) continue;
                JsonNode label =
                        mapper.readTree(line).path("ScenarioFinished").path("recorder").path("label");
                if (label.isTextual()) labels.add(label.textValue());
            }
        }
        return labels;
    }

    /** {@code not_a_server_error} becomes {@code schemathesis-not-a-server-error}. */
    static String check(String name) {
        String normalized =
                name == null
                        ? ""
                        : name.toLowerCase(Locale.ROOT)
                                .replaceAll("[^a-z0-9]+", "-")
                                .replaceAll("^-+|-+$", "");
        if (normalized.isEmpty()
                || !Character.isLetter(normalized.charAt(0))
                || normalized.length() > 80)
            throw new IllegalStateException("unexpected Schemathesis check name");
        return "schemathesis-" + normalized;
    }

    private static ObjectNode report(
            Job job, Set<String> exercised, List<ApiFuzzFinding> found, String failure) {
        ObjectMapper mapper = mapper();
        ObjectNode report = mapper.createObjectNode();
        var rows = mapper.createArrayNode();
        boolean measured = false, complete = true;
        for (String operation : job.operations()) {
            String reason =
                    failure != null
                            ? failure
                            : exercised.contains(operation)
                                    ? null
                                    : "Schemathesis finished no scenario for this operation";
            ObjectNode row = rows.addObject().put("check", COVERAGE).put("target", operation);
            row.putNull("role");
            row.put("status", reason == null ? "measured" : "not_measured");
            if (reason == null) row.putNull("reason");
            else row.put("reason", reason);
            measured |= reason == null;
            complete &= reason == null;
        }
        complete &= measured;
        var findings = new ArrayList<ObjectNode>();
        if (failure == null) {
            var keys = new TreeMap<String, Set<String>>();
            for (ApiFuzzFinding finding : found)
                keys.computeIfAbsent(finding.operationLabel(), k -> new TreeSet<>())
                        .add(check(finding.checkName()));
            keys.forEach(
                    (operation, checks) -> {
                        for (String check : checks) {
                            ObjectNode finding = mapper.createObjectNode();
                            finding.put("id", check + " " + operation)
                                    .put("check", check)
                                    .put("severity", "low")
                                    .put("target", operation)
                                    .put(
                                            "evidence",
                                            "Schemathesis check failed on generated requests to this"
                                                    + " operation; reproduce with the run's seed")
                                    .putNull("owasp");
                            finding.put("status", "new").putNull("reason");
                            findings.add(finding);
                        }
                    });
        }
        report.put("formatVersion", 1)
                .put("enabled", true)
                .put("measured", measured)
                .put("complete", complete)
                .put("healthy", complete && findings.isEmpty());
        report.putArray("findings").addAll(findings);
        report.set("coverage", rows);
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

    static Job job(byte[] bytes) throws Exception {
        if (bytes.length > MAX_INPUT) return null;
        JsonNode node = mapper().readTree(bytes);
        if (node == null || !node.isObject() || node.size() != FIELDS.size()) return null;
        for (String field : FIELDS) if (!node.has(field)) return null;
        String target = text(node, "target");
        URI uri = URI.create(target);
        if (!List.of("http", "https").contains(uri.getScheme())
                || uri.getHost() == null
                || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null) return null;
        Path openApi = absolute(text(node, "openApi"));
        Path schemathesis = absolute(text(node, "schemathesis"));
        if (!Files.isRegularFile(openApi) || !Files.isExecutable(schemathesis)) return null;
        String version = text(node, "version");
        if (!version.matches("[0-9]{1,4}\\.[0-9]{1,4}\\.[0-9]{1,4}")) return null;
        JsonNode list = node.path("operations");
        if (!list.isArray() || list.isEmpty() || list.size() > MAX_OPERATIONS) return null;
        var operations = new TreeSet<String>();
        for (JsonNode operation : list)
            if (!operation.isTextual()
                    || !operation.textValue().matches("(GET|HEAD|OPTIONS) /[^\\s]{0,2000}")
                    || !operations.add(operation.textValue())) return null;
        JsonNode examples = node.path("maxExamples");
        JsonNode seed = node.path("seed");
        JsonNode timeout = node.path("timeoutSeconds");
        if (!examples.isInt() || examples.intValue() < 1 || examples.intValue() > 1000) return null;
        if (!seed.isIntegralNumber() || !seed.canConvertToLong() || seed.longValue() < 0)
            return null;
        if (!timeout.isInt() || timeout.intValue() < 1 || timeout.intValue() > 3600) return null;
        return new Job(
                target.replaceAll("/+$", ""),
                openApi,
                schemathesis,
                version,
                Collections.unmodifiableSet(operations),
                examples.intValue(),
                seed.longValue(),
                timeout.intValue());
    }

    private static String text(JsonNode job, String field) {
        JsonNode node = job.path(field);
        if (!node.isTextual() || node.textValue().isBlank() || node.textValue().length() > 4096)
            throw new IllegalArgumentException("invalid job field");
        return node.textValue();
    }

    private static Path absolute(String value) {
        Path path = Path.of(value);
        if (!path.isAbsolute() || !path.normalize().equals(path))
            throw new IllegalArgumentException("paths must be absolute and normalized");
        return path;
    }

    private static ObjectMapper mapper() {
        return new ObjectMapper()
                .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(
                        com.fasterxml.jackson.databind.DeserializationFeature
                                .FAIL_ON_TRAILING_TOKENS);
    }

    public static void main(String[] args) {
        PrintStream report = System.out;
        // Only the report may reach stdout: everything a library logs goes to stderr from here on.
        System.setOut(System.err);
        int code =
                args.length == 0
                        ? run(
                                System.in,
                                report,
                                Path.of("").toAbsolutePath(),
                                DefaultProcessRunner::new)
                        : 2;
        report.flush();
        System.exit(code);
    }
}
