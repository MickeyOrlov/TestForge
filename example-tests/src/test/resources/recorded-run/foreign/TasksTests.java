import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * The task API tests of RecordedRunExampleTest, written with no TestForge code at all — the stand-in for a pytest
 * or Playwright suite: the service from TESTFORGE_BASE_URL, plain HTTP calls, JUnit XML out. It runs as
 * "java TasksTests.java", a single source file on the JDK alone.
 */
public class TasksTests {

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private record Outcome(String name, long millis, String failure) {
    }

    private interface Check {
        void run() throws Exception;
    }

    public static void main(String[] args) throws Exception {
        String base = System.getenv("TESTFORGE_BASE_URL");
        List<Outcome> outcomes = new ArrayList<>();
        outcomes.add(test("creates_a_task", () -> expect(201, call(base, "POST", "/api/v1/tasks", "{\"title\":\"write\"}"))));
        outcomes.add(test("reads_a_task", () -> expect(200, call(base, "GET", "/api/v1/tasks/t-1", null))));
        outcomes.add(test("reads_a_missing_task", () -> expect(200, call(base, "GET", "/api/v1/tasks/missing", null))));
        outcomes.add(test("survives_a_server_error", () -> expect(500, call(base, "GET", "/api/v1/tasks/boom", null))));
        write(outcomes);
        System.exit(outcomes.stream().anyMatch(o -> o.failure() != null) ? 1 : 0);
    }

    private static Outcome test(String name, Check check) {
        long started = System.nanoTime();
        String failure = null;
        try {
            check.run();
        } catch (AssertionError e) {
            failure = e.getMessage();
        } catch (Exception e) {
            failure = e.toString();
        }
        return new Outcome(name, (System.nanoTime() - started) / 1_000_000, failure);
    }

    private static int call(String base, String method, String path, String json) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path));
        request.method(method, json == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(json));
        if (json != null) {
            request.header("Content-Type", "application/json");
        }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private static void expect(int expected, int actual) {
        if (expected != actual) {
            throw new AssertionError("expected " + expected + " but was " + actual);
        }
    }

    private static void write(List<Outcome> outcomes) throws Exception {
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                .append("<testsuite name=\"tasks\" tests=\"").append(outcomes.size())
                .append("\" failures=\"").append(outcomes.stream().filter(o -> o.failure() != null).count())
                .append("\" errors=\"0\" skipped=\"0\" timestamp=\"").append(Instant.now()).append("\">\n");
        for (Outcome outcome : outcomes) {
            xml.append("  <testcase classname=\"tasks\" name=\"").append(outcome.name())
                    .append("\" time=\"").append(outcome.millis() / 1000.0).append("\"");
            if (outcome.failure() == null) {
                xml.append("/>\n");
            } else {
                xml.append(">\n    <failure type=\"AssertionError\" message=\"").append(outcome.failure())
                        .append("\">").append(outcome.failure()).append("</failure>\n  </testcase>\n");
            }
        }
        Path file = Path.of("build/test-results/TEST-tasks.xml");
        Files.createDirectories(file.getParent());
        Files.writeString(file, xml.append("</testsuite>\n"));
    }
}
