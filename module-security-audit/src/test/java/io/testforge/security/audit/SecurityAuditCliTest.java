package io.testforge.security.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

class SecurityAuditCliTest {
    @TempDir Path dir;
    Path profile;

    @BeforeEach
    void setup() throws Exception {
        dir = dir.toRealPath();
        profile = dir.resolve("profile.json");
        Files.writeString(
                profile,
                """
{"id":"internal","environment":"LOCAL","allowedHosts":["127.0.0.1"],
"assets":[{"id":"api","layer":"APPLICATION","kind":"URL","location":"http://127.0.0.1"}],
"engines":[{"engine":"TESTFORGE","enabled":true,"version":"1.0.0"}],
"budget":{"maxRequests":10,"timeoutSeconds":10,"maxConcurrent":1}}
""");
    }

    SecurityAuditCli cli(String mode, AtomicInteger calls) {
        var adapter =
                new SecurityAuditAdapter() {
                    public SecurityAuditProfile.Engine engine() {
                        return SecurityAuditProfile.Engine.TESTFORGE;
                    }

                    public String version() {
                        return "1.0.0";
                    }

                    public SecurityAuditCommand prepare(SecurityAuditExecutionContext context)
                            throws Exception {
                        calls.incrementAndGet();
                        return new SecurityAuditCommand(
                                Path.of(System.getProperty("java.home"), "bin", "java")
                                        .toRealPath(),
                                List.of(
                                        "-cp",
                                        Path.of(
                                                        AuditProcessFixture.class
                                                                .getProtectionDomain()
                                                                .getCodeSource()
                                                                .getLocation()
                                                                .toURI())
                                                .toRealPath()
                                                .toString(),
                                        AuditProcessFixture.class.getName(),
                                        mode),
                                null,
                                Map.of("GET /fixture", "fixture"),
                                Set.of(0, 2));
                    }
                };
        return new SecurityAuditCli(List.of(adapter), null);
    }

    @Test
    void planNeverPreparesAdaptersAndWritesOnlyValueFreePlan() throws Exception {
        var calls = new AtomicInteger();
        assertThat(
                        cli("OK", calls)
                                .execute(
                                        "plan",
                                        "--profile",
                                        profile.toString(),
                                        "--output",
                                        dir.resolve("plans").toString()))
                .isZero();
        assertThat(calls).hasValue(0);
        try (var files = Files.walk(dir.resolve("plans"))) {
            for (var file : files.filter(Files::isRegularFile).toList()) {
                var json = new ObjectMapper().readTree(Files.readAllBytes(file));
                assertThat(json.path("executed").booleanValue()).isFalse();
                assertThat(Files.readString(file)).doesNotContain("127.0.0.1", profile.toString());
            }
        }
    }

    @Test
    void runRequiresExplicitOptInAndEmptyDefaultRegistryCannotPretendToScan() {
        var calls = new AtomicInteger();
        assertThat(
                        cli("OK", calls)
                                .execute(
                                        "run",
                                        "--profile",
                                        profile.toString(),
                                        "--output",
                                        dir.resolve("refused").toString()))
                .isEqualTo(3);
        assertThat(calls).hasValue(0);
        assertThat(Files.exists(dir.resolve("refused"))).isFalse();
        assertThat(
                        new SecurityAuditCli()
                                .execute(
                                        "run",
                                        "--enable-run",
                                        "--profile",
                                        profile.toString(),
                                        "--output",
                                        dir.resolve("missing").toString()))
                .isEqualTo(3);
    }

    @Test
    void exitCodesDistinguishCompleteFindingsFromExecutionFailure() {
        assertThat(
                        cli("OK", new AtomicInteger())
                                .execute(
                                        "run",
                                        "--enable-run",
                                        "--profile",
                                        profile.toString(),
                                        "--output",
                                        dir.resolve("good").toString()))
                .isZero();
        assertThat(
                        cli("VULN", new AtomicInteger())
                                .execute(
                                        "run",
                                        "--enable-run",
                                        "--profile",
                                        profile.toString(),
                                        "--output",
                                        dir.resolve("vuln").toString()))
                .isEqualTo(2);
        assertThat(
                        cli("BAD", new AtomicInteger())
                                .execute(
                                        "run",
                                        "--enable-run",
                                        "--profile",
                                        profile.toString(),
                                        "--output",
                                        dir.resolve("bad").toString()))
                .isEqualTo(3);
    }

    @Test
    void unknownDuplicateArgumentsAndSymlinkProfileCannotTriggerExecution() throws Exception {
        var calls = new AtomicInteger();
        var cli = cli("OK", calls);
        String output = dir.resolve("output").toString();
        assertThat(
                        cli.execute(
                                "plan",
                                "--profile",
                                profile.toString(),
                                "--profile",
                                profile.toString(),
                                "--output",
                                output))
                .isEqualTo(3);
        assertThat(
                        cli.execute(
                                "run",
                                "--enable-run",
                                "--command",
                                "private-shell-command",
                                "--profile",
                                profile.toString(),
                                "--output",
                                output))
                .isEqualTo(3);
        Path link = dir.resolve("linked.json");
        Files.createSymbolicLink(link, profile);
        assertThat(
                        cli.execute(
                                "run",
                                "--enable-run",
                                "--profile",
                                link.toString(),
                                "--output",
                                output))
                .isEqualTo(3);
        assertThat(calls).hasValue(0);
        assertThat(Files.exists(Path.of(output))).isFalse();
    }

    @Test
    void historyAndTriageTurnARunIntoAGateVerdict() throws Exception {
        Path history = dir.resolve("state/history.json");
        Path triage = dir.resolve("state/triage.json");
        String key =
                SecurityAuditHistory.key(
                        "api", SecurityAuditProfile.Engine.TESTFORGE, "fixture-rule", "fixture");
        String[] base = {"run", "--enable-run", "--profile", profile.toString(), "--history", history.toString()};
        java.util.function.BiFunction<String, String[], Integer> run =
                (mode, extra) -> {
                    var args = new java.util.ArrayList<>(List.of(base));
                    args.addAll(List.of(extra));
                    return cli(mode, new AtomicInteger()).execute(args.toArray(String[]::new));
                };

        assertThat(run.apply("VULN", new String[] {"--output", dir.resolve("r1").toString()})).isEqualTo(2);
        var ledger = SecurityAuditHistory.read(history, "internal");
        assertThat(ledger.openEntries()).extracting(SecurityAuditHistory.Entry::key).containsExactly(key);
        assertThat(gateVerdict(dir.resolve("r1")).path("blocking").toString()).contains(key);

        Files.writeString(
                triage,
                "{\"formatVersion\":1,\"accepted\":[{\"key\":\"" + key
                        + "\",\"reason\":\"fixture risk accepted\",\"expires\":\""
                        + java.time.LocalDate.now(java.time.ZoneOffset.UTC).plusDays(30) + "\"}]}");
        assertThat(run.apply("VULN", new String[] {"--output", dir.resolve("r2").toString(), "--triage", triage.toString()}))
                .isZero();
        assertThat(gateVerdict(dir.resolve("r2")).path("accepted").toString()).contains(key);

        // an incomplete run neither passes nor resolves the open finding
        assertThat(run.apply("BAD", new String[] {"--output", dir.resolve("r3").toString(), "--triage", triage.toString()}))
                .isEqualTo(3);
        assertThat(SecurityAuditHistory.read(history, "internal").openEntries()).hasSize(1);

        // a complete clean run resolves it, and the acceptance becomes stale
        assertThat(run.apply("OK", new String[] {"--output", dir.resolve("r4").toString(), "--triage", triage.toString()}))
                .isZero();
        assertThat(SecurityAuditHistory.read(history, "internal").openEntries()).isEmpty();
        assertThat(gateVerdict(dir.resolve("r4")).path("stale").toString()).contains(key);
        assertThat(Files.readString(history)).doesNotContain("127.0.0.1", profile.toString());

        var calls = new AtomicInteger();
        assertThat(cli("OK", calls).execute("run", "--enable-run", "--profile", profile.toString(),
                        "--output", dir.resolve("r5").toString(), "--triage", triage.toString()))
                .as("triage without history")
                .isEqualTo(3);
        assertThat(cli("OK", calls).execute("plan", "--profile", profile.toString(),
                        "--output", dir.resolve("r6").toString(), "--history", history.toString()))
                .as("plan never touches history")
                .isEqualTo(3);
        assertThat(calls).hasValue(0);
    }

    @Test
    void exportWritesTheHistoryAsADefectDojoImportWithoutRunningAnything() throws Exception {
        Path history = dir.resolve("state/history.json");
        assertThat(cli("VULN", new AtomicInteger()).execute("run", "--enable-run", "--profile", profile.toString(),
                        "--output", dir.resolve("r1").toString(), "--history", history.toString()))
                .isEqualTo(2);

        var calls = new AtomicInteger();
        assertThat(cli("OK", calls).execute("export", "--profile", profile.toString(),
                        "--output", dir.resolve("e1").toString(), "--history", history.toString()))
                .isZero();
        assertThat(calls).as("export runs no engine").hasValue(0);
        Path file;
        try (var files = Files.walk(dir.resolve("e1"))) {
            file = files.filter(f -> f.getFileName().toString().equals("defectdojo-findings.json"))
                    .findFirst()
                    .orElseThrow();
        }
        var report = new ObjectMapper().readTree(Files.readAllBytes(file));
        assertThat(report.path("findings")).hasSize(1);
        assertThat(report.path("findings").get(0).path("unique_id_from_tool").asText())
                .isEqualTo(SecurityAuditHistory.key(
                        "api", SecurityAuditProfile.Engine.TESTFORGE, "fixture-rule", "fixture"));
        assertThat(report.path("findings").get(0).path("severity").asText()).isEqualTo("High");
        assertThat(Files.readString(file)).doesNotContain("127.0.0.1", profile.toString());

        assertThat(cli("OK", calls).execute("export", "--profile", profile.toString(),
                        "--output", dir.resolve("e2").toString(), "--history", dir.resolve("missing.json").toString()))
                .as("a history that was never written is not a clean export")
                .isEqualTo(3);
        assertThat(cli("OK", calls).execute("export", "--profile", profile.toString(),
                        "--output", dir.resolve("e3").toString()))
                .as("export needs a history")
                .isEqualTo(3);
        assertThat(cli("OK", calls).execute("export", "--enable-run", "--profile", profile.toString(),
                        "--output", dir.resolve("e4").toString(), "--history", history.toString()))
                .as("export never runs")
                .isEqualTo(3);
        assertThat(calls).hasValue(0);
    }

    private static com.fasterxml.jackson.databind.JsonNode gateVerdict(Path output) throws Exception {
        try (var files = Files.walk(output)) {
            Path file =
                    files.filter(f -> f.getFileName().toString().equals("security-audit-gate.json"))
                            .findFirst()
                            .orElseThrow();
            return new ObjectMapper().readTree(Files.readAllBytes(file));
        }
    }
}
