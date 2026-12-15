package io.testforge.console;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.StringReader;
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
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;

/**
 * Decisions as reviewed file changes: accept an issue, quarantine a test by
 * its failure fingerprint, promote the run to the baseline. Each is first a
 * preview — the unified diff of the one file it changes — and is written only
 * when the page confirms that preview, while the file is still as previewed.
 * The diff is the only effect: nothing is committed, nothing else is written
 * but the audit line.
 *
 * <p>An acceptance is a line added to {@code forge.quality.accepted} in the
 * project's quality configuration, in the form {@code module-quality} reads:
 * {@code "<dimension> <issue>[ @<fingerprint>]  # <reason>; owner <owner>, until <date>"}.
 * Reason, owner and expiry are required; the issue must be one the current
 * {@code quality.json} reports. The file is edited in place — a line inserted,
 * comments and layout kept — and parsed again: the change is written only if
 * the configuration is the same but for that one new entry.
 *
 * <p>The baseline is proposed by {@code testforge-quality baseline --to <temp>} itself: it reads the
 * project's real inputs — history and current baseline included — records nothing, writes the
 * would-be baseline to the temporary file and says where the real one lives. The console shows how
 * that file would change and replaces only it.
 */
public class ConsoleDecisions implements org.springframework.beans.factory.DisposableBean {

    public enum Kind { ACCEPT, QUARANTINE, BASELINE }

    /** Why a decision was not previewed or written; the message is safe to show. */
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

    /** A previewed change, waiting for the page to confirm it. */
    public record Pending(String id, Kind kind, Path file, String name, String hashBefore, byte[] after, String diff,
                          Map<String, Object> details, Instant createdAt) {
    }

    static final Duration PREVIEW_TTL = Duration.ofMinutes(15);
    static final Duration BASELINE_TIMEOUT = Duration.ofMinutes(10);
    static final int KEEP_PREVIEWS = 20;
    static final Pattern OWNER = Pattern.compile("[A-Za-z0-9@][A-Za-z0-9._@/-]{0,63}");
    static final Pattern FINGERPRINT = Pattern.compile("[0-9a-f]{12}");
    static final Pattern ENTRY_FINGERPRINT = Pattern.compile("^(.*?)\\s+@([0-9a-f]{12})$");
    static final Pattern UNTIL = Pattern.compile("\\buntil\\s+(\\d{4}-\\d{2}-\\d{2})");
    static final Pattern FACT_FINGERPRINT = Pattern.compile("\\[fingerprint ([0-9a-f]{12})]$");

    private final ConsoleProperties properties;
    private final ConsoleFiles files;
    private final ConsoleAudit audit;
    private final ConsoleBusy busy;
    private final Clock clock;
    private final Map<String, Pending> pending = new LinkedHashMap<>();
    private volatile Process baseline;

    public ConsoleDecisions(ConsoleProperties properties, ConsoleFiles files, ConsoleAudit audit, ConsoleBusy busy,
                            Clock clock) {
        this.properties = properties;
        this.files = files;
        this.audit = audit;
        this.busy = busy;
        this.clock = clock;
    }

    /** Stopping the console stops a baseline preview's process too. */
    @Override
    public void destroy() {
        Process running = baseline;
        if (running != null && running.isAlive()) {
            JobRunner.kill(running);
        }
    }

    // ---------------------------------------------------------------- state

    /** What the page needs to offer decisions: the config, its accepted entries, fingerprints, limits. */
    public Map<String, Object> state() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("configFile", properties.qualityConfig());
        out.put("maxAcceptDays", properties.maxAcceptDays());
        out.put("baselineCommand", properties.qualityCommand() != null);
        out.put("fingerprints", fingerprints(files.quality().orElse(null)));
        Path config = configPath();
        if (config == null || !Files.isRegularFile(config)) {
            out.put("present", false);
            out.put("problem", "no " + properties.qualityConfig() + " in the project: decisions edit forge.quality "
                    + "there (forge.console.quality-config names another file)");
            out.put("accepted", List.of());
            return out;
        }
        out.put("present", true);
        try {
            Located located = locate(Files.readString(config));
            LocalDate today = LocalDate.now(clock);
            List<Map<String, Object>> accepted = new ArrayList<>();
            for (String entry : located.accepted()) {
                Parsed parsed = parse(entry);
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("entry", entry);
                e.put("key", parsed.key());
                e.put("fingerprint", parsed.fingerprint());
                e.put("reason", parsed.reason());
                e.put("until", parsed.until() == null ? null : parsed.until().toString());
                e.put("expired", parsed.until() != null && parsed.until().isBefore(today));
                accepted.add(e);
            }
            out.put("accepted", accepted);
        } catch (Refused | IOException e) {
            out.put("problem", e.getMessage());
            out.put("accepted", List.of());
        }
        return out;
    }

    // ---------------------------------------------------------------- preview

    /**
     * The change a decision would make, as a diff; nothing is written. Not under the lock: a baseline
     * preview runs a process for minutes, and other previews and writes go on meanwhile.
     */
    public Pending preview(Map<String, Object> request) {
        Kind kind;
        try {
            kind = Kind.valueOf(String.valueOf(request.get("kind")).toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw refused(400, "kind is accept, quarantine or baseline", request);
        }
        Pending preview = kind == Kind.BASELINE ? previewBaseline() : previewAcceptance(kind, request);
        synchronized (this) {
            expire();
            pending.put(preview.id(), preview);
            while (pending.size() > KEEP_PREVIEWS) {
                pending.remove(pending.keySet().iterator().next());
            }
        }
        audit.record("decision-preview", details(preview, Map.of()));
        return preview;
    }

    private Pending previewAcceptance(Kind kind, Map<String, Object> request) {
        Path config = configPath();
        if (config == null || !Files.isRegularFile(config)) {
            throw refused(409, "no " + properties.qualityConfig() + " in the project to record the decision in",
                    request);
        }
        config = realTarget(config, properties.qualityConfig());
        String dimension = text(request, "dimension");
        String issue = text(request, "issue");
        String reason = text(request, "reason");
        String owner = text(request, "owner");
        String untilText = text(request, "until");
        JsonNode quality = files.quality().orElseThrow(() -> refused(409,
                "no quality.json: a decision is about an issue the current run reports", request));
        JsonNode dim = null;
        for (JsonNode d : quality.path("dimensions")) {
            if (d.path("name").asText().equals(dimension)) {
                dim = d;
            }
        }
        boolean reported = false;
        if (dim != null) {
            for (JsonNode i : dim.path("issues")) {
                reported |= i.asText().equals(issue);
            }
        }
        if (!reported) {
            throw refused(422, "the current quality.json reports no issue " + dimension + " " + issue, request);
        }
        if (issue.contains(" #") || issue.contains("\n") || !issue.equals(issue.strip().replaceAll("\\s+", " "))) {
            throw refused(422, "this issue key cannot be written as an accepted entry", request);
        }
        String fingerprint = null;
        if (kind == Kind.QUARANTINE) {
            if (!dimension.equals("functional")) {
                throw refused(422, "a quarantine pins a failed test: functional issues only", request);
            }
            fingerprint = fingerprints(quality).get(issue);
            if (fingerprint == null) {
                throw refused(422, "quality.json lists no failure fingerprint for " + issue
                        + "; accept it without one instead", request);
            }
        }
        if (reason.length() < 3 || reason.length() > 200 || reason.contains("#") || reason.chars().anyMatch(c -> c < 32)
                || UNTIL.matcher(reason).find() || Pattern.compile("\\bowner\\s").matcher(reason).find()) {
            throw refused(422, "a reason is 3 to 200 characters, without '#', 'owner …' or 'until …'", request);
        }
        if (!OWNER.matcher(owner).matches()) {
            throw refused(422, "an owner is a team or person name: letters, digits and . _ @ / -", request);
        }
        LocalDate until;
        try {
            until = LocalDate.parse(untilText);
        } catch (DateTimeParseException e) {
            throw refused(422, "until is a date, YYYY-MM-DD", request);
        }
        LocalDate today = LocalDate.now(clock);
        if (!until.isAfter(today) || until.isAfter(today.plusDays(properties.maxAcceptDays()))) {
            throw refused(422, "until is after today and at most " + properties.maxAcceptDays() + " days away", request);
        }
        String key = dimension + " " + issue + (fingerprint == null ? "" : " @" + fingerprint);
        String entry = key + "  # " + reason.strip() + "; owner " + owner + ", until " + until;
        String before;
        try {
            before = Files.readString(config);
        } catch (IOException e) {
            throw refused(409, "could not read " + properties.qualityConfig(), request);
        }
        Located located = locate(before);
        for (String existing : located.accepted()) {
            Parsed parsed = parse(existing);
            String existingKey = parsed.key() + (parsed.fingerprint() == null ? "" : " @" + parsed.fingerprint());
            if (existingKey.equals(key) && (parsed.until() == null || !parsed.until().isBefore(today))) {
                throw refused(409, "already accepted: " + existing, request);
            }
        }
        String after = append(before, located, entry);
        verify(before, after, entry);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("entry", entry);
        details.put("dimension", dimension);
        details.put("issue", issue);
        details.put("fingerprint", fingerprint);
        details.put("owner", owner);
        details.put("until", until.toString());
        details.put("reason", reason.strip());
        return new Pending(UUID.randomUUID().toString(), kind, config, properties.qualityConfig(), sha(before),
                after.getBytes(StandardCharsets.UTF_8), TextDiff.unified(properties.qualityConfig(), before, after),
                details, clock.instant());
    }

    private Pending previewBaseline() {
        String command = properties.qualityCommand();
        if (command == null) {
            throw refused(409, "set forge.console.quality-command to testforge-quality to promote a baseline", Map.of());
        }
        // a path is the project's; a bare name is a file in the project if there is one, else looked up on PATH
        boolean onPath = !command.contains("/") && !command.contains("\\")
                && !Files.isRegularFile(properties.resolve(command));
        if (!onPath && !Files.isRegularFile(properties.resolve(command))) {
            throw refused(409, "no " + command + " in the project: forge.console.quality-command names testforge-quality",
                    Map.of());
        }
        Path config = configPath();
        if (config == null || !Files.isRegularFile(config)) {
            throw refused(409, "no " + properties.qualityConfig() + " in the project", Map.of());
        }
        String holder = "baseline preview";
        if (!busy.acquire(holder)) {
            throw refused(409, "the console is busy: " + busy.holder() + "; promote the baseline after it", Map.of());
        }
        Path temp = null;
        Process process = null;
        try {
            temp = Files.createTempDirectory("testforge-console-baseline");
            Path proposal = temp.resolve("baseline.json");
            List<String> argv = List.of(onPath ? command : properties.resolve(command).toString(), "baseline",
                    "--config", config.toString(), "--to", proposal.toString(),
                    "--set", "output-dir=" + temp.resolve("out"));
            process = new ProcessBuilder(argv).directory(properties.rootPath().toFile())
                    .redirectErrorStream(true).start();
            baseline = process;
            Deque<String> output = new ArrayDeque<>();
            Process started = process;
            Thread reader = new Thread(() -> drain(started, output), "testforge-console-baseline");
            reader.setDaemon(true);
            reader.start();
            if (!process.waitFor(BASELINE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                throw refused(504, "testforge-quality baseline took longer than " + BASELINE_TIMEOUT.toMinutes()
                        + " minutes", Map.of());
            }
            reader.join(5000);
            String answer;
            synchronized (output) {
                answer = output.stream().filter(l -> l.startsWith("{\"baselineFile\"")).reduce((a, b) -> b).orElse(null);
            }
            if (process.exitValue() != 0 || answer == null || !Files.isRegularFile(proposal)) {
                throw refused(422, "testforge-quality baseline proposed no baseline (exit " + process.exitValue()
                        + "): " + String.join(" | ", lastLines(output, 3))
                        + (process.exitValue() == 64 ? " — it needs testforge-quality with baseline --to" : ""), Map.of());
            }
            JsonNode said = new com.fasterxml.jackson.databind.ObjectMapper().readTree(answer);
            String baselineName = said.path("baselineFile").asText();
            Path target = realTarget(properties.resolve(baselineName), "the baseline file " + baselineName);
            String shown = properties.rootPath().toRealPath().relativize(target).toString();
            String after = Files.readString(proposal);
            String before = Files.isRegularFile(target) ? Files.readString(target) : "";
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("baselineFile", shown);
            details.put("runId", said.path("runId").isNull() ? null : said.path("runId").asText());
            return new Pending(UUID.randomUUID().toString(), Kind.BASELINE, target, shown,
                    Files.isRegularFile(target) ? sha(before) : null, after.getBytes(StandardCharsets.UTF_8),
                    TextDiff.unified(shown, before, after), details, clock.instant());
        } catch (IOException e) {
            throw refused(500, "could not run testforge-quality baseline: " + e.getMessage(), Map.of());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw refused(500, "interrupted", Map.of());
        } finally {
            // every way out — a timeout, an interrupt, a failure after start — ends the process before its
            // temporary directory goes
            if (process != null && process.isAlive()) {
                JobRunner.kill(process);
            }
            baseline = null;
            busy.release(holder);
            deleteTree(temp);
        }
    }

    // ---------------------------------------------------------------- apply

    /** Writes a previewed change, if its file is still as it was previewed. */
    public synchronized Map<String, Object> apply(String id) {
        expire();
        Pending preview = pending.remove(id);
        if (preview == null) {
            throw refused(404, "no preview " + id + ": preview the decision again", Map.of());
        }
        String now;
        try {
            now = Files.isRegularFile(preview.file()) ? sha(Files.readString(preview.file())) : null;
        } catch (IOException e) {
            throw refused(409, "could not read " + preview.name(), Map.of());
        }
        if (!Objects.equals(now, preview.hashBefore())) {
            audit.record("decision-refused", details(preview, Map.of("reason", "changed since the preview")));
            throw refused(409, preview.name() + " changed since the preview: preview the decision again", Map.of());
        }
        try {
            Files.createDirectories(preview.file().getParent());
            Path temp = preview.file().resolveSibling("." + preview.file().getFileName() + ".console-" + id + ".tmp");
            Files.write(temp, preview.after());
            try {
                Files.move(temp, preview.file(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, preview.file(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw refused(500, "could not write " + preview.name() + ": " + e.getMessage(), Map.of());
        }
        audit.record("decision", details(preview, Map.of("sha256After",
                sha(new String(preview.after(), StandardCharsets.UTF_8)))));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("written", preview.name());
        out.put("kind", preview.kind().name());
        out.put("diff", preview.diff());
        out.putAll(preview.details());
        return out;
    }

    // ---------------------------------------------------------------- YAML

    /** The quality mapping of the config and what it holds, with the nodes' positions in the text. */
    record Located(MappingNode quality, NodeTuple acceptedTuple, List<String> accepted) {
    }

    Located locate(String text) {
        Node root;
        try {
            root = yaml().compose(new StringReader(text));
        } catch (RuntimeException e) {
            throw new Refused(422, properties.qualityConfig() + " is not a single YAML document: "
                    + firstLine(e.getMessage()));
        }
        MappingNode quality = null;
        if (root instanceof MappingNode top) {
            Node forge = value(top, "forge");
            if (forge instanceof MappingNode f && value(f, "quality") instanceof MappingNode q) {
                quality = q;
            } else if (value(top, "forge.quality") instanceof MappingNode q) {
                quality = q;
            }
        }
        if (quality == null) {
            throw new Refused(422, properties.qualityConfig() + " has no forge.quality mapping");
        }
        if (quality.getFlowStyle() == DumperOptions.FlowStyle.FLOW) {
            throw new Refused(422, "forge.quality is written inline ({…}): make it a block mapping first");
        }
        NodeTuple accepted = tuple(quality, "accepted");
        List<String> values = new ArrayList<>();
        if (accepted != null) {
            Node v = accepted.getValueNode();
            if (v instanceof SequenceNode seq) {
                for (Node item : seq.getValue()) {
                    if (!(item instanceof ScalarNode s)) {
                        throw new Refused(422, "forge.quality.accepted holds something other than text");
                    }
                    values.add(s.getValue());
                }
            } else if (!(v instanceof ScalarNode s && s.getValue().isEmpty())) {
                throw new Refused(422, "forge.quality.accepted is not a list");
            }
        }
        return new Located(quality, accepted, List.copyOf(values));
    }

    /** {@code text} with {@code entry} added as the last item of forge.quality.accepted, layout kept. */
    /** A SnakeYAML mark counts code points; a Java string counts UTF-16 units. */
    private static int at(String text, org.yaml.snakeyaml.error.Mark mark) {
        return text.offsetByCodePoints(0, Math.min(mark.getIndex(), text.codePointCount(0, text.length())));
    }

    /** The column of {@code mark} in UTF-16 units of its own line. */
    private static int column(String text, org.yaml.snakeyaml.error.Mark mark) {
        int index = at(text, mark);
        int lineStart = text.lastIndexOf('\n', Math.max(0, index - 1)) + 1;
        return index - lineStart;
    }

    static String append(String text, Located located, String entry) {
        String nl = text.contains("\r\n") ? "\r\n" : "\n";
        String item = "- " + quote(entry);
        NodeTuple accepted = located.acceptedTuple();
        if (accepted != null && accepted.getValueNode() instanceof SequenceNode seq) {
            if (seq.getFlowStyle() == DumperOptions.FlowStyle.FLOW) {
                if (!seq.getValue().isEmpty()) {
                    throw new Refused(422, "forge.quality.accepted is written inline ([…]): make it a block list first");
                }
                int start = at(text, seq.getStartMark());
                int end = at(text, seq.getEndMark());
                String indent = " ".repeat(column(text, accepted.getKeyNode().getStartMark()) + 2);
                return stripTrailingSpaces(text.substring(0, start)) + nl + indent + item + text.substring(end);
            }
            Node first = seq.getValue().getFirst();
            String firstLine = line(text, at(text, first.getStartMark()));
            int dash = firstLine.lastIndexOf('-', column(text, first.getStartMark()) - 1);
            if (dash < 0) {
                throw new Refused(422, "could not find where forge.quality.accepted's items start");
            }
            Node last = seq.getValue().getLast();
            int at = endOfLine(text, Math.max(at(text, last.getStartMark()), at(text, last.getEndMark()) - 1));
            return text.substring(0, at) + nl + " ".repeat(dash) + item + text.substring(at);
        }
        if (accepted != null) {
            int at = endOfLine(text, at(text, accepted.getKeyNode().getStartMark()));
            String indent = " ".repeat(column(text, accepted.getKeyNode().getStartMark()) + 2);
            return text.substring(0, at) + nl + indent + item + text.substring(at);
        }
        List<NodeTuple> tuples = located.quality().getValue();
        String keyIndent = " ".repeat(column(text, tuples.getFirst().getKeyNode().getStartMark()));
        Node lastValue = tuples.getLast().getValueNode();
        int end = at(text, lastValue.getEndMark());
        while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) {
            end--;
        }
        int at = endOfLine(text, Math.max(at(text, lastValue.getStartMark()), end - 1));
        return text.substring(0, at) + nl + keyIndent + "accepted:" + nl + keyIndent + "  " + item
                + text.substring(at);
    }

    /** The edited config is the old one plus exactly {@code entry} in accepted, or the change is refused. */
    void verify(String before, String after, String entry) {
        List<String> expected = new ArrayList<>(locate(before).accepted());
        expected.add(entry);
        if (!locate(after).accepted().equals(expected)) {
            throw new Refused(500, "could not add the entry to " + properties.qualityConfig() + " safely: nothing written");
        }
        Object a = withoutAccepted(yaml().load(before));
        Object b = withoutAccepted(yaml().load(after));
        if (!Objects.equals(a, b)) {
            throw new Refused(500, "the edit would change more than forge.quality.accepted: nothing written");
        }
    }

    @SuppressWarnings("unchecked")
    private static Object withoutAccepted(Object root) {
        if (root instanceof Map<?, ?> top) {
            Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) top);
            Object forge = copy.get("forge");
            if (forge instanceof Map<?, ?> f && f.get("quality") instanceof Map<?, ?> q) {
                Map<String, Object> quality = new LinkedHashMap<>((Map<String, Object>) q);
                quality.remove("accepted");
                Map<String, Object> forgeCopy = new LinkedHashMap<>((Map<String, Object>) f);
                forgeCopy.put("quality", quality);
                copy.put("forge", forgeCopy);
            } else if (copy.get("forge.quality") instanceof Map<?, ?> q) {
                Map<String, Object> quality = new LinkedHashMap<>((Map<String, Object>) q);
                quality.remove("accepted");
                copy.put("forge.quality", quality);
            }
            return copy;
        }
        return root;
    }

    static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    // ---------------------------------------------------------------- helpers

    record Parsed(String key, String fingerprint, String reason, LocalDate until) {
    }

    static Parsed parse(String entry) {
        String[] parts = entry.split(" #", 2);
        String head = parts[0].strip().replaceAll("\\s+", " ");
        String reason = parts.length == 2 ? parts[1].strip() : null;
        Matcher fp = ENTRY_FINGERPRINT.matcher(head);
        LocalDate until = null;
        if (reason != null) {
            Matcher m = UNTIL.matcher(reason);
            if (m.find()) {
                try {
                    until = LocalDate.parse(m.group(1));
                } catch (DateTimeParseException e) {
                    until = null;
                }
            }
        }
        return fp.matches() ? new Parsed(fp.group(1), fp.group(2), reason, until) : new Parsed(head, null, reason, until);
    }

    /** Failed test id to its fingerprint, from the functional dimension's facts. */
    static Map<String, String> fingerprints(JsonNode quality) {
        Map<String, String> out = new LinkedHashMap<>();
        if (quality == null) {
            return out;
        }
        for (JsonNode d : quality.path("dimensions")) {
            if (!d.path("name").asText().equals("functional")) {
                continue;
            }
            for (JsonNode issue : d.path("issues")) {
                String id = issue.asText();
                for (JsonNode fact : d.path("facts")) {
                    String text = fact.asText();
                    String prefix = "failed: " + id;
                    String rest = text.startsWith(prefix) ? text.substring(prefix.length()) : null;
                    // exactly what QualityAssessor writes after the id: an id that merely starts another is not it
                    if (rest != null && (rest.isEmpty() || rest.startsWith(" — ") || rest.startsWith(" [error]")
                            || rest.startsWith(" [fingerprint "))) {
                        Matcher m = FACT_FINGERPRINT.matcher(text);
                        if (m.find()) {
                            out.put(id, m.group(1));
                        }
                    }
                }
            }
        }
        return out;
    }

    private Path configPath() {
        if (properties.qualityConfig() == null) {
            return null;
        }
        Path config = properties.resolve(properties.qualityConfig());
        return config.startsWith(properties.rootPath()) ? config : null;
    }

    /**
     * The file a write really changes: links followed, so a linked {@code quality.yml} is edited where it
     * lives rather than replaced by a copy — and refused when that is outside the project.
     */
    Path realTarget(Path file, String what) {
        try {
            Path root = properties.rootPath().toRealPath();
            Path existing = file.normalize();
            Path rest = existing.getFileSystem().getPath("");
            while (existing != null && !Files.exists(existing)) {
                rest = existing.getFileName().resolve(rest);
                existing = existing.getParent();
            }
            if (existing == null) {
                throw new Refused(422, what + " is outside the project");
            }
            Path real = existing.toRealPath().resolve(rest).normalize();
            if (!real.startsWith(root)) {
                throw new Refused(422, what + " is, or links to, a file outside the project");
            }
            return real;
        } catch (IOException e) {
            throw new Refused(409, "could not resolve " + what + ": " + e.getMessage());
        }
    }

    private Refused refused(int status, String message, Map<String, Object> request) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("kind", String.valueOf(request.get("kind")));
        fields.put("reason", message);
        audit.record("decision-refused", fields);
        return new Refused(status, message);
    }

    private static Map<String, Object> details(Pending preview, Map<String, Object> extra) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("preview", preview.id());
        fields.put("kind", preview.kind().name());
        fields.put("file", preview.name());
        fields.put("sha256Before", preview.hashBefore());
        preview.details().forEach((k, v) -> {
            if (v != null && !k.equals("reason")) {
                fields.put(k, v);
            }
        });
        fields.putAll(extra);
        return fields;
    }

    private void expire() {
        Instant oldest = clock.instant().minus(PREVIEW_TTL);
        pending.values().removeIf(p -> p.createdAt().isBefore(oldest));
    }

    private static Yaml yaml() {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(10);
        return new Yaml(new SafeConstructor(options));
    }

    private static NodeTuple tuple(MappingNode map, String key) {
        for (NodeTuple t : map.getValue()) {
            if (t.getKeyNode() instanceof ScalarNode k && k.getValue().equals(key)) {
                return t;
            }
        }
        return null;
    }

    private static Node value(MappingNode map, String key) {
        NodeTuple t = tuple(map, key);
        return t == null ? null : t.getValueNode();
    }

    private static String line(String text, int index) {
        int start = text.lastIndexOf('\n', Math.max(0, index - 1)) + 1;
        int end = endOfLine(text, index);
        return text.substring(start, end).replace("\r", "");
    }

    private static int endOfLine(String text, int index) {
        int end = text.indexOf('\n', Math.min(Math.max(index, 0), text.length()));
        if (end < 0) {
            return text.length();
        }
        return end > 0 && text.charAt(end - 1) == '\r' ? end - 1 : end;
    }

    private static String stripTrailingSpaces(String text) {
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == ' ') {
            end--;
        }
        return text.substring(0, end);
    }

    private static String text(Map<String, Object> request, String key) {
        Object value = request.get(key);
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static void drain(Process process, Deque<String> output) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(),
                StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                synchronized (output) {
                    output.addLast(line);
                    while (output.size() > 50) {
                        output.removeFirst();
                    }
                }
            }
        } catch (IOException ignored) {
            // the process ended; what was read is enough to explain a failure
        }
    }

    private static List<String> lastLines(Deque<String> output, int n) {
        synchronized (output) {
            List<String> all = output.stream().filter(l -> !l.isBlank()).toList();
            return all.subList(Math.max(0, all.size() - n), all.size());
        }
    }

    private static void deleteTree(Path dir) {
        if (dir == null) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // a temporary file the system cleans up
                }
            });
        } catch (IOException ignored) {
            // nothing more to remove
        }
    }

    static String sha(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String firstLine(String message) {
        String m = String.valueOf(message);
        int nl = m.indexOf('\n');
        return nl < 0 ? m : m.substring(0, nl);
    }

    Optional<Pending> pending(String id) {
        return Optional.ofNullable(pending.get(id));
    }
}
