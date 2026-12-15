package io.testforge.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What the console shows, read from the files the modules wrote — as plain
 * JSON, never through another module's classes, so a module that is not
 * used just leaves its view empty. Read-only: nothing here writes a file.
 *
 * <p>An artifact is served only when a run's {@code manifest.json} lists it
 * and its file resolves inside that run directory (or, through its
 * {@code location}, inside the project); symbolic links are followed before
 * that check. HTML is never served: it would run on the console's origin.
 */
public class ConsoleFiles {

    private static final Logger log = LoggerFactory.getLogger(ConsoleFiles.class);

    static final String MANIFEST = "manifest.json";
    static final String QUALITY = "quality.json";
    static final String RELEASE = "release.json";
    static final String HISTORY_PREFIX = "run-";

    /** Served extensions and their media types; anything else is listed, not served. */
    static final Map<String, String> MEDIA_TYPES = Map.ofEntries(
            Map.entry("json", "application/json"),
            Map.entry("sarif", "application/json"),
            Map.entry("ndjson", "text/plain"),
            Map.entry("md", "text/plain"),
            Map.entry("txt", "text/plain"),
            Map.entry("log", "text/plain"),
            Map.entry("prom", "text/plain"),
            Map.entry("csv", "text/plain"),
            Map.entry("toml", "text/plain"),
            Map.entry("yml", "text/plain"),
            Map.entry("yaml", "text/plain"),
            Map.entry("xml", "text/plain"));

    private final ConsoleProperties properties;
    private final ObjectMapper mapper;

    public ConsoleFiles(ConsoleProperties properties, ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
    }

    /** The served file of an artifact: its bytes and the media type it is served as. */
    public record FileContent(String mediaType, byte[] bytes) {
    }

    /** Why an artifact is not served; the message is safe to show. */
    public static class Unavailable extends RuntimeException {
        private final int status;

        Unavailable(int status, String message) {
            super(message);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    /** Where the console reads from, as configured, and what it found there. */
    public ObjectNode summary() {
        ObjectNode summary = mapper.createObjectNode();
        summary.put("root", properties.root());
        summary.put("qualityDir", properties.qualityDir());
        summary.put("runsDir", properties.runsDir());
        summary.put("historyDir", properties.historyDir());
        summary.put("quality", Files.isRegularFile(qualityDir().resolve(QUALITY)));
        summary.put("release", Files.isRegularFile(qualityDir().resolve(RELEASE)));
        summary.put("runs", runDirectories().size());
        summary.put("history", historyFiles().size());
        return summary;
    }

    /** {@code quality.json} of the last judged run. */
    public Optional<JsonNode> quality() {
        return readJson(qualityDir().resolve(QUALITY));
    }

    /** {@code release.json} of the last release check. */
    public Optional<JsonNode> release() {
        return readJson(qualityDir().resolve(RELEASE));
    }

    /**
     * The history entries oldest first, by {@code recordedAt} as an instant;
     * an unreadable entry is skipped and listed, never an error.
     */
    public ObjectNode history() {
        ArrayNode entries = mapper.createArrayNode();
        ArrayNode skipped = mapper.createArrayNode();
        List<JsonNode> found = new ArrayList<>();
        for (Path file : historyFiles()) {
            Optional<JsonNode> entry = readJson(file);
            Instant recorded = entry.map(e -> instant(e.path("recordedAt").asText(null))).orElse(null);
            if (entry.isEmpty() || recorded == null) {
                skipped.add(file.getFileName().toString());
            } else {
                found.add(entry.get());
            }
        }
        found.sort(Comparator.comparing(e -> instant(e.path("recordedAt").asText())));
        found.forEach(entries::add);
        ObjectNode history = mapper.createObjectNode();
        history.set("entries", entries);
        history.set("skipped", skipped);
        return history;
    }

    /** Every run with a manifest, newest first (run ids sort by time), with what it holds. */
    public ArrayNode runs() {
        ArrayNode runs = mapper.createArrayNode();
        for (Path dir : runDirectories()) {
            Optional<JsonNode> manifest = readJson(dir.resolve(MANIFEST));
            ObjectNode run = runs.addObject();
            run.put("dir", dir.getFileName().toString());
            if (manifest.isEmpty()) {
                run.put("unreadable", true);
                continue;
            }
            JsonNode root = manifest.get();
            run.put("runId", root.path("runId").asText(dir.getFileName().toString()));
            run.put("artifacts", root.path("artifacts").size());
            run.put("reportingProblems", root.path("reportingProblems").size());
            TreeSet<String> sources = new TreeSet<>();
            root.path("artifacts").forEach(a -> sources.add(a.path("source").asText()));
            ArrayNode list = run.putArray("sources");
            sources.forEach(list::add);
        }
        return runs;
    }

    /**
     * A run's manifest, each artifact marked {@code served} or with the
     * reason it is not, so the page never links to a file it cannot open.
     */
    public Optional<JsonNode> manifest(String run) {
        Path dir = runDirectory(run);
        if (dir == null) {
            return Optional.empty();
        }
        return readJson(dir.resolve(MANIFEST)).map(root -> {
            ObjectNode copy = root.deepCopy();
            int index = 0;
            for (JsonNode artifact : copy.path("artifacts")) {
                if (artifact instanceof ObjectNode node) {
                    node.put("index", index);
                    try {
                        locate(dir, artifact);
                        node.put("served", true);
                    } catch (Unavailable e) {
                        node.put("served", false);
                        node.put("unavailable", e.getMessage());
                    }
                }
                index++;
            }
            return copy;
        });
    }

    /** The file of the {@code index}-th artifact of a run's manifest. */
    public FileContent artifact(String run, int index) {
        Path dir = runDirectory(run);
        if (dir == null) {
            throw new Unavailable(404, "no run " + run);
        }
        JsonNode artifacts = readJson(dir.resolve(MANIFEST))
                .orElseThrow(() -> new Unavailable(404, "run " + run + " has no readable manifest"))
                .path("artifacts");
        if (index < 0 || index >= artifacts.size()) {
            throw new Unavailable(404, "run " + run + " has no artifact " + index);
        }
        Located file = locate(dir, artifacts.get(index));
        try {
            return new FileContent(file.mediaType(), Files.readAllBytes(file.path()));
        } catch (IOException e) {
            throw new Unavailable(404, "could not read the file");
        }
    }

    private record Located(Path path, String mediaType) {
    }

    private Located locate(Path runDir, JsonNode artifact) {
        Path file = null;
        String path = artifact.path("path").asText("");
        if (!path.isBlank()) {
            file = inside(runDir, runDir.resolve(path));
        }
        String location = artifact.path("metadata").path("location").asText("");
        if (file == null && !location.isBlank()) {
            file = inside(properties.rootPath(), properties.resolve(location));
        }
        if (file == null) {
            throw new Unavailable(404, "the file is not in the run directory or the project");
        }
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String mediaType = dot < 0 ? null : MEDIA_TYPES.get(name.substring(dot + 1).toLowerCase(Locale.ROOT));
        if (mediaType == null) {
            throw new Unavailable(415, "the console does not open ." + (dot < 0 ? "" : name.substring(dot + 1))
                    + " files; open it from the run directory");
        }
        try {
            if (Files.size(file) > properties.maxFileBytes()) {
                throw new Unavailable(413, "larger than " + properties.maxFileBytes() + " bytes");
            }
        } catch (IOException e) {
            throw new Unavailable(404, "could not read the file");
        }
        return new Located(file, mediaType);
    }

    /** The real file under {@code base}, or null when it is missing or resolves anywhere else. */
    private static Path inside(Path base, Path candidate) {
        try {
            if (!Files.isRegularFile(candidate) || !Files.isDirectory(base)) {
                return null;
            }
            Path real = candidate.toRealPath();
            return real.startsWith(base.toRealPath()) ? real : null;
        } catch (IOException e) {
            return null;
        }
    }

    /** A direct child of the runs directory holding a manifest, by its directory name; null otherwise. */
    private Path runDirectory(String run) {
        if (run == null || run.isBlank() || run.contains("/") || run.contains("\\") || run.startsWith(".")) {
            return null;
        }
        Path dir = runsDir().resolve(run).normalize();
        return dir.getParent().equals(runsDir()) && Files.isRegularFile(dir.resolve(MANIFEST)) ? dir : null;
    }

    private List<Path> runDirectories() {
        Path runs = runsDir();
        if (!Files.isDirectory(runs)) {
            return List.of();
        }
        try (Stream<Path> dirs = Files.list(runs)) {
            return dirs.filter(d -> Files.isRegularFile(d.resolve(MANIFEST)))
                    .sorted(Comparator.comparing((Path d) -> d.getFileName().toString()).reversed())
                    .toList();
        } catch (IOException e) {
            log.warn("Could not list the runs under {}: {}", runs, e.getMessage());
            return List.of();
        }
    }

    private List<Path> historyFiles() {
        Path dir = properties.resolve(properties.historyDir());
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(f -> f.getFileName().toString().startsWith(HISTORY_PREFIX)
                    && f.getFileName().toString().endsWith(".json")).sorted().toList();
        } catch (IOException e) {
            log.warn("Could not list the history under {}: {}", dir, e.getMessage());
            return List.of();
        }
    }

    private Path qualityDir() {
        return properties.resolve(properties.qualityDir());
    }

    private Path runsDir() {
        return properties.resolve(properties.runsDir());
    }

    private Optional<JsonNode> readJson(Path file) {
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            return Optional.of(mapper.readTree(file.toFile()));
        } catch (IOException e) {
            log.warn("Could not read {}: {}", file, e.getMessage());
            return Optional.empty();
        }
    }

    private static Instant instant(String text) {
        try {
            return text == null ? null : Instant.parse(text);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
