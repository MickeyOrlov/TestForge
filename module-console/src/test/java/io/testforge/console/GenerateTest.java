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
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GenerateTest {

    /** testforge-testgen as the console calls it: --set output-dir, specs, targets; one JSON line last. */
    static final String FAKE = """
            #!/bin/sh
            printf '%s\\n' "$@" > "$(dirname "$0")/argv.txt"
            out=""; spec=""; targets=""
            while [ $# -gt 0 ]; do
              case "$1" in
                --set)
                  case "$2" in
                    output-dir=*) out="${2#output-dir=}" ;;
                    specs=*) spec="${2#specs=}" ;;
                    targets=*) targets="${2#targets=}" ;;
                  esac
                  shift 2 ;;
                *) shift ;;
              esac
            done
            t="$out/$spec/python-pytest"
            mkdir -p "$t/tests" "$t/generated/wiremock/mappings" "$t/build/classes"
            printf 'model v2\\n' > "$out/$spec/test-model.json"
            printf 'def test_tasks():\\n    pass\\n' > "$t/tests/test_tasks.py"
            printf 'conftest from the generator\\n' > "$t/conftest.py"
            printf '{"request":"a"}\\n' > "$t/generated/wiremock/mappings/a.json"
            printf 'same\\n' > "$t/generated/same.json"
            printf 'compiled\\n' > "$t/build/classes/X.class"
            echo "testgen: generated (targets $targets)"
            echo '{"specs":[{"spec":"'"$spec"'","review":"needs_review","needs":2,"failure":null,"changes":[],"emits":[{"target":"python-pytest","compiled":CHECKED,"checks":["python 3.12 syntax"],"checkSkipped":null,"errors":ERRORS,"skipped":[]}]}]}'
            exit EXIT
            """;

    static final String CONFIG = """
            forge:
              api-discovery:
                specs:
                  tasks:
                    location: file:openapi/tasks.yaml
              testgen:
                output-dir: generated-tests
            """;

    @TempDir
    Path project;

    private final Clock clock = Clock.fixed(Instant.parse("2026-12-17T10:00:00Z"), ZoneOffset.UTC);
    private final ConsoleBusy busy = new ConsoleBusy();
    private ConsoleProperties properties;
    private ConsoleGenerate generate;

    @BeforeEach
    void project() throws IOException {
        Files.writeString(project.resolve("testgen.yml"), CONFIG);
        Path tests = Files.createDirectories(project.resolve("generated-tests/tasks/python-pytest"));
        // what the project already has: the team's conftest, an older model, a stale and an unchanged mapping
        Files.writeString(tests.resolve("conftest.py"), "conftest the team changed\n");
        Files.writeString(project.resolve("generated-tests/tasks/test-model.json"), "model v1\n");
        Files.createDirectories(tests.resolve("generated/wiremock/mappings"));
        Files.writeString(tests.resolve("generated/wiremock/mappings/old.json"), "{\"request\":\"old\"}\n");
        Files.writeString(tests.resolve("generated/same.json"), "same\n");
        fake(true, 0);
    }

    @AfterEach
    void stop() {
        generate.destroy();
    }

    private void fake(boolean checked, int exit) throws IOException {
        Path script = project.resolve("bin/testgen.sh");
        Files.createDirectories(script.getParent());
        Files.writeString(script, FAKE.replace("CHECKED", String.valueOf(checked))
                .replace("ERRORS", checked ? "[]" : "[\"tests/test_tasks.py:1: SyntaxError\"]")
                .replace("EXIT", String.valueOf(exit)));
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
        use("bin/testgen.sh");
    }

    private void use(String command) {
        properties = new ConsoleProperties(true, project.toString(), null, null, null, null, null, null, null, null,
                null, null, null, null, command);
        ConsoleAudit audit = new ConsoleAudit(properties.resolve(properties.auditFile()), new ObjectMapper(), clock);
        generate = new ConsoleGenerate(properties, audit, busy, clock);
    }

    private static Map<String, Object> request(String spec, Object api, Object load) {
        Map<String, Object> request = new HashMap<>();
        request.put("spec", spec);
        request.put("api", api);
        request.put("load", load);
        return request;
    }

    @Test
    void aPreviewWritesNothingAndSaysWhatHappensToEveryFile() throws IOException {
        Map<String, String> before = tree();

        ConsoleGenerate.Pending preview = generate.preview(request("tasks", "python-pytest", false));

        assertThat(tree()).as("a preview writes nothing but the audit line").isEqualTo(before);
        assertThat(preview.changes()).extracting(c -> c.path() + " " + c.action()).containsExactlyInAnyOrder(
                "test-model.json REPLACE",
                "python-pytest/conftest.py KEPT",
                "python-pytest/tests/test_tasks.py NEW",
                "python-pytest/generated/wiremock/mappings/a.json NEW",
                "python-pytest/generated/same.json UNCHANGED",
                "python-pytest/generated/wiremock/mappings/old.json DELETE");
        assertThat(preview.changes()).noneMatch(c -> c.path().contains("build/"));
        assertThat(preview.diff())
                .contains("+++ b/generated-tests/tasks/python-pytest/tests/test_tasks.py")
                .contains("-model v1").contains("+model v2")
                .contains("-{\"request\":\"old\"}")
                .doesNotContain("conftest from the generator");
        assertThat(preview.writable()).isTrue();
        assertThat(preview.shownDir()).isEqualTo("generated-tests/tasks");
        assertThat(preview.details()).containsEntry("review", "needs_review").containsEntry("needs", 2);
        // the console named only what the request chose, from fixed lists, and its own temporary directory
        List<String> argv = Files.readAllLines(project.resolve("bin/argv.txt"));
        assertThat(argv).contains("--config", "--json", "specs=tasks", "targets=python-pytest");
        assertThat(argv).anyMatch(a -> a.startsWith("output-dir=") && a.contains("testforge-console-generate"));
        assertThat(argv).anyMatch(a -> a.startsWith("model-baseline-dir=") && a.endsWith("generated-tests"));
        assertThat(audit()).contains("\"action\":\"generate-preview\"");
    }

    @Test
    void applyWritesThePreviewAndNeverTheTeamsFiles() throws IOException {
        ConsoleGenerate.Pending preview = generate.preview(request("tasks", "python-pytest", false));

        Map<String, Object> written = generate.apply(preview.id());

        Path tests = project.resolve("generated-tests/tasks/python-pytest");
        assertThat(written).containsEntry("dir", "generated-tests/tasks");
        assertThat(Files.readString(tests.resolve("conftest.py"))).isEqualTo("conftest the team changed\n");
        assertThat(Files.readString(tests.resolve("tests/test_tasks.py"))).contains("def test_tasks");
        assertThat(Files.readString(project.resolve("generated-tests/tasks/test-model.json"))).isEqualTo("model v2\n");
        assertThat(tests.resolve("generated/wiremock/mappings/old.json")).doesNotExist();
        assertThat(tests.resolve("generated/wiremock/mappings/a.json")).exists();
        assertThat(tests.resolve("build")).doesNotExist();
        assertThat(written.get("kept")).isEqualTo(List.of("python-pytest/conftest.py"));
        assertThat(audit()).contains("\"action\":\"generate\"");
        assertThatThrownBy(() -> generate.apply(preview.id())).as("a preview is written once")
                .isInstanceOf(ConsoleGenerate.Refused.class).hasMessageContaining("preview the generation again");
    }

    @Test
    void aFileChangedSinceThePreviewStopsTheWholeWrite() throws IOException {
        ConsoleGenerate.Pending preview = generate.preview(request("tasks", "python-pytest", false));
        Path model = project.resolve("generated-tests/tasks/test-model.json");
        Files.writeString(model, "model the team edited\n");
        Map<String, String> before = tree();

        assertThatThrownBy(() -> generate.apply(preview.id()))
                .isInstanceOf(ConsoleGenerate.Refused.class).hasMessageContaining("changed since the preview");

        assertThat(tree()).isEqualTo(before);
        assertThat(audit()).contains("\"action\":\"generate-refused\"");
    }

    @Test
    void aGenerationWhoseCheckFailedIsShownButNotWritten() throws IOException {
        fake(false, 1);
        ConsoleGenerate.Pending preview = generate.preview(request("tasks", "python-pytest", false));
        Map<String, String> before = tree();

        assertThat(preview.writable()).isFalse();
        assertThatThrownBy(() -> generate.apply(preview.id()))
                .isInstanceOf(ConsoleGenerate.Refused.class).hasMessageContaining("check failed");
        assertThat(tree()).isEqualTo(before);
    }

    @Test
    void everyScenarioDraftIsShownAndABlockedOneSaysWhy() throws IOException {
        assertThat(generate.preview(request("tasks", "python-pytest", false)).details().get("scenarios"))
                .as("no drafts configured").isEqualTo(List.of());
        Path script = project.resolve("bin/testgen.sh");
        Files.writeString(script, Files.readString(script).replace("\"changes\":[]", "\"changes\":[],\"scenarios\":["
                + "{\"id\":\"foreign-read\",\"status\":\"needs_review\",\"chain\":\"scenario.foreign-read\","
                + "\"calls\":[\"POST /tasks\",\"GET /tasks/{id}\"],\"notes\":[]},"
                + "{\"id\":\"no-cleanup\",\"status\":\"blocked\",\"chain\":null,\"calls\":[],"
                + "\"notes\":[\"needs a cleanup\"]}]"));

        Object shown = generate.preview(request("tasks", "python-pytest", false)).details().get("scenarios");

        assertThat(new ObjectMapper().valueToTree(shown).toString()).isEqualTo("["
                + "{\"id\":\"foreign-read\",\"status\":\"needs_review\",\"test\":true,"
                + "\"calls\":[\"POST /tasks\",\"GET /tasks/{id}\"],\"notes\":[]},"
                + "{\"id\":\"no-cleanup\",\"status\":\"blocked\",\"test\":false,\"calls\":[],"
                + "\"notes\":[\"needs a cleanup\"]}]");
    }

    @Test
    void aGenerationThatMadeNothingDeletesNothingAndSaysWhy() throws IOException {
        Path script = project.resolve("bin/testgen.sh");
        Files.writeString(script, "#!/bin/sh\necho '{\"specs\":[{\"spec\":\"tasks\",\"review\":null,\"needs\":0,"
                + "\"failure\":\"the scenario drafts could not be used\",\"changes\":[],\"emits\":[]}]}'\nexit 1\n");
        Map<String, String> before = tree();

        ConsoleGenerate.Pending preview = generate.preview(request("tasks", "python-pytest", false));

        assertThat(preview.changes()).as("the project's generated files stay").isEmpty();
        assertThat(preview.details()).containsEntry("failure", "the scenario drafts could not be used");
        assertThat(preview.writable()).isFalse();
        assertThatThrownBy(() -> generate.apply(preview.id()))
                .isInstanceOf(ConsoleGenerate.Refused.class).hasMessageContaining("nothing was generated");
        assertThat(tree()).isEqualTo(before);
    }

    @Test
    void theRequestNamesOnlyASpecOfTheFileAndATargetPerKindFromTheList() throws IOException {
        assertRefused(request("other", "python-pytest", false), 422, "spec is one of tasks");
        assertRefused(request("tasks", "ruby-rspec", false), 422, "api is one of");
        assertRefused(request("tasks", "python-pytest", "yes"), 422, "load is true or false");
        assertRefused(request("tasks", null, false), 422, "choose an API target");
        assertRefused(request("../x", "python-pytest", false), 422, "spec is one of");
        use(null);
        assertRefused(request("tasks", "python-pytest", false), 409, "forge.console.testgen-command");
        use("bin/missing.sh");
        assertRefused(request("tasks", "python-pytest", false), 409, "no bin/missing.sh in the project");
        assertThat(project.resolve("bin/argv.txt")).doesNotExist();
    }

    @Test
    void anOutputDirOutsideTheProjectIsRefused(@TempDir Path elsewhere) throws IOException {
        Files.writeString(project.resolve("testgen.yml"), CONFIG.replace("generated-tests", "../outside"));
        assertThat(generate.state()).containsEntry("present", false);
        assertRefused(request("tasks", "python-pytest", false), 422, "outside the project");

        Files.writeString(project.resolve("testgen.yml"), CONFIG.replace("generated-tests", "linked"));
        Files.createSymbolicLink(project.resolve("linked"), elsewhere);
        assertRefused(request("tasks", "python-pytest", false), 422, "a place outside the project");
        try (Stream<Path> files = Files.list(elsewhere)) {
            assertThat(files).isEmpty();
        }
    }

    @Test
    void oneThingAtATime() {
        busy.acquire("job hello");

        assertRefused(request("tasks", "python-pytest", false), 409, "the console is busy: job hello");

        busy.release("job hello");
    }

    @Test
    void theStateListsTheSpecsTheKindsAndWhereItWrites() {
        Map<String, Object> state = generate.state();

        assertThat(state).containsEntry("present", true).containsEntry("command", true)
                .containsEntry("outputDir", "generated-tests").containsEntry("configFile", "testgen.yml");
        assertThat(state.get("specs")).isEqualTo(List.of(Map.of("id", "tasks", "location", "file:openapi/tasks.yaml")));
        assertThat(String.valueOf(state.get("kinds"))).contains("k6-load").contains("typescript-playwright");
    }

    private void assertRefused(Map<String, Object> request, int status, String message) {
        assertThatThrownBy(() -> generate.preview(request)).isInstanceOfSatisfying(ConsoleGenerate.Refused.class,
                e -> {
                    assertThat(e.status()).isEqualTo(status);
                    assertThat(e.getMessage()).contains(message);
                });
    }

    private String audit() throws IOException {
        return Files.readString(properties.resolve(properties.auditFile()));
    }

    /** Every file of the project but the audit log and the fake command's own notes. */
    private Map<String, String> tree() throws IOException {
        try (Stream<Path> files = Files.walk(project)) {
            return files.filter(Files::isRegularFile)
                    .filter(f -> !f.startsWith(project.resolve("build")) && !f.startsWith(project.resolve("bin")))
                    .collect(Collectors.toMap(f -> project.relativize(f).toString(), f -> {
                        try {
                            return Files.readString(f);
                        } catch (IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    }));
        }
    }
}
