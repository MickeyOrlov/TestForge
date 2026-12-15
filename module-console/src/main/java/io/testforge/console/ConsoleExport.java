package io.testforge.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The read-only views as one HTML file, for a CI artifact: the page, its style
 * and script inlined, and every answer the views ask for embedded as JSON. It
 * opens from disk with no server and makes no request at all: its Content
 * Security Policy allows only its own inline script and style by hash, and no
 * connection.
 *
 * <p>The answers are the ones the console serves, read the same way
 * ({@link ConsoleFiles}, {@link ConsoleModules}, {@link ConsoleJobs}). Nothing
 * can be started or decided from the export: the page hides those controls and
 * has nowhere to send them. Artifacts are embedded judged runs first, newest
 * runs next, until {@code maxBytes}; one left out says so where it is opened.
 */
public class ConsoleExport {

    static final String UI = "ui/";
    static final String DATA_ID = "testforge-export";
    static final int MAX_RUNS = 200;
    static final long DEFAULT_MAX_BYTES = 25L * 1024 * 1024;

    private static final Pattern HISTORY_EXPORT =
            Pattern.compile("(?m)^export\\s+(?:async\\s+)?(?:function\\*?|const|let|class)\\s+([A-Za-z_$][\\w$]*)");
    private static final String HISTORY_IMPORT = "import * as H from \"./history.js\";";
    private static final String STYLE_LINK = "<link rel=\"stylesheet\" href=\"/ui/app.css\">";
    private static final String SCRIPT_TAG = "<script type=\"module\" src=\"/ui/app.js\"></script>";

    private final ConsoleProperties properties;
    private final ConsoleFiles files;
    private final ConsoleModules modules;
    private final ObjectMapper mapper;
    private final Clock clock;

    public ConsoleExport(ConsoleProperties properties, ObjectMapper mapper, Clock clock) {
        this.properties = properties;
        this.mapper = mapper;
        this.clock = clock;
        this.files = new ConsoleFiles(properties, mapper);
        this.modules = new ConsoleModules(properties, mapper);
    }

    /** What an export holds. */
    public record Result(Path file, int answers, int artifacts, int leftOut, long bytes) {
    }

    /** Writes the export to {@code to}, replacing it; the parent directories are created. */
    public Result write(Path to, long maxBytes) throws IOException {
        ObjectNode data = data(maxBytes);
        String html = page(data);
        Path target = to.toAbsolutePath().normalize();
        Files.createDirectories(target.getParent());
        Path temp = Files.createTempFile(target.getParent(), ".console-", ".html");
        try {
            Files.writeString(temp, html, StandardCharsets.UTF_8);
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
        return new Result(target, data.path("api").size(), data.path("artifacts").asInt(), data.path("left").asInt(),
                Files.size(target));
    }

    /** The embedded data: {@code exportedAt}, {@code project}, and {@code api} keyed by the path the page asks for. */
    ObjectNode data(long maxBytes) {
        ObjectNode data = mapper.createObjectNode();
        data.put("exportedAt", clock.instant().toString());
        Path name = properties.rootPath().getFileName();
        data.put("project", name == null ? properties.rootPath().toString() : name.toString());
        ObjectNode api = data.putObject("api");

        ObjectNode summary = files.summary();
        summary.put("root", data.path("project").asText());
        api.set("/summary", summary);
        files.quality().ifPresent(q -> api.set("/quality", q));
        files.release().ifPresent(r -> api.set("/release", r));
        api.set("/history", files.history());
        ArrayNode runs = files.runs();
        api.set("/runs", runs);
        api.set("/modules", modules.modules());
        api.set("/jobs", jobs());

        List<String> dirs = new ArrayList<>();
        for (JsonNode run : runs) {
            if (dirs.size() >= MAX_RUNS) {
                break;
            }
            String dir = run.path("dir").asText();
            if (!run.path("unreadable").asBoolean()) {
                files.manifest(dir).ifPresent(m -> api.set("/runs/" + encode(dir), m));
                dirs.add(dir);
            }
        }

        long budget = maxBytes;
        int embedded = 0;
        int left = 0;
        for (String dir : judgedFirst(dirs, api.path("/quality"), runs)) {
            JsonNode manifest = api.path("/runs/" + encode(dir));
            for (JsonNode artifact : manifest.path("artifacts")) {
                if (!artifact.path("served").asBoolean()) {
                    continue;
                }
                ConsoleFiles.FileContent file;
                try {
                    file = files.artifact(dir, artifact.path("index").asInt());
                } catch (ConsoleFiles.Unavailable e) {
                    continue;
                }
                if (file.bytes().length > budget) {
                    left++;
                    continue;
                }
                budget -= file.bytes().length;
                api.set("/runs/" + encode(dir) + "/artifacts/" + artifact.path("index").asInt(), content(file));
                embedded++;
            }
        }
        data.put("artifacts", embedded);
        data.put("left", left);
        return data;
    }

    /** The jobs the project declares, as the console lists them, with no execution: an export runs nothing. */
    private ObjectNode jobs() {
        ConsoleJobs.Catalog catalog = ConsoleJobs.read(properties);
        ObjectNode out = mapper.createObjectNode();
        out.put("file", catalog.file());
        out.put("present", catalog.present());
        out.set("problems", mapper.valueToTree(catalog.problems()));
        out.set("jobs", mapper.valueToTree(catalog.jobs().stream().map(JobController::job).toList()));
        out.putArray("executions");
        return out;
    }

    /** The runs the quality report judged, then the rest newest first: the page reads the judged ones first too. */
    private static List<String> judgedFirst(List<String> dirs, JsonNode quality, ArrayNode runs) {
        Set<String> ordered = new LinkedHashSet<>();
        if (quality.hasNonNull("runId")) {
            Set<String> ids = new LinkedHashSet<>();
            for (String id : quality.path("runId").asText().split(",")) {
                ids.add(id.trim());
            }
            for (JsonNode run : runs) {
                String dir = run.path("dir").asText();
                if (dirs.contains(dir) && (ids.contains(dir) || ids.contains(run.path("runId").asText()))) {
                    ordered.add(dir);
                }
            }
        }
        ordered.addAll(dirs);
        return List.copyOf(ordered);
    }

    private JsonNode content(ConsoleFiles.FileContent file) {
        String text = new String(file.bytes(), StandardCharsets.UTF_8);
        if ("application/json".equals(file.mediaType())) {
            try {
                return mapper.readTree(text);
            } catch (IOException e) {
                // not JSON after all: shown as text, as the console would
            }
        }
        return mapper.getNodeFactory().textNode(text);
    }

    // ---------- the page ----------

    String page(ObjectNode data) {
        String index = resource("index.html");
        String style = resource("app.css");
        String script = script(resource("history.js"), resource("app.js"));
        if (!index.contains(STYLE_LINK) || !index.contains(SCRIPT_TAG)) {
            throw new IllegalStateException("index.html no longer links app.css and app.js as the export expects");
        }
        if (script.toLowerCase(Locale.ROOT).contains("</script") || style.toLowerCase(Locale.ROOT).contains("</style")) {
            throw new IllegalStateException("the page's own code closes its inline element");
        }
        String policy = "default-src 'none'; script-src '" + sha256(script) + "'; style-src '" + sha256(style)
                + "'; img-src data:; base-uri 'none'; form-action 'none'";
        String json;
        try {
            json = inlineJson(mapper.writeValueAsString(data));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return index
                .replace("<meta charset=\"utf-8\">", "<meta charset=\"utf-8\">\n  <meta http-equiv=\"Content-Security-Policy\""
                        + " content=\"" + policy + "\">")
                .replace(STYLE_LINK, "<style>" + style + "</style>")
                .replace(SCRIPT_TAG, "<script type=\"application/json\" id=\"" + DATA_ID + "\">" + json + "</script>\n  "
                        + "<script type=\"module\">" + script + "</script>");
    }

    /** {@code history.js} wrapped as the object {@code app.js} imports it as, then {@code app.js} without the import. */
    static String script(String history, String app) {
        if (!app.contains(HISTORY_IMPORT)) {
            throw new IllegalStateException("app.js no longer imports history.js as the export expects");
        }
        List<String> names = new ArrayList<>();
        Matcher exported = HISTORY_EXPORT.matcher(history);
        while (exported.find()) {
            names.add(exported.group(1));
        }
        if (names.isEmpty()) {
            throw new IllegalStateException("history.js exports nothing the export can find");
        }
        String body = history.replaceAll("(?m)^export\\s+", "");
        if (Pattern.compile("(?m)^\\s*(export|import)\\b").matcher(body).find()) {
            throw new IllegalStateException("history.js has an import or export the export cannot inline");
        }
        String wrapped = "const H = Object.freeze((() => {\n" + body + "\nreturn { " + String.join(", ", names)
                + " };\n})());\n";
        return wrapped + app.replace(HISTORY_IMPORT, "");
    }

    /** JSON safe inside a script element: no {@code <}, {@code >} or {@code &} as themselves, no line separators. */
    static String inlineJson(String json) {
        return json.replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026")
                .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
    }

    /** {@code encodeURIComponent}, as the page builds the paths it asks for. */
    static String encode(String text) {
        StringBuilder out = new StringBuilder();
        for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || "-_.!~*'()".indexOf(c) >= 0) {
                out.append((char) c);
            } else {
                out.append('%').append(String.format("%02X", c));
            }
        }
        return out.toString();
    }

    private static String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return "sha256-" + Base64.getEncoder().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String resource(String name) {
        try (InputStream in = ConsoleExport.class.getResourceAsStream(UI + name)) {
            if (in == null) {
                throw new IllegalStateException(UI + name + " is missing from the console");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
