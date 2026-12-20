package io.testforge.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Generate: draft tests from one of the project's OpenAPI documents, as a reviewed change to the project's
 * generated-tests directory. First a preview — {@code testforge-testgen} runs into a temporary directory and the
 * page sees every file it would write, the diff of each, what changed for tests and each target's own check — then
 * the write, only of that preview and only while every file is still as it was previewed.
 *
 * <p>The console runs no generator of its own and depends on none: it runs the project's
 * {@code testforge-testgen} ({@code forge.console.testgen-command}) with the project's
 * {@code testgen.yml} ({@code forge.console.testgen-config}), and the request names only a spec of that file
 * and a target per kind from a fixed list. It writes only under {@code forge.testgen.output-dir} of that file,
 * inside the project, and never a file the team owns: a test or scaffold already there is kept as it is, as
 * {@code TestgenRunner} keeps it; only {@code test-model.json} and each target's {@code generated/} are replaced.
 * Nothing is committed.
 */
public class ConsoleGenerate implements org.springframework.beans.factory.DisposableBean {

    /** Why a generation was not previewed or written; the message is safe to show. */
    public static class Refused extends RuntimeException {
        private final int status;

        Refused(int status, String message) {
            super(message);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    /** What a write would do to one file of the generated project. */
    public enum Action { NEW, REPLACE, UNCHANGED, DELETE, KEPT }

    /** One file of a preview: its path under the spec's directory, what happens to it, as what it was seen. */
    public record Change(String path, Action action, String hashBefore, byte[] after) {
    }

    /** A previewed generation, waiting for the page to confirm it. */
    public record Pending(String id, String spec, List<String> targets, Path dir, String shownDir, List<Change> changes,
                          String diff, Map<String, Object> details, boolean writable, Instant createdAt) {
    }

    /** The kinds of test the page offers, each with its targets. */
    static final Map<String, List<String>> KINDS = Map.of(
            "api", List.of("java-junit", "python-pytest", "typescript-playwright"),
            "load", List.of("k6-load"));
    static final Duration PREVIEW_TTL = Duration.ofMinutes(15);
    static final Duration TIMEOUT = Duration.ofMinutes(10);
    static final int KEEP_PREVIEWS = 10;
    static final int MAX_FILES = 2000;
    static final long MAX_BYTES = 20L * 1024 * 1024;
    static final int MAX_DIFF_CHARS = 400_000;
    static final Pattern SPEC = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}");
    static final String MODEL = "test-model.json";
    /** Never copied: what a target's check or a tool leaves beside the sources. */
    private static final List<String> SKIPPED = List.of("build", "__pycache__", "node_modules", ".pytest_cache",
            ".ruff_cache");

    private final ConsoleProperties properties;
    private final ConsoleAudit audit;
    private final ConsoleBusy busy;
    private final Clock clock;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, Pending> pending = new LinkedHashMap<>();
    private volatile Process running;

    public ConsoleGenerate(ConsoleProperties properties, ConsoleAudit audit, ConsoleBusy busy, Clock clock) {
        this.properties = properties;
        this.audit = audit;
        this.busy = busy;
        this.clock = clock;
    }

    /** Stopping the console stops a generation's process too. */
    @Override
    public void destroy() {
        Process process = running;
        if (process != null && process.isAlive()) {
            JobRunner.kill(process);
        }
    }

    // ---------------------------------------------------------------- state

    /** What the page needs to offer a generation: the specs, the kinds and their targets, where it writes. */
    public Map<String, Object> state() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("configFile", properties.testgenConfig());
        out.put("command", properties.testgenCommand() != null);
        Map<String, Object> kinds = new LinkedHashMap<>();
        kinds.put("api", KINDS.get("api"));
        kinds.put("load", KINDS.get("load"));
        out.put("kinds", kinds);
        try {
            Config config = config();
            out.put("present", true);
            out.put("outputDir", config.shownDir());
            out.put("role", config.role());
            List<Map<String, Object>> specs = new ArrayList<>();
            config.specs().forEach((id, location) -> specs.add(Map.of("id", id, "location", location)));
            out.put("specs", specs);
        } catch (Refused e) {
            out.put("present", false);
            out.put("problem", e.getMessage());
            out.put("specs", List.of());
        }
        return out;
    }

    /** The project's testgen.yml as far as Generate reads it. */
    record Config(Path file, Map<String, String> specs, Path dir, String shownDir, String role) {
    }

    Config config() {
        Path file = properties.resolve(properties.testgenConfig());
        if (!file.startsWith(properties.rootPath()) || !Files.isRegularFile(file)) {
            throw new Refused(409, "no " + properties.testgenConfig() + " in the project: Generate reads "
                    + "forge.api-discovery.specs and forge.testgen there (forge.console.testgen-config names another file)");
        }
        Object root;
        try {
            LoaderOptions options = new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            options.setMaxAliasesForCollections(10);
            root = new Yaml(new SafeConstructor(options)).load(Files.readString(file));
        } catch (IOException | RuntimeException e) {
            throw new Refused(422, properties.testgenConfig() + " could not be read as YAML");
        }
        Map<String, String> specs = new TreeMap<>();
        if (at(root, "forge", "api-discovery", "specs") instanceof Map<?, ?> map) {
            map.forEach((id, spec) -> {
                if (spec instanceof Map<?, ?> s && s.get("location") instanceof String location
                        && SPEC.matcher(String.valueOf(id)).matches()) {
                    specs.put(String.valueOf(id), location);
                }
            });
        }
        if (specs.isEmpty()) {
            throw new Refused(422, properties.testgenConfig() + " lists no forge.api-discovery.specs to generate for");
        }
        Object output = at(root, "forge", "testgen", "output-dir");
        if (output == null) {
            output = at(root, "forge", "testgen", "outputDir");
        }
        String outputDir = output == null ? "build/testgen" : String.valueOf(output);
        Path dir = realInside(properties.resolve(outputDir), "forge.testgen.output-dir " + outputDir);
        Object role = at(root, "forge", "testgen", "role");
        return new Config(file, specs, dir, root().relativize(dir).toString(), role == null ? null : role.toString());
    }

    /** {@code forge: {testgen: …}}, {@code forge.testgen: …} or {@code forge: {testgen.output-dir: …}}. */
    private static Object at(Object node, String... keys) {
        if (keys.length == 0) {
            return node;
        }
        if (!(node instanceof Map<?, ?> map)) {
            return null;
        }
        for (int take = keys.length; take >= 1; take--) {
            String joined = String.join(".", java.util.Arrays.copyOfRange(keys, 0, take));
            if (map.containsKey(joined)) {
                Object found = at(map.get(joined), java.util.Arrays.copyOfRange(keys, take, keys.length));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- preview

    /** What a generation would write, file by file; nothing in the project is written. */
    public Pending preview(Map<String, Object> request) {
        Config config;
        try {
            config = config();
        } catch (Refused e) {
            throw refused(e.status(), e.getMessage(), request);
        }
        String spec = String.valueOf(request.get("spec"));
        if (!config.specs().containsKey(spec)) {
            throw refused(422, "spec is one of " + String.join(", ", config.specs().keySet()), request);
        }
        List<String> targets = new ArrayList<>();
        Object api = request.get("api");
        if (api != null && !String.valueOf(api).isBlank()) {
            if (!KINDS.get("api").contains(String.valueOf(api))) {
                throw refused(422, "api is one of " + String.join(", ", KINDS.get("api")), request);
            }
            targets.add(String.valueOf(api));
        }
        Object load = request.get("load");
        if (load != null && !(load instanceof Boolean)) {
            throw refused(422, "load is true or false", request);
        }
        if (Boolean.TRUE.equals(load)) {
            targets.add(KINDS.get("load").getFirst());
        }
        if (targets.isEmpty()) {
            throw refused(422, "choose an API target, the load target, or both", request);
        }
        String command = properties.testgenCommand();
        if (command == null) {
            throw refused(409, "set forge.console.testgen-command to testforge-testgen to generate tests", request);
        }
        // a path is the project's; a bare name is a file in the project if there is one, else looked up on PATH
        boolean onPath = !command.contains("/") && !command.contains("\\")
                && !Files.isRegularFile(properties.resolve(command));
        if (!onPath && !Files.isRegularFile(properties.resolve(command))) {
            throw refused(409, "no " + command + " in the project: forge.console.testgen-command names testforge-testgen",
                    request);
        }
        String holder = "test generation";
        if (!busy.acquire(holder)) {
            throw refused(409, "the console is busy: " + busy.holder() + "; generate after it", request);
        }
        Path temp = null;
        Process process = null;
        try {
            temp = Files.createTempDirectory("testforge-console-generate");
            Path out = temp.resolve("out");
            List<String> argv = List.of(onPath ? command : properties.resolve(command).toString(),
                    "--config", config.file().toString(),
                    "--set", "output-dir=" + out,
                    "--set", "specs=" + spec,
                    "--set", "targets=" + String.join(",", targets),
                    // the project's own model is what the new one is compared with: "what changed for tests"
                    "--set", "model-baseline-dir=" + config.dir(),
                    "--json");
            process = new ProcessBuilder(argv).directory(properties.rootPath().toFile()).redirectErrorStream(true)
                    .start();
            running = process;
            Deque<String> output = new ArrayDeque<>();
            Process started = process;
            Thread reader = new Thread(() -> drain(started, output), "testforge-console-generate");
            reader.setDaemon(true);
            reader.start();
            if (!process.waitFor(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                throw refused(504, "testforge-testgen took longer than " + TIMEOUT.toMinutes() + " minutes", request);
            }
            reader.join(5000);
            String answer;
            synchronized (output) {
                answer = output.stream().filter(l -> l.startsWith("{\"specs\"")).reduce((a, b) -> b).orElse(null);
            }
            int exit = process.exitValue();
            if ((exit != 0 && exit != 1) || answer == null) {
                throw refused(422, "testforge-testgen generated nothing (exit " + exit + "): "
                        + String.join(" | ", lastLines(output, 3)), request);
            }
            JsonNode report = mapper.readTree(answer).path("specs").path(0);
            Pending preview = compare(spec, targets, config, out.resolve(spec), report, exit == 0);
            synchronized (this) {
                expire();
                pending.put(preview.id(), preview);
                while (pending.size() > KEEP_PREVIEWS) {
                    pending.remove(pending.keySet().iterator().next());
                }
            }
            audit.record("generate-preview", fields(preview, Map.of()));
            return preview;
        } catch (IOException e) {
            throw refused(500, "could not run testforge-testgen: " + e.getMessage(), request);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw refused(500, "interrupted", request);
        } finally {
            // every way out ends the process before its temporary directory goes
            if (process != null && process.isAlive()) {
                JobRunner.kill(process);
            }
            running = null;
            busy.release(holder);
            deleteTree(temp);
        }
    }

    /** Each generated file against the project's: new, replaced, unchanged, the team's (kept), or stale (deleted). */
    private Pending compare(String spec, List<String> targets, Config config, Path generated, JsonNode report,
                            boolean healthy) throws IOException {
        Path dir = config.dir().resolve(spec).normalize();
        if (!dir.startsWith(config.dir())) {
            throw new Refused(422, "spec " + spec + " is not a directory name");
        }
        Map<String, byte[]> files = new TreeMap<>();
        long bytes = 0;
        if (Files.isDirectory(generated)) {
            try (Stream<Path> walk = Files.walk(generated)) {
                for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                    String path = generated.relativize(file).toString().replace('\\', '/');
                    if (skipped(path)) {
                        continue;
                    }
                    byte[] content = Files.readAllBytes(file);
                    bytes += content.length;
                    if (files.size() >= MAX_FILES || bytes > MAX_BYTES) {
                        throw new Refused(422, "the generation is larger than the console previews ("
                                + MAX_FILES + " files, " + MAX_BYTES / (1024 * 1024) + " MB): run testforge-testgen itself");
                    }
                    files.put(path, content);
                }
            }
        }
        List<Change> changes = new ArrayList<>();
        StringBuilder diff = new StringBuilder();
        int hidden = 0;
        for (Map.Entry<String, byte[]> file : files.entrySet()) {
            Path target = dir.resolve(file.getKey()).normalize();
            String before = Files.isRegularFile(target) ? sha(Files.readAllBytes(target)) : null;
            Action action;
            if (replaced(file.getKey())) {
                action = before == null ? Action.NEW
                        : before.equals(sha(file.getValue())) ? Action.UNCHANGED : Action.REPLACE;
            } else {
                action = before == null ? Action.NEW : Action.KEPT;
            }
            changes.add(new Change(file.getKey(), action, before, file.getValue()));
            if (action == Action.NEW || action == Action.REPLACE) {
                String old = before == null ? "" : Files.readString(target);
                hidden += appendDiff(diff, config.shownDir() + "/" + spec + "/" + file.getKey(), old,
                        new String(file.getValue(), StandardCharsets.UTF_8));
            }
        }
        // what a target's generated/ no longer holds goes: it is replaced as a whole on every generation
        for (String target : targets) {
            Path old = dir.resolve(target).resolve("generated");
            // a generation that made nothing (its failure says why) replaces nothing
            if (files.isEmpty() || !Files.isDirectory(old)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(old)) {
                for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                    String path = dir.relativize(file).toString().replace('\\', '/');
                    if (!files.containsKey(path)) {
                        changes.add(new Change(path, Action.DELETE, sha(Files.readAllBytes(file)), null));
                        hidden += appendDiff(diff, config.shownDir() + "/" + spec + "/" + path, Files.readString(file), "");
                    }
                }
            }
        }
        if (hidden > 0) {
            diff.append("… and ").append(hidden).append(" more file(s): the diff is longer than the console shows\n");
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("review", report.path("review").isMissingNode() ? null : report.path("review").asText(null));
        details.put("needs", report.path("needs").asInt());
        details.put("failure", report.path("failure").asText(null));
        details.put("changes", report.path("changes"));
        details.put("scenarios", scenarios(report));
        List<Map<String, Object>> emits = new ArrayList<>();
        for (JsonNode emit : report.path("emits")) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("target", emit.path("target").asText());
            e.put("checked", emit.path("compiled").isNull() ? null : emit.path("compiled").asBoolean());
            e.put("checks", emit.path("checks"));
            e.put("checkSkipped", emit.path("checkSkipped").asText(null));
            e.put("errors", emit.path("errors"));
            e.put("skipped", emit.path("skipped"));
            emits.add(e);
        }
        details.put("results", emits);
        Map<String, Long> counts = new TreeMap<>();
        changes.forEach(c -> counts.merge(c.action().name().toLowerCase(java.util.Locale.ROOT), 1L, Long::sum));
        details.put("counts", counts);
        return new Pending(UUID.randomUUID().toString(), spec, List.copyOf(targets), dir,
                config.shownDir() + "/" + spec, List.copyOf(changes), diff.toString(), details, healthy,
                clock.instant());
    }

    /** What became of each business scenario draft (forge.testgen.scenario-drafts), as testforge-testgen reported it. */
    private static List<Map<String, Object>> scenarios(JsonNode report) {
        List<Map<String, Object>> scenarios = new ArrayList<>();
        for (JsonNode scenario : report.path("scenarios")) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("id", scenario.path("id").asText());
            s.put("status", scenario.path("status").asText());
            s.put("test", scenario.hasNonNull("chain"));
            s.put("calls", scenario.path("calls"));
            s.put("notes", scenario.path("notes"));
            scenarios.add(s);
        }
        return scenarios;
    }

    /** {@code test-model.json} and every target's {@code generated/} are TestForge's; all else is the team's. */
    static boolean replaced(String path) {
        if (path.equals(MODEL)) {
            return true;
        }
        int slash = path.indexOf('/');
        return slash > 0 && path.startsWith("generated/", slash + 1);
    }

    private static boolean skipped(String path) {
        for (String part : path.split("/")) {
            if (SKIPPED.contains(part)) {
                return true;
            }
        }
        return false;
    }

    /** The diff of one file, or a count when the preview's diff is already as long as the console shows. */
    private static int appendDiff(StringBuilder diff, String name, String before, String after) {
        if (diff.length() > MAX_DIFF_CHARS) {
            return 1;
        }
        diff.append(TextDiff.unified(name, before, after));
        if (diff.length() > 0 && diff.charAt(diff.length() - 1) != '\n') {
            diff.append('\n');
        }
        return 0;
    }

    // ---------------------------------------------------------------- apply

    /** Writes a previewed generation, if every file it touches is still as it was previewed. */
    public synchronized Map<String, Object> apply(String id) {
        expire();
        Pending preview = pending.remove(id);
        if (preview == null) {
            throw refused(404, "no preview " + id + ": preview the generation again", Map.of());
        }
        if (!preview.writable()) {
            boolean nothing = preview.changes().isEmpty();
            audit.record("generate-refused", fields(preview, Map.of("reason",
                    nothing ? "nothing was generated" : "a target's check failed")));
            throw new Refused(409, nothing ? "nothing was generated: there is nothing to write"
                    : "a target's own check failed on this generation: it is not written");
        }
        Path dir = realInside(preview.dir(), preview.shownDir());
        for (Change change : preview.changes()) {
            if (change.action() == Action.KEPT || change.action() == Action.UNCHANGED) {
                continue;
            }
            Path target = realInside(dir.resolve(change.path()).normalize(), change.path());
            String now;
            try {
                now = Files.isRegularFile(target) ? sha(Files.readAllBytes(target)) : null;
            } catch (IOException e) {
                throw new Refused(409, "could not read " + change.path());
            }
            if (!Objects.equals(now, change.hashBefore())) {
                audit.record("generate-refused", fields(preview, Map.of("reason", change.path()
                        + " changed since the preview")));
                throw new Refused(409, preview.shownDir() + "/" + change.path()
                        + " changed since the preview: preview the generation again");
            }
        }
        List<String> written = new ArrayList<>();
        List<String> deleted = new ArrayList<>();
        List<String> kept = new ArrayList<>();
        try {
            for (Change change : preview.changes()) {
                Path target = dir.resolve(change.path()).normalize();
                switch (change.action()) {
                    case NEW, REPLACE -> {
                        Files.createDirectories(target.getParent());
                        Path temp = target.resolveSibling("." + target.getFileName() + ".console-" + id + ".tmp");
                        Files.write(temp, change.after());
                        try {
                            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                                    StandardCopyOption.ATOMIC_MOVE);
                        } catch (AtomicMoveNotSupportedException e) {
                            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                        }
                        written.add(change.path());
                    }
                    case DELETE -> {
                        Files.deleteIfExists(target);
                        deleted.add(change.path());
                    }
                    case KEPT -> kept.add(change.path());
                    case UNCHANGED -> {
                    }
                }
            }
        } catch (IOException e) {
            audit.record("generate-refused", fields(preview, Map.of("reason", "write failed", "written", written)));
            throw new Refused(500, "could not write the generation (" + written.size() + " file(s) written): "
                    + e.getMessage());
        }
        audit.record("generate", fields(preview, Map.of("written", written.size(), "deleted", deleted.size(),
                "kept", kept.size())));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dir", preview.shownDir());
        out.put("spec", preview.spec());
        out.put("targets", preview.targets());
        out.put("written", written);
        out.put("deleted", deleted);
        out.put("kept", kept);
        return out;
    }

    // ---------------------------------------------------------------- helpers

    /** {@code path} with links followed, refused unless it is inside the project. */
    Path realInside(Path path, String what) {
        try {
            Path root = root();
            Path existing = path.toAbsolutePath().normalize();
            Path rest = existing.getFileSystem().getPath("");
            while (existing != null && !Files.exists(existing)) {
                rest = existing.getFileName().resolve(rest);
                existing = existing.getParent();
            }
            if (existing == null) {
                throw new Refused(422, what + " is outside the project");
            }
            Path real = existing.toRealPath().resolve(rest).normalize();
            if (!real.startsWith(root) || real.equals(root)) {
                throw new Refused(422, what + " is, or links to, a place outside the project");
            }
            return real;
        } catch (IOException e) {
            throw new Refused(409, "could not resolve " + what + ": " + e.getMessage());
        }
    }

    private Path root() {
        try {
            return properties.rootPath().toRealPath();
        } catch (IOException e) {
            throw new Refused(409, "the project directory cannot be read");
        }
    }

    private Refused refused(int status, String message, Map<String, Object> request) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("spec", String.valueOf(request.get("spec")));
        fields.put("reason", message);
        audit.record("generate-refused", fields);
        return new Refused(status, message);
    }

    private static Map<String, Object> fields(Pending preview, Map<String, Object> extra) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("preview", preview.id());
        fields.put("spec", preview.spec());
        fields.put("targets", preview.targets());
        fields.put("dir", preview.shownDir());
        fields.put("counts", preview.details().get("counts"));
        fields.putAll(extra);
        return fields;
    }

    private void expire() {
        Instant oldest = clock.instant().minus(PREVIEW_TTL);
        pending.values().removeIf(p -> p.createdAt().isBefore(oldest));
    }

    private static void drain(Process process, Deque<String> output) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                synchronized (output) {
                    output.addLast(line);
                    while (output.size() > 200) {
                        // the report is one line, and the last: keep it and the newest diagnostics
                        output.removeFirst();
                    }
                }
            }
        } catch (IOException ignored) {
            // the process ended or was stopped; what was read is what there is
        }
    }

    private static List<String> lastLines(Deque<String> output, int n) {
        synchronized (output) {
            List<String> lines = new ArrayList<>(output);
            return lines.subList(Math.max(0, lines.size() - n), lines.size());
        }
    }

    private static void deleteTree(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException ignored) {
            // the temporary directory is the operating system's to clean if this fails
        }
    }

    static String sha(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
