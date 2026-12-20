package io.testforge.run;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.testforge.console.ConsoleJobs;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * The HAR files a job's browser tests wrote ({@code run.har}), turned into the exchanges the recording proxy
 * gives {@link TrafficAnalysis}: what a page calls directly is judged by the same producers.
 *
 * <p>A HAR is untrusted and secret: cookies, tokens, bodies. One file at a time is read into memory, up to
 * {@link #MAX_FILE_BYTES}, and dropped; nothing of it is written, copied, registered or logged — only the numbers
 * of {@link TestforgeRun.Har}. A file counts whole or not at all: one cut short gives no exchange.
 *
 * <p>An entry is judged when it is a call to {@code run.upstream} (its origin, under its base path) that the page
 * or the test made to the service, and that the proxy did not see:
 * <ul>
 *   <li><b>once, never twice</b> — a request the proxy forwarded has the proxy's own address, and where the HAR
 *       shows another one, its response carries {@link RecordingProxy#mark()}: both are left to the proxy;</li>
 *   <li>navigations, scripts, styles, images, fonts, frames and CORS preflights are the page's, not the API's;</li>
 *   <li>a response the test fulfilled itself, or the browser's cache gave, never came from the service.</li>
 * </ul>
 */
final class HarTraffic {

    static final long MAX_FILE_BYTES = 64L * 1024 * 1024;

    /** Chrome DevTools names the type; Playwright does not. */
    private static final Set<String> CALL_TYPES = Set.of("fetch", "xhr", "eventsource", "ping");
    private static final Pattern PAGE_ACCEPT = Pattern.compile("^(text/html|text/css|image/)");
    private static final Pattern PAGE_CONTENT = Pattern.compile("^(text/(html|css|javascript)"
            + "|application/(x-)?javascript|application/wasm|application/manifest\\+json|application/(x-)?font"
            + "|font/|image/|audio/|video/)");
    /** The service could not be reached — Chromium, Firefox, WebKit; a CORS or aborted request says otherwise. */
    private static final Pattern UNREACHABLE = Pattern.compile("CONNECTION_(REFUSED|RESET|CLOSED|FAILED|TIMED_OUT)"
            + "|NET_(RESET|TIMEOUT|INTERRUPT)|EMPTY_RESPONSE|ERR_TIMED_OUT|NAME_NOT_RESOLVED|UNKNOWN_HOST"
            + "|ADDRESS_UNREACHABLE|could not connect|connection was lost", Pattern.CASE_INSENSITIVE);
    private static final Pattern METHOD = Pattern.compile("[A-Za-z]{1,20}");

    private static final ObjectMapper MAPPER = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxStringLength((int) MAX_FILE_BYTES).build())
            .build());

    private final TrafficAnalysis analysis;
    private final String proxyMark;
    private final URI proxy;
    private final String upstream;
    private final URI service;
    private final String basePath;

    private int files;
    private final Map<String, Integer> leftOut = new TreeMap<>();
    private long judged;
    private long throughProxy;
    private long elsewhere;
    private long pageTraffic;
    private long answeredLocally;
    private long noResponse;

    private HarTraffic(String upstream, RecordingProxy proxy, TrafficAnalysis analysis) {
        this.analysis = analysis;
        this.proxyMark = proxy.mark();
        this.proxy = ConsoleJobs.origin(proxy.baseUrl());
        this.upstream = upstream.replaceAll("/+$", "");
        this.service = ConsoleJobs.origin(upstream);
        this.basePath = this.upstream.substring(endOfAuthority(this.upstream));
    }

    /**
     * Reads the HAR files the command wrote and hands their calls to {@code analysis}.
     *
     * @param declared the job's {@code run.har}, relative to {@code workdir}
     * @param proxy    the run's recording proxy; it may be closed already
     */
    static TestforgeRun.Har collect(Path workdir, List<String> declared, Instant notBefore, String upstream,
                         RecordingProxy proxy, TrafficAnalysis analysis) throws IOException {
        HarTraffic traffic = new HarTraffic(upstream, proxy, analysis);
        WrittenFiles.Found found = WrittenFiles.find(workdir, declared, ".har", notBefore);
        Path inside = workdir.toRealPath();
        Set<Path> seen = new HashSet<>();
        for (WrittenFiles.Written written : found.written()) {
            Path file;
            try {
                file = written.file().toRealPath();
            } catch (IOException e) {
                traffic.leaveOut("unreadable");
                continue;
            }
            if (!file.startsWith(inside)) {
                traffic.leaveOut("a link out of the job's workdir");
            } else if (seen.add(file)) {
                // two declared paths may hold the same file: it counts once
                traffic.read(file);
            }
        }
        return new TestforgeRun.Har(traffic.files, found.stale(), Map.copyOf(traffic.leftOut), traffic.judged,
                traffic.throughProxy, traffic.elsewhere, traffic.pageTraffic, traffic.answeredLocally,
                traffic.noResponse, analysis.withoutBody());
    }

    private void leaveOut(String reason) {
        leftOut.merge(reason, 1, Integer::sum);
    }

    private void read(Path file) {
        byte[] har;
        try (InputStream in = Files.newInputStream(file)) {
            har = in.readNBytes((int) MAX_FILE_BYTES + 1);
        } catch (IOException e) {
            leaveOut("unreadable");
            return;
        }
        if (har.length > MAX_FILE_BYTES) {
            leaveOut("larger than " + MAX_FILE_BYTES / 1024 / 1024 + " MiB");
            return;
        }
        try {
            // the whole file first: an entry is judged only when the HAR is complete
            entries(har, HarTraffic::requireEntry);
            entries(har, this::judge);
            files++;
        } catch (IOException | IllegalArgumentException e) {
            // never the parser's message: it quotes the file
            leaveOut("not a complete HAR");
        }
    }

    /** Streams {@code log.entries}: one entry at a time as a tree. */
    private static void entries(byte[] har, Consumer<JsonNode> entries) throws IOException {
        boolean found = false;
        try (JsonParser parser = MAPPER.getFactory().createParser(har)) {
            require(parser.nextToken() == JsonToken.START_OBJECT);
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                boolean log = parser.currentName().equals("log");
                JsonToken value = parser.nextToken();
                if (!log) {
                    parser.skipChildren();
                    continue;
                }
                require(value == JsonToken.START_OBJECT);
                while (parser.nextToken() == JsonToken.FIELD_NAME) {
                    boolean list = parser.currentName().equals("entries");
                    value = parser.nextToken();
                    if (!list) {
                        parser.skipChildren();
                        continue;
                    }
                    require(value == JsonToken.START_ARRAY && !found);
                    found = true;
                    while (parser.nextToken() != JsonToken.END_ARRAY) {
                        entries.accept(MAPPER.readTree(parser));
                    }
                }
            }
            require(found && parser.nextToken() == null);
        }
    }

    private static void requireEntry(JsonNode entry) {
        require(entry != null && METHOD.matcher(entry.at("/request/method").asText()).matches()
                && entry.at("/request/url").isTextual() && entry.at("/response/status").isNumber());
    }

    private static void require(boolean holds) {
        if (!holds) {
            throw new IllegalArgumentException();
        }
    }

    private void judge(JsonNode entry) {
        JsonNode request = entry.get("request");
        JsonNode response = entry.get("response");
        String url = request.get("url").asText();
        int path = endOfAuthority(url);
        URI origin = ConsoleJobs.origin(url.substring(0, path));
        Map<String, List<String>> received = headers(response);
        if (proxy.equals(origin) || received.getOrDefault(RecordingProxy.MARK, List.of()).contains(proxyMark)) {
            throughProxy++;
            return;
        }
        String full = url.substring(path).replaceAll("[?#].*$", "");
        if (!service.equals(origin) || !full.equals(basePath) && !full.startsWith(basePath + "/")) {
            elsewhere++;
            return;
        }
        String method = request.get("method").asText().toUpperCase(Locale.ROOT);
        Map<String, List<String>> sent = headers(request);
        if (pageTraffic(entry, method, sent, received)) {
            pageTraffic++;
            return;
        }
        JsonNode content = response.path("content");
        int status = response.get("status").asInt();
        if (entry.path("_wasFulfilled").asBoolean() || entry.has("_fromCache")
                // nothing came over the wire, yet there is a body
                || response.path("_transferSize").asLong(-1) == 0 && content.path("size").asLong() > 0) {
            answeredLocally++;
            return;
        }
        if (status <= 0 && !unreachable(entry, response)) {
            noResponse++;
            return;
        }
        String relative = full.substring(basePath.length());
        String body = status <= 0 ? null : body(method, status, content);
        judged++;
        analysis.take(new TrafficAnalysis.Exchange(method, upstream + relative, relative.isEmpty() ? "/" : relative,
                status <= 0 ? -1 : status, received, body,
                sent.containsKey("Authorization") || sent.containsKey("Cookie"), first(sent, "Origin"),
                Math.max(0, Math.round(entry.path("time").asDouble()))));
    }

    /**
     * Whether the page itself asked — a navigation, a script, an image — and not code calling the API. The
     * browser says so in {@code Sec-Fetch-Dest}, but not over plain HTTP to a remote host, nor in what Playwright
     * records of Chromium under {@code page.route}; then {@code Accept} and the response's type tell.
     */
    private static boolean pageTraffic(JsonNode entry, String method, Map<String, List<String>> sent,
                                       Map<String, List<String>> received) {
        if (entry.path("_apiRequest").asBoolean()) {
            // Playwright's context.request: the test's own call
            return false;
        }
        if (method.equals("OPTIONS") && sent.containsKey("Access-Control-Request-Method")) {
            return true;
        }
        if (entry.path("_resourceType").isTextual()) {
            return !CALL_TYPES.contains(entry.get("_resourceType").asText());
        }
        String destination = first(sent, "Sec-Fetch-Dest");
        if (destination != null) {
            return !destination.equals("empty");
        }
        String accept = first(sent, "Accept");
        if (accept != null && PAGE_ACCEPT.matcher(accept.toLowerCase(Locale.ROOT)).find()) {
            return true;
        }
        String type = first(received, "Content-Type");
        return (method.equals("GET") || method.equals("HEAD")) && type != null
                && PAGE_CONTENT.matcher(type.toLowerCase(Locale.ROOT)).find();
    }

    private static boolean unreachable(JsonNode entry, JsonNode response) {
        if (entry.path("_wasAborted").asBoolean()) {
            return false;
        }
        String failure = response.path("_failureText").asText(response.path("_error").asText(""));
        return failure.isEmpty() ? entry.path("_apiRequest").asBoolean() : UNREACHABLE.matcher(failure).find();
    }

    /** The response body; empty when there is none by definition, {@code null} when the HAR does not hold it. */
    private static String body(String method, int status, JsonNode content) {
        if (content.path("text").isTextual()) {
            String text = content.get("text").asText();
            if (!content.path("encoding").asText().equals("base64")) {
                return text;
            }
            try {
                return new String(Base64.getDecoder().decode(text), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        boolean none = method.equals("HEAD") || status == 204 || status / 100 == 3
                || content.path("size").asLong(-1) == 0;
        return none ? "" : null;
    }

    private static Map<String, List<String>> headers(JsonNode message) {
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (JsonNode header : message.path("headers")) {
            headers.computeIfAbsent(header.path("name").asText(), ignored -> new ArrayList<>())
                    .addAll(List.of(header.path("value").asText().split("\n")));
        }
        return headers;
    }

    private static String first(Map<String, List<String>> headers, String name) {
        return headers.getOrDefault(name, List.of()).stream().findFirst().orElse(null);
    }

    /** Where the path of an absolute URL starts; a browser's URL may hold characters {@link URI} refuses. */
    private static int endOfAuthority(String url) {
        int from = url.indexOf("://");
        for (int i = from < 0 ? 0 : from + 3; i < url.length(); i++) {
            if ("/?#".indexOf(url.charAt(i)) >= 0) {
                return i;
            }
        }
        return url.length();
    }
}
