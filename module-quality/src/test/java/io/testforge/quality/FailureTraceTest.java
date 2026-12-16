package io.testforge.quality;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Failure kinds and fingerprints from pytest and Playwright / Jest reports, and Java's left as they were. */
class FailureTraceTest {

    /** pytest --junitxml, long traceback: no type attribute, the location line names the exception. */
    private static final String PYTEST_ASSERT = """
            client = <httpx.Client object at 0x10b2c3d40>

                def test_reads_a_missing_task(client):
                    response = client.get("/api/v1/tasks/missing")
            >       assert response.status_code == 200
            E       assert 404 == 200
            E        +  where 404 = <Response [404 Not Found]>.status_code

            %s/tests/test_tasks.py:%d: AssertionError""";

    private static final String PYTEST_KEY_ERROR = """
            client = <httpx.Client object at 0x10b2c3d40>

                def test_creates_a_task(client):
                    created = client.post("/api/v1/tasks", json={"title": "write"})
            >       helper(created)

            tests/test_tasks.py:12:\s
            _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _ _

                def helper(response):
            >       return response.json()["id"]
            E       KeyError: 'id'

            tests/helpers.py:5: KeyError""";

    private static final String PYTEST_NATIVE = """
            Traceback (most recent call last):
              File "/home/ci/work/tests/test_tasks.py", line 30, in test_survives
                response = client.get("/api/v1/tasks/boom")
              File "/home/ci/.venv/lib/python3.12/site-packages/httpx/_client.py", line 1054, in get
                return self.request(...)
            httpx.ConnectError: [Errno 61] Connection refused""";

    /** Playwright's JUnit reporter: type FAILURE, message the location and title, the text its formatted failure. */
    private static final String PLAYWRIGHT_EXPECT = """
              1) [chromium] › tests/tasks.spec.ts:10:5 › reads a missing task ─────────────

                Error: expect(received).toBe(expected) // Object.is equality

                Expected: 200
                Received: 404

                  11 |   const response = await request.get('/api/v1/tasks/missing');
                > 12 |   expect(response.status()).toBe(200);
                     |                             ^

                    at %s/tests/tasks.spec.ts:12:29""";

    private static final String PLAYWRIGHT_TIMEOUT = """
              2) [chromium] › tests/tasks.spec.ts:20:5 › opens the board ─────────────

                TimeoutError: locator.click: Timeout 5000ms exceeded.
                Call log:
                  - waiting for getByRole('button', { name: 'Open' })

                    at openBoard (/work/tests/board.ts:7:30)
                    at /work/tests/tasks.spec.ts:21:9
                    at /work/node_modules/playwright/lib/runner.js:88:1""";

    private static final String JEST_EXPECT = """
            Error: expect(received).toEqual(expected) // deep equality

            Expected: "done"
            Received: "open"
                at Object.toEqual (/repo/src/tasks.test.js:9:30)
                at Promise.then.completed (/repo/node_modules/jest-circus/build/utils.js:298:28)""";

    @Test
    void aPytestAssertIsAnAssertionAndKeepsItsFingerprintAcrossMachinesAndLines() {
        FailureTrace.Failure here = FailureTrace.of(null, "assert 404 == 200", PYTEST_ASSERT.formatted("/home/ci", 21));
        FailureTrace.Failure there = FailureTrace.of(null, "assert 404 == 200",
                PYTEST_ASSERT.formatted("/Users/dev/shop", 27));

        assertThat(here.type()).isEqualTo("AssertionError");
        assertThat(here.assertion()).isTrue();
        assertThat(here.fingerprint()).hasSize(12).isEqualTo(there.fingerprint());
    }

    @Test
    void aPytestExceptionIsAnErrorAndItsInnermostFrameCounts() {
        FailureTrace.Failure failure = FailureTrace.of(null, "KeyError: 'id'", PYTEST_KEY_ERROR);
        FailureTrace.Failure elsewhere = FailureTrace.of(null, "KeyError: 'id'",
                PYTEST_KEY_ERROR.replace("tests/helpers.py:5", "tests/other.py:5"));

        assertThat(failure.type()).isEqualTo("KeyError");
        assertThat(failure.assertion()).isFalse();
        assertThat(failure.fingerprint()).isNotEqualTo(elsewhere.fingerprint());
        assertThat(FailureTrace.of(null, "Failed: no task was created",
                "E       Failed: no task was created\n\ntests/test_tasks.py:40: Failed").assertion()).isTrue();
    }

    @Test
    void aNativePythonTracebackSkipsInstalledPackages() {
        FailureTrace.Failure failure = FailureTrace.of(null, "httpx.ConnectError: [Errno 61]", PYTEST_NATIVE);

        assertThat(failure.type()).isEqualTo("httpx.ConnectError");
        assertThat(failure.assertion()).isFalse();
        assertThat(failure.fingerprint()).isEqualTo(FailureTrace.of(null, "httpx.ConnectError: [Errno 61]",
                PYTEST_NATIVE.replace("line 1054", "line 9").replace("/home/ci/", "/opt/")).fingerprint());
    }

    @Test
    void aPlaywrightExpectIsAnAssertionWhateverTheReporterCallsIt() {
        FailureTrace.Failure here = FailureTrace.of("FAILURE", "tasks.spec.ts:10:5 reads a missing task",
                PLAYWRIGHT_EXPECT.formatted("/home/ci/work"));
        FailureTrace.Failure there = FailureTrace.of("FAILURE", "tasks.spec.ts:10:5 reads a missing task",
                PLAYWRIGHT_EXPECT.formatted("C:\\work"));

        assertThat(here.type()).isEqualTo("Error");
        assertThat(here.assertion()).isTrue();
        assertThat(here.fingerprint()).isEqualTo(there.fingerprint());

        FailureTrace.Failure timeout = FailureTrace.of("FAILURE", "tasks.spec.ts:20:5 opens the board",
                PLAYWRIGHT_TIMEOUT);
        assertThat(timeout.type()).isEqualTo("TimeoutError");
        assertThat(timeout.assertion()).isFalse();
        assertThat(timeout.fingerprint()).isNotEqualTo(here.fingerprint());
        assertThat(FailureTrace.of("FAILURE", "x", "  Test timeout of 30000ms exceeded.\n    at /w/tests/a.spec.ts:3:1")
                .type()).isEqualTo("TestTimeout");
        assertThat(FailureTrace.of(null, null, JEST_EXPECT).assertion()).isTrue();
    }

    @Test
    void javaFailuresKeepTheirFingerprints() {
        String trace = """
                org.opentest4j.AssertionFailedError: expected: <200> but was: <404>
                \tat org.junit.jupiter.api.AssertionUtils.fail(AssertionUtils.java:55)
                \tat io.acme.TasksTest.readsAMissingTask(TasksTest.java:31)
                """;

        FailureTrace.Failure failure = FailureTrace.of("org.opentest4j.AssertionFailedError", "expected", trace);

        assertThat(failure.assertion()).isTrue();
        assertThat(failure.fingerprint())
                .isEqualTo(JunitResults.fingerprint("org.opentest4j.AssertionFailedError", trace));
    }

    @Test
    void pytestAndPlaywrightReportsAreReadWithTheirKinds(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("pytest.xml"), """
                <?xml version="1.0" encoding="utf-8"?>
                <testsuites><testsuite name="pytest" tests="3" failures="2" errors="0" skipped="0">
                <testcase classname="tests.test_tasks" name="test_reads_a_missing_task" time="0.012">
                <failure message="assert 404 == 200">%s</failure></testcase>
                <testcase classname="tests.test_tasks" name="test_creates_a_task" time="0.020">
                <failure message="KeyError: 'id'">%s</failure></testcase>
                <testcase classname="tests.test_tasks" name="test_lists_tasks" time="0.004"/>
                </testsuite></testsuites>
                """.formatted(xml(PYTEST_ASSERT.formatted("/w", 21)), xml(PYTEST_KEY_ERROR)));
        Files.writeString(dir.resolve("playwright.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <testsuites><testsuite name="tasks.spec.ts" tests="1" failures="1">
                <testcase name="reads a missing task" classname="tasks.spec.ts" time="0.31">
                <failure message="tasks.spec.ts:10:5 reads a missing task" type="FAILURE">%s</failure>
                </testcase></testsuite></testsuites>
                """.formatted(xml(PLAYWRIGHT_EXPECT.formatted("/w"))));

        List<JunitResults.TestCase> tests = JunitResults.read(List.of(dir));

        assertThat(tests).filteredOn(t -> t.outcome() == JunitResults.Outcome.FAILED)
                .extracting(JunitResults.TestCase::name, JunitResults.TestCase::error)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple("test_reads_a_missing_task", false),
                        org.assertj.core.groups.Tuple.tuple("test_creates_a_task", true),
                        org.assertj.core.groups.Tuple.tuple("reads a missing task", false));
        assertThat(tests).filteredOn(t -> t.outcome() == JunitResults.Outcome.FAILED)
                .allSatisfy(t -> assertThat(t.fingerprint()).hasSize(12));
    }

    private static String xml(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
