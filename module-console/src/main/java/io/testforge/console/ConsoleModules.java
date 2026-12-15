package io.testforge.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * The catalog of TestForge modules ({@code modules.json}) set against the
 * project: which modules its build files depend on, and which {@code forge.*}
 * settings its configuration files hold. Read-only, like {@link ConsoleFiles}.
 *
 * <p>Settings are shown, never changed. A value whose key looks like a secret
 * is hidden, and a URL loses its user information, so the page never shows a
 * credential a configuration file holds.
 */
public class ConsoleModules {

    private static final Logger log = LoggerFactory.getLogger(ConsoleModules.class);

    static final String CATALOG = "modules.json";
    static final int MAX_DEPTH = 6;
    static final int MAX_FILES = 20_000;
    static final int MAX_VALUE = 200;
    static final String HIDDEN = "(hidden)";

    static final Set<String> SKIPPED_DIRS = Set.of("build", "target", "out", "bin", "node_modules", "generated");
    static final Set<String> BUILD_FILES = Set.of("build.gradle", "build.gradle.kts", "pom.xml", "libs.versions.toml");
    static final Pattern CONFIG_FILE = Pattern.compile("application(-[A-Za-z0-9_.-]+)?\\.(ya?ml|properties)");
    static final Pattern SECRET_KEY =
            Pattern.compile("(?i)(pass|secret|token|credential|private|api-?key|cookie|auth-?header|signature)");
    static final Pattern USER_INFO = Pattern.compile("(?<=://)[^/@\\s]+@");
    /** {@code core} is too common a word: only its coordinates or project path count. */
    static final Pattern CORE =
            Pattern.compile("io\\.testforge[:.]core(?![\\w-])|[\"']:core[\"']|<artifactId>core</artifactId>");

    private final ConsoleProperties properties;
    private final ObjectMapper mapper;
    private final JsonNode catalog;

    public ConsoleModules(ConsoleProperties properties, ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
        try (InputStream in = ConsoleModules.class.getResourceAsStream(CATALOG)) {
            if (in == null) {
                throw new IllegalStateException(CATALOG + " is missing from the console");
            }
            this.catalog = mapper.readTree(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** One project setting under {@code forge.}, as shown. */
    record Setting(String key, String value, String file) {
    }

    /** Every module of the catalog with what the project's files say about it. */
    public ObjectNode modules() {
        Scan scan = scan();
        Map<String, List<String>> declaredIn = new LinkedHashMap<>();
        for (Map.Entry<String, String> build : scan.buildFiles().entrySet()) {
            for (JsonNode module : catalog.path("modules")) {
                String id = module.path("id").asText();
                if (mentions(build.getValue(), id)) {
                    declaredIn.computeIfAbsent(id, k -> new ArrayList<>()).add(build.getKey());
                }
            }
        }
        Map<String, List<Setting>> byModule = new LinkedHashMap<>();
        List<Setting> unmatched = new ArrayList<>();
        for (Setting setting : settings(scan.configFiles())) {
            String owner = owner(setting.key());
            if (owner == null) {
                unmatched.add(setting);
            } else {
                byModule.computeIfAbsent(owner, k -> new ArrayList<>()).add(setting);
            }
        }

        ObjectNode out = mapper.createObjectNode();
        ArrayNode modules = out.putArray("modules");
        for (JsonNode entry : catalog.path("modules")) {
            ObjectNode module = entry.deepCopy();
            String id = module.path("id").asText();
            module.put("readme", catalog.path("readmeBase").asText() + id + "/README.md");
            List<String> files = declaredIn.getOrDefault(id, List.of());
            module.put("used", !files.isEmpty());
            ArrayNode declared = module.putArray("declaredIn");
            files.forEach(declared::add);
            module.set("settings", settingsJson(byModule.getOrDefault(id, List.of())));
            modules.add(module);
        }
        out.set("unmatchedSettings", settingsJson(unmatched));
        ObjectNode scanned = out.putObject("scanned");
        ArrayNode builds = scanned.putArray("buildFiles");
        scan.buildFiles().keySet().forEach(builds::add);
        ArrayNode configs = scanned.putArray("configFiles");
        scan.configFiles().keySet().forEach(configs::add);
        scanned.put("truncated", scan.truncated());
        return out;
    }

    /** The catalog as shipped, for checks. */
    JsonNode catalog() {
        return catalog;
    }

    private ArrayNode settingsJson(List<Setting> settings) {
        ArrayNode array = mapper.createArrayNode();
        for (Setting setting : settings) {
            ObjectNode node = array.addObject();
            node.put("key", setting.key());
            node.put("value", setting.value());
            node.put("file", setting.file());
        }
        return array;
    }

    static boolean mentions(String text, String id) {
        if ("core".equals(id)) {
            return CORE.matcher(text).find();
        }
        return Pattern.compile("(?<![\\w-])" + Pattern.quote(id) + "(?![\\w-])").matcher(text).find();
    }

    /** The module whose longest prefix the key falls under, or null. */
    private String owner(String key) {
        String owner = null;
        int longest = -1;
        for (JsonNode module : catalog.path("modules")) {
            for (JsonNode prefix : module.path("prefixes")) {
                String p = prefix.asText();
                if ((key.equals(p) || key.startsWith(p + ".") || key.startsWith(p + "[")) && p.length() > longest) {
                    owner = module.path("id").asText();
                    longest = p.length();
                }
            }
        }
        return owner;
    }

    // ---------- reading the project ----------

    private record Scan(Map<String, String> buildFiles, Map<String, String> configFiles, boolean truncated) {
    }

    private Scan scan() {
        Path root = properties.rootPath();
        Map<String, String> builds = new TreeMap<>();
        Map<String, String> configs = new TreeMap<>();
        boolean[] truncated = {false};
        int[] seen = {0};
        if (!Files.isDirectory(root)) {
            return new Scan(builds, configs, false);
        }
        try {
            Files.walkFileTree(root, EnumSet.noneOf(FileVisitOption.class), MAX_DEPTH, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                    if (!dir.equals(root) && (name.startsWith(".") || SKIPPED_DIRS.contains(name))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (++seen[0] > MAX_FILES) {
                        truncated[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    if (!attrs.isRegularFile() || attrs.size() > properties.maxFileBytes()) {
                        return FileVisitResult.CONTINUE;
                    }
                    String name = file.getFileName().toString();
                    if (BUILD_FILES.contains(name)) {
                        read(root, file, builds);
                    } else if (CONFIG_FILE.matcher(name).matches() && file.getParent() != null
                            && "resources".equals(file.getParent().getFileName().toString())) {
                        read(root, file, configs);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException e) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.warn("Could not read the project under {}: {}", root, e.getMessage());
        }
        Path quality = properties.resolve(properties.qualityConfig());
        try {
            if (Files.isRegularFile(quality, LinkOption.NOFOLLOW_LINKS) && Files.size(quality) <= properties.maxFileBytes()) {
                read(root, quality, configs);
            }
        } catch (IOException e) {
            // gone between the two calls: nothing to show
        }
        return new Scan(builds, configs, truncated[0]);
    }

    private static void read(Path root, Path file, Map<String, String> into) {
        try {
            into.put(relative(root, file), Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            // unreadable or not UTF-8: not a file the console can say anything about
        }
    }

    private static String relative(Path root, Path file) {
        Path abs = file.toAbsolutePath().normalize();
        Path base = root.toAbsolutePath().normalize();
        return (abs.startsWith(base) ? base.relativize(abs) : abs.getFileName()).toString().replace('\\', '/');
    }

    private static List<Setting> settings(Map<String, String> files) {
        List<Setting> settings = new ArrayList<>();
        for (Map.Entry<String, String> file : files.entrySet()) {
            Map<String, Object> flat = new LinkedHashMap<>();
            try {
                if (file.getKey().endsWith(".properties")) {
                    Properties props = new Properties();
                    props.load(new StringReader(file.getValue()));
                    props.stringPropertyNames().stream().sorted().forEach(k -> flat.put(k, props.getProperty(k)));
                } else {
                    LoaderOptions options = new LoaderOptions();
                    options.setAllowDuplicateKeys(true);
                    options.setMaxAliasesForCollections(50);
                    for (Object document : new Yaml(new SafeConstructor(options)).loadAll(file.getValue())) {
                        flatten("", document, flat);
                    }
                }
            } catch (IOException | RuntimeException e) {
                continue;
            }
            for (Map.Entry<String, Object> entry : flat.entrySet()) {
                if (entry.getKey().startsWith("forge.") || entry.getKey().startsWith("forge[")) {
                    settings.add(new Setting(entry.getKey(), shown(entry.getKey(), entry.getValue()), file.getKey()));
                }
            }
        }
        return settings;
    }

    private static void flatten(String prefix, Object value, Map<String, Object> into) {
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                flatten(prefix.isEmpty() ? key : prefix + "." + key, entry.getValue(), into);
            }
        } else if (value instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                flatten(prefix + "[" + i + "]", list.get(i), into);
            }
        } else if (!prefix.isEmpty()) {
            into.put(prefix, value);
        }
    }

    static String shown(String key, Object value) {
        if (SECRET_KEY.matcher(key).find()) {
            return HIDDEN;
        }
        String text = value == null ? "" : String.valueOf(value);
        text = USER_INFO.matcher(text).replaceAll("…@");
        return text.length() > MAX_VALUE ? text.substring(0, MAX_VALUE) + "…" : text;
    }
}
