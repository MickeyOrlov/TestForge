package io.testforge.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

class DecisionsTest {

    static final String CONFIG = """
            # quality gate for the shop
            forge:
              quality:
                enabled: true
                fail-on: [functional]   # the gate
                accepted:
                  - "contracts api GET /x UNDOCUMENTED_OPERATION $  # API-1; owner team-api, until 2099-01-01"   # keep me
                baseline-file: build/quality/baseline/quality-baseline.json
            # trailing comment
            """;

    @TempDir
    Path project;

    private final Clock clock = Clock.fixed(Instant.parse("2026-12-15T10:00:00Z"), ZoneOffset.UTC);
    private ConsoleProperties properties;
    private ConsoleDecisions decisions;
    private final ConsoleBusy busy = new ConsoleBusy();

    @BeforeEach
    void project() throws IOException {
        Files.writeString(project.resolve("quality.yml"), CONFIG);
        Path quality = Files.createDirectories(project.resolve("build/quality"));
        Files.writeString(quality.resolve("quality.json"), """
                {"runId":"r1","dimensions":[
                 {"name":"functional","issues":["io.acme.PayTest.pays()"],
                  "facts":["1 tests: 0 passed, 1 failed, 0 skipped",
                           "failed: io.acme.PayTest.pays() — boom [fingerprint 1a2b3c4d5e6f]"]},
                 {"name":"security","issues":["missing-nosniff GET /a \\"q\\""],"facts":[]},
                 {"name":"contracts","issues":["api GET /x UNDOCUMENTED_OPERATION $"],"facts":[]}]}
                """);
        use(null);
    }

    @AfterEach
    void stop() {
        decisions.destroy();
    }

    private void use(String qualityCommand) {
        properties = new ConsoleProperties(true, project.toString(), null, null, null, null, null, null, null, null,
                null, qualityCommand, null);
        ConsoleAudit audit = new ConsoleAudit(properties.resolve(properties.auditFile()), new ObjectMapper(), clock);
        decisions = new ConsoleDecisions(properties, new ConsoleFiles(properties, new ObjectMapper()), audit, busy,
                clock);
    }

    @Test
    void anAcceptanceIsOneLineAddedAndTheDiffIsTheOnlyEffect() throws IOException {
        Map<Path, String> before = tree();

        ConsoleDecisions.Pending preview = decisions.preview(accept("security", "missing-nosniff GET /a \"q\""));

        assertThat(tree()).as("a preview writes nothing but the audit line").isEqualTo(before);
        String entry = "security missing-nosniff GET /a \"q\"  # SEC-9 internal only; owner team-shop, until 2027-01-31";
        assertThat(preview.diff()).contains("+      - \"security missing-nosniff GET /a \\\"q\\\"  # SEC-9 internal only;"
                + " owner team-shop, until 2027-01-31\"");

        Map<String, Object> written = decisions.apply(preview.id());

        assertThat(written).containsEntry("written", "quality.yml");
        Map<Path, String> after = tree();
        assertThat(after.keySet()).isEqualTo(before.keySet());
        after.forEach((file, text) -> {
            if (!file.toString().equals("quality.yml")) {
                assertThat(text).as(file.toString()).isEqualTo(before.get(file));
            }
        });
        String config = after.get(Path.of("quality.yml"));
        assertThat(config.lines().toList()).containsExactlyElementsOf(insertAfter(CONFIG,
                "# keep me", "      - " + ConsoleDecisions.quote(entry)));
        assertThat(accepted(config)).containsExactly(
                "contracts api GET /x UNDOCUMENTED_OPERATION $  # API-1; owner team-api, until 2099-01-01", entry);
        assertThat(Files.readAllLines(properties.resolve(properties.auditFile())))
                .anySatisfy(line -> assertThat(line).contains("\"action\":\"decision-preview\""))
                .anySatisfy(line -> assertThat(line).contains("\"action\":\"decision\"")
                        .contains("\"owner\":\"team-shop\"").contains("\"until\":\"2027-01-31\""));
    }

    @Test
    void reasonOwnerAndExpiryAreRequired() throws IOException {
        String config = Files.readString(project.resolve("quality.yml"));
        for (Map<String, Object> bad : List.of(
                with(accept("security", "missing-nosniff GET /a \"q\""), "reason", ""),
                with(accept("security", "missing-nosniff GET /a \"q\""), "reason", "see # here"),
                with(accept("security", "missing-nosniff GET /a \"q\""), "reason", "fine until 2030-01-01"),
                with(accept("security", "missing-nosniff GET /a \"q\""), "owner", ""),
                with(accept("security", "missing-nosniff GET /a \"q\""), "owner", "two words"),
                with(accept("security", "missing-nosniff GET /a \"q\""), "until", ""),
                with(accept("security", "missing-nosniff GET /a \"q\""), "until", "2026-12-15"),
                with(accept("security", "missing-nosniff GET /a \"q\""), "until", "2027-03-16"),
                with(accept("security", "missing-nosniff GET /a \"q\""), "until", "next week"))) {
            assertThatThrownBy(() -> decisions.preview(bad)).as(bad.toString())
                    .isInstanceOf(ConsoleDecisions.Refused.class)
                    .satisfies(e -> assertThat(((ConsoleDecisions.Refused) e).status()).isEqualTo(422));
        }
        assertThat(Files.readString(project.resolve("quality.yml"))).isEqualTo(config);
        assertThat(decisions.preview(with(accept("security", "missing-nosniff GET /a \"q\""), "until", "2027-03-15")))
                .as("90 days is the limit, inclusive").isNotNull();
    }

    @Test
    void onlyAnIssueTheCurrentRunReportsCanBeAccepted() {
        assertThatThrownBy(() -> decisions.preview(accept("security", "made-up GET /b")))
                .isInstanceOf(ConsoleDecisions.Refused.class).hasMessageContaining("reports no issue");
        assertThatThrownBy(() -> decisions.preview(accept("nonsense", "x")))
                .isInstanceOf(ConsoleDecisions.Refused.class);
        assertThatThrownBy(() -> decisions.preview(accept("contracts", "api GET /x UNDOCUMENTED_OPERATION $")))
                .as("a live acceptance exists").isInstanceOf(ConsoleDecisions.Refused.class)
                .satisfies(e -> assertThat(((ConsoleDecisions.Refused) e).status()).isEqualTo(409));
    }

    @Test
    void aQuarantinePinsTheFailuresFingerprint() throws IOException {
        Map<String, Object> request = accept("functional", "io.acme.PayTest.pays()");
        request.put("kind", "quarantine");

        decisions.apply(decisions.preview(request).id());

        assertThat(accepted(Files.readString(project.resolve("quality.yml")))).last().asString()
                .startsWith("functional io.acme.PayTest.pays() @1a2b3c4d5e6f  # SEC-9 internal only; owner team-shop");
        Map<String, Object> security = accept("security", "missing-nosniff GET /a \"q\"");
        security.put("kind", "quarantine");
        assertThatThrownBy(() -> decisions.preview(security)).isInstanceOf(ConsoleDecisions.Refused.class)
                .hasMessageContaining("functional issues only");
        assertThat(ConsoleDecisions.fingerprints(new ObjectMapper().readTree(
                project.resolve("build/quality/quality.json").toFile())))
                .containsExactly(Map.entry("io.acme.PayTest.pays()", "1a2b3c4d5e6f"));
    }

    @Test
    void aFileChangedSinceThePreviewIsNotOverwritten() throws IOException {
        ConsoleDecisions.Pending preview = decisions.preview(accept("security", "missing-nosniff GET /a \"q\""));
        String edited = CONFIG.replace("enabled: true", "enabled: false");
        Files.writeString(project.resolve("quality.yml"), edited);

        assertThatThrownBy(() -> decisions.apply(preview.id())).isInstanceOf(ConsoleDecisions.Refused.class)
                .satisfies(e -> assertThat(((ConsoleDecisions.Refused) e).status()).isEqualTo(409));

        assertThat(Files.readString(project.resolve("quality.yml"))).isEqualTo(edited);
        assertThatThrownBy(() -> decisions.apply(preview.id())).as("a preview is used once")
                .isInstanceOf(ConsoleDecisions.Refused.class);
    }

    @Test
    void theEntryGoesWhereverTheConfigKeepsAcceptedOrStartsTheList() throws IOException {
        String entry = "security missing-nosniff GET /a \"q\"  # SEC-9 internal only; owner team-shop, until 2027-01-31";
        for (String config : List.of(
                "forge:\n  quality:\n    enabled: true\n    gate:\n      contracts: { dry-run: true }\n",
                "forge:\n  quality:\n    accepted: []\n    enabled: true\n",
                "forge:\n  quality:\n    accepted:\n    enabled: true\n",
                "forge.quality:\n  enabled: true\n  accepted:\n  - \"a b  # x\"\n",
                "forge:\r\n  quality:\r\n    accepted:\r\n      - \"a b  # x\"\r\n    enabled: true\r\n",
                "spring:\n  application:\n    name: shop\nforge:\n    quality:\n        accepted:\n            - 'a b  # x'\n"
                        + "        enabled: true\nlogging:\n  level: {root: info}\n")) {
            Files.writeString(project.resolve("quality.yml"), config);

            decisions.apply(decisions.preview(accept("security", "missing-nosniff GET /a \"q\"")).id());

            String after = Files.readString(project.resolve("quality.yml"));
            assertThat(accepted(after)).as(config).last().isEqualTo(entry);
            assertThat(after.contains("\r\n")).as("line endings kept").isEqualTo(config.contains("\r\n"));
        }
        Files.writeString(project.resolve("quality.yml"), "forge:\n  quality:\n    accepted: [\"a b  # x\"]\n");
        assertThatThrownBy(() -> decisions.preview(accept("security", "missing-nosniff GET /a \"q\"")))
                .isInstanceOf(ConsoleDecisions.Refused.class).hasMessageContaining("inline");
        Files.writeString(project.resolve("quality.yml"), "spring:\n  application:\n    name: shop\n");
        assertThatThrownBy(() -> decisions.preview(accept("security", "missing-nosniff GET /a \"q\"")))
                .isInstanceOf(ConsoleDecisions.Refused.class).hasMessageContaining("no forge.quality");
    }

    @Test
    void theBaselineIsWhatTestforgeQualityWritesAndOnlyThatFileChanges() throws IOException {
        Path script = project.resolve("fake-quality.sh");
        Files.writeString(script, """
                #!/bin/sh
                [ "$1" = baseline ] || exit 64
                while [ $# -gt 0 ]; do
                  case "$1" in
                    --to) shift; f="$1";;
                    output-dir=*) o="${1#output-dir=}";;
                  esac
                  shift
                done
                mkdir -p "$o" && echo report > "$o/quality.md"
                printf '{\\n  "runId" : "r9",\\n  "dimensions" : { }\\n}\\n' > "$f"
                echo "quality: baseline proposed" >&2
                echo "{\\"baselineFile\\":\\"$(pwd)/ci/the-baseline.json\\",\\"proposal\\":\\"$f\\",\\"runId\\":\\"r9\\"}"
                """);
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path baseline = Files.createDirectories(project.resolve("ci")).resolve("the-baseline.json");
        Files.writeString(baseline, "{\n  \"runId\" : \"r0\",\n  \"dimensions\" : { }\n}\n");
        use("fake-quality.sh");
        Map<Path, String> before = tree();

        ConsoleDecisions.Pending preview = decisions.preview(Map.of("kind", "baseline"));

        assertThat(tree()).as("testforge-quality wrote only into a temporary directory").isEqualTo(before);
        assertThat(preview.diff()).contains("-  \"runId\" : \"r0\",").contains("+  \"runId\" : \"r9\",");
        assertThat(preview.name()).as("the file the command says the gate reads").isEqualTo("ci/the-baseline.json");
        decisions.apply(preview.id());
        assertThat(Files.readString(baseline)).contains("\"r9\"");
        Map<Path, String> after = tree();
        assertThat(after.keySet()).isEqualTo(before.keySet());
    }

    @Test
    void aBaselineTheCommandRefusesIsNotWritten() throws IOException {
        Path script = project.resolve("fail.sh");
        Files.writeString(script, "#!/bin/sh\necho 'Nothing was measured: the baseline is unchanged'\nexit 2\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
        use("fail.sh");

        assertThatThrownBy(() -> decisions.preview(Map.of("kind", "baseline")))
                .isInstanceOf(ConsoleDecisions.Refused.class).hasMessageContaining("Nothing was measured");
        assertThat(busy.acquire("job tests")).isTrue();
        assertThatThrownBy(() -> decisions.preview(Map.of("kind", "baseline"))).as("not while a job runs")
                .isInstanceOf(ConsoleDecisions.Refused.class).hasMessageContaining("job tests");
        busy.release("job tests");
        use("tools/missing-quality");
        assertThatThrownBy(() -> decisions.preview(Map.of("kind", "baseline")))
                .isInstanceOf(ConsoleDecisions.Refused.class).hasMessageContaining("no tools/missing-quality");
        use(null);
        assertThatThrownBy(() -> decisions.preview(Map.of("kind", "baseline")))
                .isInstanceOf(ConsoleDecisions.Refused.class).hasMessageContaining("quality-command");
    }

    @Test
    void aLinkedConfigIsEditedWhereItLivesAndALinkOutOfTheProjectIsRefused() throws IOException {
        Path shared = Files.createDirectories(project.resolve("conf")).resolve("shared.yml");
        Files.move(project.resolve("quality.yml"), shared);
        Files.createSymbolicLink(project.resolve("quality.yml"), Path.of("conf/shared.yml"));

        decisions.apply(decisions.preview(accept("security", "missing-nosniff GET /a \"q\"")).id());

        assertThat(Files.isSymbolicLink(project.resolve("quality.yml"))).as("still a link").isTrue();
        assertThat(accepted(Files.readString(shared))).hasSize(2);

        Path outside = Files.createTempFile("outside", ".yml");
        try {
            Files.writeString(outside, CONFIG);
            Files.delete(project.resolve("quality.yml"));
            Files.createSymbolicLink(project.resolve("quality.yml"), outside);
            assertThatThrownBy(() -> decisions.preview(accept("security", "missing-nosniff GET /a \"q\"")))
                    .isInstanceOf(ConsoleDecisions.Refused.class).hasMessageContaining("outside the project");
            assertThat(Files.readString(outside)).isEqualTo(CONFIG);
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void charactersBeyondTheBasicPlaneDoNotMoveTheEdit() throws IOException {
        String entry = "security missing-nosniff GET /a \"q\"  # SEC-9 internal only; owner team-shop, until 2027-01-31";
        for (String config : List.of(
                "# gate \uD83D\uDEA6\uD83D\uDEA6\nforge:\n  quality:\n    accepted: []\n    enabled: true\n",
                "forge:\n  quality:\n    enabled: true  # \uD83D\uDE80\n    accepted:\n    gate: {}\n",
                "forge:\n  quality:\n    accepted:\n      - \"a \uD83D\uDE80 b  # x \uD83D\uDE80\"\n    enabled: true\n")) {
            Files.writeString(project.resolve("quality.yml"), config);

            decisions.apply(decisions.preview(accept("security", "missing-nosniff GET /a \"q\"")).id());

            assertThat(accepted(Files.readString(project.resolve("quality.yml")))).as(config).last().isEqualTo(entry);
        }
    }

    @Test
    void aFingerprintBelongsToExactlyItsTest() throws IOException {
        Files.writeString(project.resolve("build/quality/quality.json"), """
                {"runId":"r1","dimensions":[{"name":"functional","issues":["io.T.adds two","io.T.adds two numbers"],
                  "facts":["failed: io.T.adds two — x [fingerprint aaaaaaaaaaaa]",
                           "failed: io.T.adds two numbers [error] [fingerprint bbbbbbbbbbbb]"]}]}
                """);

        assertThat(ConsoleDecisions.fingerprints(new ObjectMapper().readTree(
                project.resolve("build/quality/quality.json").toFile())))
                .containsEntry("io.T.adds two", "aaaaaaaaaaaa").containsEntry("io.T.adds two numbers", "bbbbbbbbbbbb");
    }

    @Test
    void theStateListsAcceptedEntriesWithTheirExpiry() {
        Map<String, Object> state = decisions.state();

        assertThat(state).containsEntry("present", true).containsEntry("baselineCommand", false);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> accepted = (List<Map<String, Object>>) state.get("accepted");
        assertThat(accepted).singleElement().satisfies(e -> assertThat(e)
                .containsEntry("key", "contracts api GET /x UNDOCUMENTED_OPERATION $")
                .containsEntry("until", "2099-01-01").containsEntry("expired", false));
    }

    private static Map<String, Object> accept(String dimension, String issue) {
        Map<String, Object> request = new HashMap<>();
        request.put("kind", "accept");
        request.put("dimension", dimension);
        request.put("issue", issue);
        request.put("reason", "SEC-9 internal only");
        request.put("owner", "team-shop");
        request.put("until", "2027-01-31");
        return request;
    }

    private static Map<String, Object> with(Map<String, Object> request, String key, String value) {
        request.put(key, value);
        return request;
    }

    @SuppressWarnings("unchecked")
    private static List<String> accepted(String config) {
        Map<String, Object> root = new Yaml().load(config);
        Object quality = root.containsKey("forge.quality") ? root.get("forge.quality")
                : ((Map<String, Object>) root.get("forge")).get("quality");
        return (List<String>) ((Map<String, Object>) quality).get("accepted");
    }

    private static List<String> insertAfter(String text, String marker, String line) {
        List<String> lines = new java.util.ArrayList<>(text.lines().toList());
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).endsWith(marker)) {
                lines.add(i + 1, line);
                return lines;
            }
        }
        throw new AssertionError("no " + marker);
    }

    /** Every file of the project but the audit log, with its text. */
    private Map<Path, String> tree() throws IOException {
        Map<Path, String> files = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(project)) {
            for (Path file : walk.filter(Files::isRegularFile).toList()) {
                Path relative = project.relativize(file);
                if (!relative.toString().startsWith("build/testforge-console")) {
                    files.put(relative, Files.readString(file));
                }
            }
        }
        return files;
    }
}
