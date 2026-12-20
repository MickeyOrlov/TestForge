package io.testforge.run;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import io.testforge.http.HttpTrafficSummary;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code run.har} on synthetic HAR files of the shape Playwright writes: no browser and no Node.js. The real browser
 * is {@code BrowserHarRunIT} in example-tests.
 */
class HarRunTest {

    /** Nothing listens here: whatever is judged came from the HAR. */
    private static final String SERVICE = "http://127.0.0.1:9";
    private static final String API = SERVICE + "/api/v1";
    private static final String TASK = "{\"id\":\"t-1\",\"title\":\"write\"}";
    private static final String SECRET = "sk0123456789abcdef";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path project;

    @BeforeEach
    void declareTheService() throws IOException {
        Files.writeString(project.resolve("tasks.yaml"), """
                openapi: 3.0.3
                info: { title: Tasks, version: 1.0.0 }
                paths:
                  /tasks/{taskId}:
                    get:
                      operationId: getTask
                      parameters: [{ name: taskId, in: path, required: true, schema: { type: string } }]
                      responses:
                        '200':
                          description: OK
                          content:
                            application/json:
                              schema:
                                type: object
                                required: [id, title]
                                properties: { id: { type: string }, title: { type: string } }
                    delete:
                      operationId: deleteTask
                      parameters: [{ name: taskId, in: path, required: true, schema: { type: string } }]
                      responses: { '204': { description: Deleted } }
                """);
        Files.writeString(project.resolve("testforge-run.yml"), """
                forge:
                  api-discovery.specs.tasks.location: %s
                  contract-guard.enabled: true
                  security.passive.enabled: true
                """.formatted(project.resolve("tasks.yaml")));
    }

    @Test
    void callsOfAHarAreJudgedAsTheSameCallsThroughTheProxyAre() throws Exception {
        WireMockServer service = new WireMockServer(WireMockConfiguration.options().dynamicPort()
                .bindAddress("127.0.0.1"));
        service.start();
        try {
            // the document says a task has a title
            service.stubFor(get(urlPathEqualTo("/api/v1/tasks/t-1")).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "application/json").withBody("{\"id\":\"t-1\"}")));
            service.stubFor(get(urlPathEqualTo("/api/v1/unknown")).willReturn(aResponse().withStatus(500)
                    .withHeader("Content-Type", "text/plain").withBody("at io.acme.Tasks.boom(Tasks.java:12)")));
            String upstream = "http://127.0.0.1:" + service.port() + "/api/v1";
            Files.writeString(project.resolve("Client.java"), """
                    import java.net.URI;
                    import java.net.http.*;

                    public class Client {
                        public static void main(String[] args) throws Exception {
                            for (String path : new String[] {"/tasks/t-1", "/unknown"}) {
                                HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                                        URI.create(System.getenv("TESTFORGE_BASE_URL") + path)).build(),
                                        HttpResponse.BodyHandlers.discarding());
                            }
                        }
                    }
                    """);
            declare(upstream, "\"" + Path.of(System.getProperty("java.home"), "bin", "java") + "\", \"Client.java\"");
            TestforgeRun.Result proxied = run("proxied");

            declare(upstream, "\"true\"");
            har("run.har", call("GET", upstream + "/tasks/t-1", 200, "application/json", "{\"id\":\"t-1\"}"),
                    call("GET", upstream + "/unknown", 500, "text/plain", "at io.acme.Tasks.boom(Tasks.java:12)"));
            TestforgeRun.Result recorded = run("recorded");

            assertThat(proxied.exchanges()).isEqualTo(recorded.exchanges()).isEqualTo(2);
            assertThat(recorded.har().judged()).isEqualTo(2);
            assertThat(recorded.measured())
                    .containsExactly("http-summary", "contract-guard", "api-coverage", "security", "har");
            for (String report : List.of("module-api-explorer/contract-guard.json",
                    "module-api-explorer/api-coverage.json", "module-security/security-findings.json")) {
                assertThat(json(recorded, report)).as(report).isEqualTo(json(proxied, report));
            }
            assertThat(operations(recorded)).isEqualTo(operations(proxied))
                    .containsExactly("GET /api/v1/tasks/t-1", "GET /api/v1/unknown");
            assertThat(json(recorded, "module-api-explorer/contract-guard.json").at("/findings")
                    .findValuesAsText("location")).contains("$.title");
        } finally {
            service.stop();
        }
    }

    @Test
    void onlyTheServicesOwnCallsAreJudgedAndTheRestIsANumber() throws Exception {
        declare(API, "\"true\"");
        har("run.har",
                call("GET", API + "/tasks/t-1?q=a|b", 200, "application/json", TASK),
                // Playwright's context.request sends no Sec-Fetch-Dest
                with(call("DELETE", API + "/tasks/t-1", 204, null, null), "_apiRequest", true),
                // not the service: another host, another port, outside the base path
                call("GET", "https://metrics.example/collect", 200, "application/json", "{}"),
                call("GET", "http://127.0.0.1:10/api/v1/tasks/t-1", 200, "application/json", TASK),
                call("GET", SERVICE + "/health", 200, "application/json", "{}"),
                call("GET", SERVICE + "/api/v10/tasks", 200, "application/json", "{}"),
                // the page's own: told by the destination, by Accept, by the response's type
                request(call("GET", API + "/", 200, "text/html", "<p>"), "Sec-Fetch-Dest", "document"),
                request(call("GET", API + "/data.json", 200, "application/json", "{}"), "Sec-Fetch-Dest", "script"),
                request(call("GET", API + "/logo", 404, null, null), "Accept", "image/avif,*/*"),
                request(call("GET", API + "/page", 200, "application/json", "{}"), "Accept", "text/html,*/*"),
                call("GET", API + "/app.js", 200, "text/javascript; charset=utf-8", "1"),
                with(call("GET", API + "/frame", 200, "application/json", "{}"), "_resourceType", "document"),
                request(call("OPTIONS", API + "/tasks/t-1", 204, null, null), "Access-Control-Request-Method", "PUT"),
                // never came from the service
                with(call("GET", API + "/mocked", 200, "application/json", "{}"), "_wasFulfilled", true),
                fromCache(call("GET", API + "/tasks/t-1", 200, "application/json", TASK)),
                // blocked by CORS, aborted by the test
                failed(call("GET", API + "/blocked", -1, null, null), "net::ERR_FAILED"),
                with(failed(call("GET", API + "/aborted", -1, null, null), "net::ERR_CONNECTION_REFUSED"),
                        "_wasAborted", true),
                // a service that does not answer is the service's, as it is for a Java run
                failed(call("GET", API + "/down", -1, null, null), "net::ERR_CONNECTION_REFUSED"));

        TestforgeRun.Result result = run("filtered");

        assertThat(result.har()).isEqualTo(new TestforgeRun.Har(1, 0, Map.of(), 3, 0, 4, 7, 2, 2, 0));
        assertThat(result.exchanges()).isEqualTo(3);
        assertThat(operations(result)).containsExactly("DELETE /api/v1/tasks/t-1", "GET /api/v1/down",
                "GET /api/v1/tasks/t-1");
        assertThat(json(result, "module-http/http-summary.json").toString()).contains("\"transportErrors\":1");
        assertThat(json(result, "module-api-explorer/contract-guard.json").get("findings")).isEmpty();
        assertThat(json(result, "module-api-explorer/api-coverage.json").get("uncalled")).isEmpty();
        JsonNode report = json(result, "module-run/run.json").get("har");
        assertThat(report.get("elsewhere").asLong()).isEqualTo(4);
        assertThat(report.get("pageTraffic").asLong()).isEqualTo(7);
        assertNoFileHolds(result, "metrics.example", "app.js", "mocked", "blocked", "aborted");
    }

    @Test
    void aRequestTheProxyForwardedIsCountedOnceWhateverAddressTheHarShows() throws Exception {
        WireMockServer service = new WireMockServer(WireMockConfiguration.options().dynamicPort()
                .bindAddress("127.0.0.1"));
        service.start();
        try {
            service.stubFor(get(urlPathEqualTo("/api/v1/tasks/t-1")).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "application/json").withBody(TASK)));
            String upstream = "http://127.0.0.1:" + service.port() + "/api/v1";
            // one request through the proxy shown under the proxy's address, one under the service's own (a browser
            // whose proxy it is), one sent straight to the service — in one file that two declared paths hold
            Files.writeString(project.resolve("Client.java"), """
                    import java.net.URI;
                    import java.net.http.*;
                    import java.nio.file.*;

                    public class Client {
                        public static void main(String[] args) throws Exception {
                            String proxy = System.getenv("TESTFORGE_BASE_URL");
                            String har = entry(proxy, proxy) + "," + entry(proxy, args[0]) + "," + entry(args[0], args[0]);
                            Files.createDirectories(Path.of("test-results"));
                            Files.writeString(Path.of("test-results/run.har"), "{\\"log\\":{\\"entries\\":[" + har + "]}}");
                        }

                        static String entry(String sentTo, String shown) throws Exception {
                            HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                                    URI.create(sentTo + "/tasks/t-1")).build(), HttpResponse.BodyHandlers.ofString());
                            StringBuilder headers = new StringBuilder();
                            response.headers().map().forEach((name, values) -> values.forEach(value -> headers.append(
                                    headers.isEmpty() ? "" : ",").append("{\\"name\\":\\"" + name + "\\",\\"value\\":\\""
                                    + value + "\\"}")));
                            return "{\\"request\\":{\\"method\\":\\"GET\\",\\"url\\":\\"" + shown + "/tasks/t-1\\",\\"headers\\":[]},"
                                    + "\\"response\\":{\\"status\\":200,\\"headers\\":[" + headers + "],\\"content\\":{\\"text\\":\\""
                                    + response.body().replace("\\"", "\\\\\\"") + "\\"}}}";
                        }
                    }
                    """);
            declare(upstream, "\"" + Path.of(System.getProperty("java.home"), "bin", "java") + "\", \"Client.java\", \""
                    + upstream + "\"", "[test-results, test-results/run.har]");

            TestforgeRun.Result result = run("once");

            assertThat(result.passed()).isTrue();
            assertThat(service.getAllServeEvents()).hasSize(3);
            assertThat(result.exchanges()).as("two through the proxy and one direct").isEqualTo(3);
            assertThat(result.har().throughProxy()).isEqualTo(2);
            assertThat(result.har().judged()).isEqualTo(1);
            assertThat(json(result, "module-api-explorer/api-coverage.json").at("/called/tasks GET ~1tasks~1{taskId}")
                    .asLong()).isEqualTo(3);
        } finally {
            service.stop();
        }
    }

    @Test
    void theProxysOwnAnswerForAnUnreachableServiceIsMarkedToo() throws Exception {
        try (RecordingProxy proxy = RecordingProxy.start(API, new TrafficAnalysis(API, new HttpTrafficSummary(null),
                null, null, null))) {
            HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                    URI.create(proxy.baseUrl() + "/tasks/t-1")).build(), HttpResponse.BodyHandlers.ofString());

            assertThat(response.statusCode()).isEqualTo(500);
            assertThat(response.headers().allValues(RecordingProxy.MARK)).containsExactly(proxy.mark());
        }
    }

    @Test
    void aHarThatCannotBeReadWholeGivesNothingAndSaysWhy() throws Exception {
        declare(API, "\"true\"");
        TestforgeRun.Result missing = run("missing");
        assertThat(missing.measured()).isEmpty();
        assertThat(missing.notMeasured()).containsEntry("har",
                "no HAR file written during the run under [test-results]").containsKeys("http-summary",
                "contract-guard", "api-coverage", "security");

        Path file = har("run.har", call("GET", API + "/tasks/t-1", 200, "application/json", TASK));
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().minusSeconds(3600)));
        TestforgeRun.Result stale = run("stale");
        assertThat(stale.notMeasured().get("har")).endsWith("; 1 older than the run left out");
        assertThat(stale.exchanges()).isZero();

        // the first entry is whole, the file is not: a browser killed while it wrote
        String whole = Files.readString(file);
        fresh(file, whole.substring(0, whole.length() - 2));
        fresh(file.resolveSibling("list.har"), "[]");
        fresh(file.resolveSibling("empty.har"), "");
        fresh(file.resolveSibling("entry.har"), "{\"log\":{\"entries\":[{\"request\":{\"url\":\"" + API + "\"}}]}}");
        try (RandomAccessFile large = new RandomAccessFile(file.resolveSibling("large.har").toFile(), "rw")) {
            large.setLength(HarTraffic.MAX_FILE_BYTES + 1);
        }
        fresh(file.resolveSibling("large.har"), null);
        Path outside = Files.createTempFile("outside", ".har");
        try {
            fresh(outside, whole);
            Files.createSymbolicLink(file.resolveSibling("link.har"), outside);
            TestforgeRun.Result broken = run("broken");
            assertThat(broken.har().leftOut()).isEqualTo(Map.of("not a complete HAR", 4, "larger than 64 MiB", 1,
                    "a link out of the job's workdir", 1));
            assertThat(broken.notMeasured().get("har")).isEqualTo("6 of 6 HAR files left out (1 a link out of the "
                    + "job's workdir, 1 larger than 64 MiB, 4 not a complete HAR); the reports undercount their calls");
            assertThat(broken.exchanges()).isZero();
            assertThat(broken.runDirectory().resolve("module-http")).doesNotExist();
        } finally {
            Files.delete(outside);
        }
    }

    @Test
    void withoutBodiesOnlyTheSummaryIsMeasured() throws Exception {
        declare(API, "\"true\"");
        // content: "omit", then content: "attach"
        ObjectNode attached = call("GET", API + "/tasks/t-2", 200, "application/json", null);
        ((ObjectNode) attached.at("/response/content")).put("_file", "0a1b.json");
        // the status came, the page closed before the body did
        ObjectNode cut = failed(call("GET", API + "/tasks/missing", 404, null, null), "net::ERR_ABORTED");
        har("run.har", call("GET", API + "/tasks/t-1", 200, "application/json", null), attached, cut);

        TestforgeRun.Result result = run("omitted");

        assertThat(result.measured()).containsExactly("http-summary", "har");
        assertThat(result.har().withoutBody()).isEqualTo(3);
        assertThat(result.notMeasured().get("contract-guard"))
                .isEqualTo("no response was checked: the HAR does not hold the response body (recorded without "
                        + "content: \"embed\", or the page closed before it read it)")
                .isEqualTo(result.notMeasured().get("api-coverage"));
        assertThat(result.notMeasured().get("har-bodies")).startsWith("3 of 3 HAR calls are in http-summary only");
        assertThat(result.notMeasured()).containsEntry("security", "no response was inspected");
        JsonNode security = json(result, "module-security/security-findings.json");
        assertThat(security.get("measured").asBoolean()).isFalse();
        assertThat(security.at("/coverage").findValuesAsText("status")).containsOnly("not_measured");
    }

    @Test
    void noValueOfAHarReachesTheRunDirectoryOrTheOutput() throws Exception {
        declare(API, "\"true\"");
        ObjectNode signedIn = call("GET", API + "/tasks/t-1?token=" + SECRET + "-query", 200, "application/json",
                "{\"id\":\"" + SECRET + "-body\",\"title\":\"password=" + SECRET + "-body\"}");
        request(signedIn, "Authorization", "Bearer " + SECRET + "-authorization");
        request(signedIn, "Cookie", "SESSION=" + SECRET + "-cookie");
        response(signedIn, "Set-Cookie", "SESSION=" + SECRET + "-set-cookie\nother=" + SECRET + "-other");
        response(signedIn, "X-Api-Key", SECRET + "-header");
        signedIn.withObject("/request/postData").put("text", SECRET + "-post");
        signedIn.put("serverIPAddress", SECRET + "-address");
        // a body that is not the JSON it claims to be: a parser's message quotes it
        ObjectNode malformed = call("GET", API + "/tasks/t-2", 200, "application/json", SECRET + "-malformed");
        Path file = har("run.har", signedIn, malformed);
        fresh(file.resolveSibling(SECRET + "-name.har"), "{\"log\": " + SECRET + "-file");

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PrintStream console = new PrintStream(output, true, StandardCharsets.UTF_8);
        int exit = RunCli.run(new String[] {"run", "web", "--project", project.toString(), "--run-id", "secret"},
                console, console);

        assertThat(exit).isEqualTo(RunCli.PASS);
        assertThat(output.toString(StandardCharsets.UTF_8)).contains("2 exchanges (2 from HAR)")
                .contains("NOT MEASURED har: 1 of 2 HAR files left out (1 not a complete HAR)").doesNotContain(SECRET);
        Path run = project.resolve("build/testforge-artifacts/secret");
        // the secret was read: the body rule and the cookie rule saw it
        assertThat(MAPPER.readTree(run.resolve("module-security/security-findings.json").toFile()).at("/findings")
                .findValuesAsText("check")).contains("token-exposure", "authenticated-cache");
        assertThat(MAPPER.readTree(run.resolve("module-api-explorer/contract-guard.json").toFile()).at("/findings")
                .findValuesAsText("kind")).contains("MALFORMED_BODY");
        try (Stream<Path> files = Files.walk(run)) {
            for (Path written : files.filter(Files::isRegularFile).toList()) {
                assertThat(written.getFileName().toString()).doesNotEndWith(".har");
                assertThat(Files.readString(written, StandardCharsets.ISO_8859_1)).as(written.toString())
                        .doesNotContain(SECRET);
            }
        }
    }

    private void declare(String upstream, String command) throws IOException {
        declare(upstream, command, "[test-results]");
    }

    private void declare(String upstream, String command, String har) throws IOException {
        Files.writeString(project.resolve("testforge.yml"), """
                jobs:
                  web:
                    kind: command
                    traffic: active
                    targets: ["%s"]
                    command: [%s]
                    run:
                      upstream: %s
                      har: %s
                      settings: testforge-run.yml
                """.formatted(upstream, command, upstream, har));
    }

    private TestforgeRun.Result run(String runId) throws Exception {
        return new TestforgeRun(project, Path.of("build/testforge-artifacts"), null).run("web", runId);
    }

    /** A HAR the job wrote: its time is after the command's start. */
    private Path har(String name, ObjectNode... entries) throws IOException {
        ObjectNode har = MAPPER.createObjectNode();
        ObjectNode log = har.putObject("log").put("version", "1.2");
        log.putObject("creator").put("name", "Playwright");
        log.putArray("entries").addAll(List.of(entries));
        Path file = Files.createDirectories(project.resolve("test-results")).resolve(name);
        fresh(file, MAPPER.writeValueAsString(har));
        return file;
    }

    private static void fresh(Path file, String text) throws IOException {
        if (text != null) {
            Files.writeString(file, text);
        }
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().plusSeconds(3600)));
    }

    /** One entry as Playwright writes it; without a {@code body} its content says only how long it was. */
    private static ObjectNode call(String method, String url, int status, String type, String body) {
        ObjectNode entry = MAPPER.createObjectNode().put("time", status < 0 ? -1 : 12.3);
        entry.putObject("request").put("method", method).put("url", url).putArray("headers");
        ObjectNode response = entry.putObject("response").put("status", status);
        response.putArray("headers");
        ObjectNode content = response.putObject("content").put("size", body != null ? body.length()
                : type != null ? 11 : -1);
        if (body != null) {
            content.put("text", body);
        }
        request(entry, "Accept", "*/*");
        return type == null ? entry : response(entry, "Content-Type", type);
    }

    private static ObjectNode request(ObjectNode entry, String name, String value) {
        return header(entry, "/request/headers", name, value);
    }

    private static ObjectNode response(ObjectNode entry, String name, String value) {
        return header(entry, "/response/headers", name, value);
    }

    private static ObjectNode header(ObjectNode entry, String list, String name, String value) {
        var headers = (com.fasterxml.jackson.databind.node.ArrayNode) entry.at(list);
        for (int i = headers.size() - 1; i >= 0; i--) {
            if (headers.get(i).get("name").asText().equals(name)) {
                headers.remove(i);
            }
        }
        headers.addObject().put("name", name).put("value", value);
        return entry;
    }

    private static ObjectNode with(ObjectNode entry, String key, Object value) {
return entry.set(key, MAPPER.valueToTree(value));
    }

    private static ObjectNode fromCache(ObjectNode entry) {
        ((ObjectNode) entry.get("response")).put("_transferSize", 0);
        return entry;
    }

    private static ObjectNode failed(ObjectNode entry, String why) {
        ((ObjectNode) entry.get("response")).put("_failureText", why);
        return entry;
    }

    private static JsonNode json(TestforgeRun.Result result, String file) throws IOException {
        return MAPPER.readTree(result.runDirectory().resolve(file).toFile());
    }

    private static List<String> operations(TestforgeRun.Result result) throws IOException {
        return json(result, "module-http/http-summary.json").at("/operations").findValuesAsText("operation");
    }

    private static void assertNoFileHolds(TestforgeRun.Result result, String... texts) throws IOException {
        try (Stream<Path> files = Files.walk(result.runDirectory())) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                assertThat(Files.readString(file, StandardCharsets.ISO_8859_1)).as(file.toString())
                        .doesNotContain(texts);
            }
        }
    }
}
