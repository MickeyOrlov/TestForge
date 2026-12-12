package io.testforge.security.audit;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.testforge.artifact.ArtifactSink;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;

/** File-output CLI. No adapter commands or secrets can be supplied through CLI/profile fields. */
public final class SecurityAuditCli {
    private final Collection<SecurityAuditAdapter> adapters;
    private final SecurityAuditExecutionContext.Secrets secrets;

    public SecurityAuditCli() {
        this(
                List.of(),
                reference -> {
                    throw new IllegalStateException("credential resolver is not configured");
                });
    }

    public SecurityAuditCli(
            Collection<SecurityAuditAdapter> adapters,
            SecurityAuditExecutionContext.Secrets secrets) {
        this.adapters = List.copyOf(adapters);
        this.secrets = secrets;
    }

    /**
     * 0=healthy run, successful plan or export; 2=complete unhealthy run; 3=incomplete/configuration
     * failure. {@code export} writes the existing history as a DefectDojo import and runs nothing.
     */
    public int execute(String... args) {
        try {
            if (args.length < 5 || !List.of("plan", "run", "export").contains(args[0])) return 3;
            var options = new HashMap<String, String>();
            boolean enable = false;
            for (int i = 1; i < args.length; i++) {
                if (args[i].equals("--enable-run")) {
                    if (enable) return 3;
                    enable = true;
                    continue;
                }
                if (!List.of("--profile", "--output", "--history", "--triage").contains(args[i])
                        || i + 1 == args.length
                        || options.put(args[i], args[++i]) != null) return 3;
            }
            if (!options.keySet().containsAll(java.util.Set.of("--profile", "--output"))
                    || args[0].equals("run") && !enable) return 3;
            // history and triage belong to a run, and a triage file is only read against a history
            if (args[0].equals("plan")
                            && (options.containsKey("--history") || options.containsKey("--triage"))
                    || options.containsKey("--triage") && !options.containsKey("--history")
                    || args[0].equals("export") && (enable || !options.containsKey("--history")))
                return 3;
            Path input = Path.of(options.get("--profile"));
            byte[] bytes = SecurityAuditFiles.read(input, 1048576);
            String json =
                    StandardCharsets.UTF_8
                            .newDecoder()
                            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                            .decode(java.nio.ByteBuffer.wrap(bytes))
                            .toString();
            var profile = SecurityAuditProfiles.parse(json);
            if (args[0].equals("export")) return export(options, profile.id());
            var properties = new SecurityAuditProperties(true, null, null, null, null, null);
            var plan = new SecurityAuditPlanner(properties).plan(profile);
            if (args[0].equals("plan")) {
                byte[] output =
                        new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsBytes(plan);
                if (output.length > 2097152) return 3;
                Path directory = SecurityAuditFiles.directory(options.get("--output"), "plan-");
                Files.write(
                        directory.resolve("security-audit-plan.json"),
                        output,
                        java.nio.file.StandardOpenOption.CREATE_NEW);
                return 0;
            }
            var results = new SecurityAuditResultsProperties(options.get("--output"), null, null);
            var execution =
                    new SecurityAuditExecutionProperties(
                            true,
                            Path.of(options.get("--output")).resolve("private-work").toString(),
                            null,
                            null,
                            null);
            var receipt =
                    new SecurityAuditExecutor(
                                    properties,
                                    execution,
                                    results,
                                    adapters,
                                    secrets,
                                    ArtifactSink.NO_OP)
                            .run(profile);
            if (!options.containsKey("--history"))
                return !receipt.assessment().complete() ? 3 : receipt.assessment().healthy() ? 0 : 2;
            return gate(receipt.assessment(), options, profile.id());
        } catch (Exception e) {
            return 3;
        }
    }

    /**
     * Updates the finding ledger with this run and judges it: 0 the gate passed, 2 open findings block,
     * 3 a job was not measured (or history/triage could not be used).
     */
    private static int gate(SecurityAuditReport report, java.util.Map<String, String> options, String profile)
            throws Exception {
        java.time.Instant now = java.time.Instant.now();
        java.time.LocalDate today = now.atZone(java.time.ZoneOffset.UTC).toLocalDate();
        Path history = Path.of(options.get("--history"));
        var ledger =
                SecurityAuditHistory.update(SecurityAuditHistory.read(history, profile), report, now);
        var triage =
                options.containsKey("--triage")
                        ? SecurityAuditGate.readTriage(Path.of(options.get("--triage")), today)
                        : SecurityAuditGate.Triage.none();
        var verdict =
                new SecurityAuditGate(java.util.Set.of("critical", "high", "medium"), false)
                        .evaluate(ledger, triage, report, today);
        SecurityAuditHistory.write(ledger, history);
        Path directory = SecurityAuditFiles.directory(options.get("--output"), "gate-");
        Files.write(
                directory.resolve("security-audit-gate.json"),
                new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsBytes(verdict),
                java.nio.file.StandardOpenOption.CREATE_NEW);
        return verdict.passed() ? 0 : verdict.incomplete().isEmpty() ? 2 : 3;
    }

    /** Writes the ledger, with current acceptances, as a DefectDojo Generic Findings Import report. */
    private static int export(java.util.Map<String, String> options, String profile) throws Exception {
        Path history = Path.of(options.get("--history")).toAbsolutePath().normalize();
        // an export of a history that was never written would look like a clean system
        if (!Files.isRegularFile(history, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return 3;
        java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneOffset.UTC);
        var ledger = SecurityAuditHistory.read(history, profile);
        var triage =
                options.containsKey("--triage")
                        ? SecurityAuditGate.readTriage(Path.of(options.get("--triage")), today)
                        : SecurityAuditGate.Triage.none();
        Path directory = SecurityAuditFiles.directory(options.get("--output"), "defectdojo-");
        Files.write(
                directory.resolve("defectdojo-findings.json"),
                new ObjectMapper()
                        .writerWithDefaultPrettyPrinter()
                        .writeValueAsBytes(SecurityAuditDefectDojo.export(ledger, triage, today)),
                java.nio.file.StandardOpenOption.CREATE_NEW);
        return 0;
    }

    public static void main(String[] args) {
        System.exit(new SecurityAuditCli().execute(args));
    }
}
