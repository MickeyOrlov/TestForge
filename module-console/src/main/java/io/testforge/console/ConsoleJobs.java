package io.testforge.console;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.boot.convert.DurationStyle;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * The jobs a project declares in {@code testforge.yml} — the only commands the
 * console can start. The file is code: reviewed in the repository like any
 * other. The console reads it and never writes it; no request can add a job,
 * change a command, a target or a budget.
 *
 * <pre>
 * jobs:
 *   example-tests:
 *     title: Example tests
 *     kind: gradle                 # gradle | quality | security-audit | load | command
 *     command: ["./gradlew", "--no-daemon", ":example-tests:test"]   # a list: never a shell line
 *     environment: local
 *     traffic: none                # none | passive | active; load and security-audit must say
 *     targets: []                  # hosts it sends traffic to; required unless traffic is none
 *     timeout: 30m                 # default 30m, at most 6h
 *     workdir: .                   # inside the project
 *     env: { CI: "true" }          # added to the console's own environment
 *     run:                         # read by `testforge run &lt;job&gt;` (module-run); the console only checks it
 *       upstream: http://localhost:8080   # one of targets: the recording proxy forwards there and nowhere else
 *       junit: [build/test-results]       # JUnit XML the command writes, relative to workdir
 *       har: [test-results]               # HAR files of browser tests, relative to workdir; needs upstream
 *       settings: testforge-run.yml       # forge.api-discovery, forge.contract-guard, forge.security.passive
 * </pre>
 */
public final class ConsoleJobs {

    public enum Traffic { NONE, PASSIVE, ACTIVE }

    /**
     * @param run how {@code testforge run} records the job, or {@code null} when the file says nothing
     */
    public record Job(String id, String title, String kind, List<String> command, String environment,
                      Traffic traffic, List<String> targets, Duration timeout, String workdir,
                      Map<String, String> env, String description, Run run) {
    }

    /**
     * What {@code testforge run} needs beyond the command.
     *
     * @param upstream the one target the recording proxy forwards to, or {@code null} for no proxy
     * @param junit    where the command writes JUnit XML, relative to the job's workdir
     * @param har      where the command leaves the HAR files of its browser tests, relative to the job's workdir;
     *                 empty for none
     * @param settings a {@code forge.*} YAML file, relative to the project, or {@code null}
     */
    public record Run(String upstream, List<String> junit, List<String> har, String settings) {
    }

    /** What the file declared; a job with a problem is left out and the problem listed. */
    public record Catalog(String file, boolean present, List<Job> jobs, List<String> problems) {

        public Optional<Job> job(String id) {
            return jobs.stream().filter(j -> j.id().equals(id)).findFirst();
        }
    }

    static final Set<String> KINDS = Set.of("gradle", "quality", "security-audit", "load", "command");
    static final Set<String> KEYS = Set.of("title", "kind", "command", "environment", "traffic", "targets",
            "timeout", "workdir", "env", "description", "run");
    static final Set<String> RUN_KEYS = Set.of("upstream", "junit", "har", "settings");
    static final List<String> DEFAULT_JUNIT = List.of("build/test-results");
    static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}");
    static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(30);
    static final Duration MAX_TIMEOUT = Duration.ofHours(6);

    private ConsoleJobs() {
    }

    /** The jobs of the project in {@code root}, from its {@code testforge.yml}. */
    public static Catalog read(Path root) {
        return read(ConsoleProperties.of(root.toString()));
    }

    static Catalog read(ConsoleProperties properties) {
        Path file = properties.resolve(properties.jobsFile());
        String shown = properties.jobsFile();
        if (!Files.isRegularFile(file)) {
            return new Catalog(shown, false, List.of(), List.of());
        }
        Object root;
        try {
            LoaderOptions options = new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            options.setMaxAliasesForCollections(10);
            root = new Yaml(new SafeConstructor(options)).load(Files.readString(file));
        } catch (IOException | RuntimeException e) {
            return new Catalog(shown, true, List.of(), List.of(shown + " is not readable YAML: " + firstLine(e)));
        }
        List<String> problems = new ArrayList<>();
        List<Job> jobs = new ArrayList<>();
        if (!(root instanceof Map<?, ?> top) || !(top.get("jobs") instanceof Map<?, ?> declared)) {
            return new Catalog(shown, true, List.of(), List.of(shown + " has no jobs: map"));
        }
        for (var entry : declared.entrySet()) {
            String id = String.valueOf(entry.getKey());
            try {
                jobs.add(job(id, entry.getValue(), properties));
            } catch (IllegalArgumentException e) {
                problems.add(id + ": " + e.getMessage());
            }
        }
        return new Catalog(shown, true, List.copyOf(jobs), List.copyOf(problems));
    }

    private static Job job(String id, Object value, ConsoleProperties properties) {
        if (!ID.matcher(id).matches()) {
            throw new IllegalArgumentException("an id is lower-case letters, digits and dashes");
        }
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("not a map");
        }
        for (Object key : map.keySet()) {
            if (!KEYS.contains(String.valueOf(key))) {
                throw new IllegalArgumentException("unknown key " + key);
            }
        }
        String kind = text(map, "kind", null);
        if (kind == null || !KINDS.contains(kind)) {
            throw new IllegalArgumentException("kind is one of " + String.join(", ", KINDS.stream().sorted().toList()));
        }
        if (!(map.get("command") instanceof List<?> raw) || raw.isEmpty()) {
            throw new IllegalArgumentException("command is a non-empty list of arguments, never a shell line");
        }
        List<String> command = new ArrayList<>();
        for (Object argument : raw) {
            if (!(argument instanceof String s) || s.isBlank()) {
                throw new IllegalArgumentException("every command argument is a non-blank string");
            }
            command.add(s);
        }
        String trafficText = text(map, "traffic", null);
        if (trafficText == null && (kind.equals("load") || kind.equals("security-audit"))) {
            throw new IllegalArgumentException("a " + kind + " job says its traffic: none, passive or active");
        }
        Traffic traffic;
        try {
            traffic = trafficText == null ? Traffic.NONE : Traffic.valueOf(trafficText.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("traffic is none, passive or active");
        }
        List<String> targets = new ArrayList<>();
        if (map.get("targets") instanceof List<?> list) {
            list.forEach(t -> targets.add(String.valueOf(t)));
        } else if (map.get("targets") != null) {
            throw new IllegalArgumentException("targets is a list");
        }
        if (traffic != Traffic.NONE && targets.isEmpty()) {
            throw new IllegalArgumentException("a job with " + trafficText + " traffic lists its targets");
        }
        Duration timeout;
        try {
            String raw2 = text(map, "timeout", null);
            timeout = raw2 == null ? DEFAULT_TIMEOUT : DurationStyle.detectAndParse(raw2);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("timeout is a duration such as 30m");
        }
        if (timeout.isNegative() || timeout.isZero() || timeout.compareTo(MAX_TIMEOUT) > 0) {
            throw new IllegalArgumentException("timeout is above zero and at most " + MAX_TIMEOUT.toHours() + "h");
        }
        String workdir = text(map, "workdir", ".");
        Path dir = properties.resolve(workdir);
        if (!dir.startsWith(properties.rootPath()) || !Files.isDirectory(dir)) {
            throw new IllegalArgumentException("workdir is a directory inside the project");
        }
        Map<String, String> env = new LinkedHashMap<>();
        if (map.get("env") instanceof Map<?, ?> vars) {
            vars.forEach((k, v) -> env.put(String.valueOf(k), String.valueOf(v)));
        } else if (map.get("env") != null) {
            throw new IllegalArgumentException("env is a map");
        }
        return new Job(id, text(map, "title", id), kind, List.copyOf(command), text(map, "environment", "local"),
                traffic, List.copyOf(targets), timeout, workdir, Map.copyOf(env), text(map, "description", null),
                run(map.get("run"), traffic, targets, properties));
    }

    private static Run run(Object value, Traffic traffic, List<String> targets, ConsoleProperties properties) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("run is a map");
        }
        for (Object key : map.keySet()) {
            if (!RUN_KEYS.contains(String.valueOf(key))) {
                throw new IllegalArgumentException("unknown key run." + key);
            }
        }
        String upstream = text(map, "upstream", null);
        if (upstream != null) {
            if (traffic == Traffic.NONE) {
                throw new IllegalArgumentException("a job with run.upstream sends traffic: passive or active");
            }
            java.net.URI uri = origin(upstream);
            if (uri == null || targets.stream().map(ConsoleJobs::origin).noneMatch(uri::equals)) {
                throw new IllegalArgumentException("run.upstream is an http(s) URL with the origin of one of targets");
            }
        }
        List<String> junit = workdirPaths(map, "junit");
        List<String> har = workdirPaths(map, "har");
        if (!har.isEmpty() && upstream == null) {
            throw new IllegalArgumentException("run.har needs run.upstream: only its calls are judged");
        }
        String settings = text(map, "settings", null);
        if (settings != null && !properties.resolve(settings).startsWith(properties.rootPath())) {
            throw new IllegalArgumentException("run.settings is a file inside the project");
        }
        return new Run(upstream, junit.isEmpty() ? DEFAULT_JUNIT : junit, har, settings);
    }

    private static List<String> workdirPaths(Map<?, ?> map, String key) {
        List<String> paths = new ArrayList<>();
        if (map.get(key) instanceof List<?> list) {
            list.forEach(entry -> paths.add(String.valueOf(entry)));
        } else if (map.get(key) != null) {
            throw new IllegalArgumentException("run." + key + " is a list");
        }
        for (String path : paths) {
            if (path.isBlank() || Path.of(path).isAbsolute() || Path.of(path).normalize().startsWith("..")) {
                throw new IllegalArgumentException("run." + key + " lists paths inside the job's workdir");
            }
        }
        return List.copyOf(paths);
    }

    /** Scheme, host and port of an http(s) URL, the port made explicit; {@code null} for anything else. */
    public static java.net.URI origin(String url) {
        try {
            java.net.URI uri = java.net.URI.create(url.strip());
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https") || uri.getHost() == null
                    || uri.getRawUserInfo() != null) {
                return null;
            }
            int port = uri.getPort() != -1 ? uri.getPort() : scheme.equals("https") ? 443 : 80;
            return new java.net.URI(scheme, null, uri.getHost().toLowerCase(Locale.ROOT), port, null, null, null);
        } catch (IllegalArgumentException | java.net.URISyntaxException e) {
            return null;
        }
    }

    private static String text(Map<?, ?> map, String key, String fallback) {
        Object value = map.get(key);
        return value == null || String.valueOf(value).isBlank() ? fallback : String.valueOf(value).strip();
    }

    private static String firstLine(Exception e) {
        String message = String.valueOf(e.getMessage());
        int newline = message.indexOf('\n');
        return newline < 0 ? message : message.substring(0, newline);
    }
}
