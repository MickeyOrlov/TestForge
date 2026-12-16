package io.testforge.quality;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a failed attempt's {@code <failure>} or {@code <error>} says, whichever runner wrote it: the exception
 * type, whether a check failed (an <b>assertion</b>) or something was thrown (an <b>error</b>), and the
 * failure's fingerprint. Three trace dialects are read:
 *
 * <ul>
 *   <li><b>Java</b> — the {@code type} attribute JUnit, Surefire and Gradle write, and
 *       {@code at io.acme.T.m(T.java:12)} frames: {@link JunitResults#fingerprint(String, String)}, unchanged.</li>
 *   <li><b>Python</b> — pytest's {@code tests/test_x.py:21: AssertionError} locations (long and short
 *       tracebacks) or {@code File "x.py", line 21, in test_x} (native). pytest writes no {@code type}: it is
 *       the location's or the {@code E   KeyError: ...} line's. {@code assert}, {@code AssertionError} and
 *       {@code pytest.fail} ({@code Failed}) are assertions.</li>
 *   <li><b>Node</b> — {@code at fn (/abs/tests/x.spec.ts:13:29)} frames, from Playwright Test (its JUnit
 *       reporter writes {@code type="FAILURE"} for every failure) and Jest. A failed {@code expect(…)} and an
 *       {@code AssertionError} are assertions; a {@code TimeoutError}, a test timeout or any other throw is an
 *       error.</li>
 * </ul>
 *
 * A Python or Node frame is the file's name and, where the trace has it, the function — never the directory,
 * which differs between machines, and never the line, which edits elsewhere in the file move. Frames in
 * installed packages ({@code site-packages}, {@code node_modules}, the runtime) say how a check failed, not
 * where: they are skipped, as Java's test-library frames are. Neither the trace nor the hash input goes into a
 * report.
 */
final class FailureTrace {

    /**
     * @param type        the exception type, or {@code null} when the report names none
     * @param assertion   a check failed, rather than something being thrown
     * @param fingerprint 12 hex digits, or {@code null} without a type or a frame
     */
    record Failure(String type, boolean assertion, String fingerprint) {
    }

    private static final int FRAMES = 3;
    /** pytest long and short tracebacks: {@code tests/test_x.py:21: AssertionError} or {@code ...:21: in helper}. */
    private static final Pattern PYTEST_LOCATION = Pattern.compile("^(\\S+\\.py):\\d+:(?: (.*))?$");
    /** pytest --tb=native and plain Python: {@code File "tests/test_x.py", line 21, in test_x}. */
    private static final Pattern PYTHON_NATIVE = Pattern.compile("^\\s*File \"([^\"]+\\.py)\", line \\d+, in (\\S+)");
    private static final Pattern PYTHON_DEF = Pattern.compile("^\\s*(?:async\\s+)?def\\s+(\\w+)\\s*\\(");
    private static final Pattern PYTHON_EXCEPTION_LINE = Pattern.compile("^E\\s+([A-Za-z_][\\w.]*)(?::|$)");
    private static final Pattern NODE_FRAME =
            Pattern.compile("^\\s*at (?:(.+?) \\()?((?:[A-Za-z]:)?[^():]+?\\.[cm]?[jt]sx?):\\d+:\\d+\\)?\\s*$");
    private static final Pattern NODE_ERROR_LINE =
            Pattern.compile("^\\s*((?:[A-Za-z_$][\\w$]*)?(?:Error|Exception))(?: \\[[\\w_]+])?:");
    private static final Pattern EXCEPTION_NAME = Pattern.compile("(?:[A-Za-z_][\\w.]*)?(?:Error|Exception|Exit|Failed)");
    /** The last line of a native traceback: {@code httpx.ConnectError: [Errno 61] ...}. */
    private static final Pattern PYTHON_RAISED = Pattern.compile("^([A-Za-z_][\\w.]*)(?::|$)");
    private static final List<String> PYTHON_LIBRARIES = List.of("site-packages/", "dist-packages/", "/lib/python",
            "_pytest/", "pluggy/", "<frozen ");
    private static final List<String> NODE_LIBRARIES = List.of("node_modules/", "node:", "internal/");

    private FailureTrace() {
    }

    /**
     * @param typeAttribute the element's {@code type}, or {@code null}
     * @param message       the element's {@code message}, or {@code null}
     * @param text          the element's text: the trace
     */
    static Failure of(String typeAttribute, String message, String text) {
        String trace = text == null ? "" : text;
        String declared = className(typeAttribute);
        if (declared == null || !declared.contains(".")) {
            List<String> lines = trace.lines().toList();
            if (lines.stream().anyMatch(l -> PYTEST_LOCATION.matcher(l).matches() || PYTHON_NATIVE.matcher(l).find())) {
                return python(declared, message, lines);
            }
            if (lines.stream().anyMatch(l -> NODE_FRAME.matcher(l).matches())) {
                return node(declared, message, lines);
            }
        }
        // Java, or no frame of a known shape: as before
        String type = declared != null ? declared : javaTypeFromTrace(trace);
        return new Failure(type, type == null || JunitResults.assertion(type), JunitResults.fingerprint(type, trace));
    }

    private static Failure python(String declared, String message, List<String> lines) {
        List<String> frames = new ArrayList<>();
        String function = null;
        String type = null;
        for (String line : lines) {
            Matcher def = PYTHON_DEF.matcher(line);
            if (def.find()) {
                function = def.group(1);
                continue;
            }
            Matcher exception = PYTHON_EXCEPTION_LINE.matcher(line);
            if (exception.find() && EXCEPTION_NAME.matcher(exception.group(1)).matches()) {
                type = exception.group(1);
                continue;
            }
            Matcher nativeFrame = PYTHON_NATIVE.matcher(line);
            if (nativeFrame.find()) {
                frame(frames, nativeFrame.group(1), nativeFrame.group(2), PYTHON_LIBRARIES);
                continue;
            }
            Matcher location = PYTEST_LOCATION.matcher(line);
            if (location.matches()) {
                String said = location.group(2) == null ? "" : location.group(2).strip();
                String in = said.startsWith("in ") ? said.substring(3).strip() : function;
                frame(frames, location.group(1), in, PYTHON_LIBRARIES);
                if (!said.isEmpty() && !said.startsWith("in ") && EXCEPTION_NAME.matcher(said).matches()) {
                    type = said;
                }
                function = null;
                continue;
            }
            Matcher raised = PYTHON_RAISED.matcher(line);
            if (raised.find() && EXCEPTION_NAME.matcher(raised.group(1)).matches()) {
                type = raised.group(1);
            }
        }
        if (type == null) {
            type = declared != null ? declared : fromMessage(message);
        }
        String first = message == null ? "" : message.strip();
        boolean assertion = type == null ? first.isEmpty() || first.startsWith("assert ")
                : simple(type).equals("AssertionError") || simple(type).equals("Failed");
        // Python lists the outermost call first: the innermost frames say where it failed
        Collections.reverse(frames);
        return new Failure(type, assertion, hash(type, frames));
    }

    private static Failure node(String declared, String message, List<String> lines) {
        List<String> frames = new ArrayList<>();
        String type = declared;
        String errorLine = null;
        for (String line : lines) {
            Matcher error = NODE_ERROR_LINE.matcher(line);
            if (errorLine == null && error.find()) {
                errorLine = line.strip();
                type = type != null ? type : error.group(1);
                continue;
            }
            Matcher frame = NODE_FRAME.matcher(line);
            if (frame.matches()) {
                String function = frame.group(1) == null ? null
                        : frame.group(1).replaceFirst("^async ", "").replaceFirst("^new ", "");
                frame(frames, frame.group(2), function, NODE_LIBRARIES);
            }
        }
        if (type == null && lines.stream().anyMatch(l -> l.contains("Test timeout of"))) {
            type = "TestTimeout";
        }
        if (type == null) {
            type = fromMessage(message);
        }
        String said = errorLine != null ? errorLine : message == null ? "" : message;
        boolean assertion = type != null && simple(type).equals("AssertionError")
                || (type == null || simple(type).equals("Error")) && said.contains("expect(");
        return new Failure(type, assertion, hash(type, frames));
    }

    private static void frame(List<String> frames, String file, String function, List<String> libraries) {
        String normalized = file.replace('\\', '/');
        if (libraries.stream().anyMatch(normalized::contains)) {
            return;
        }
        String name = normalized.substring(normalized.lastIndexOf('/') + 1);
        frames.add(function == null || function.isBlank() ? name : name + "::" + function.strip());
    }

    private static String hash(String type, List<String> frames) {
        List<String> top = frames.subList(0, Math.min(FRAMES, frames.size()));
        if ((type == null || type.isBlank()) && top.isEmpty()) {
            return null;
        }
        return JunitResults.sha256((type == null ? "" : type) + "\n" + String.join("\n", top)).substring(0, 12);
    }

    /** A {@code type} attribute that names a class; Playwright's {@code FAILURE} and the like name none. */
    private static String className(String type) {
        if (type == null || type.isBlank()) {
            return null;
        }
        String trimmed = type.strip();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.equals("failure") || lower.equals("error") || !trimmed.matches("[\\w$]+(\\.[\\w$]+)*")) {
            return null;
        }
        return trimmed;
    }

    /** The trace's first line before its colon, when it reads as a qualified class name. */
    private static String javaTypeFromTrace(String trace) {
        String first = trace.strip().lines().findFirst().orElse("");
        String candidate = first.split(":", 2)[0].strip();
        return candidate.matches("[\\w$]+(\\.[\\w$]+)+") ? candidate : null;
    }

    private static String fromMessage(String message) {
        if (message == null || message.isBlank()) {
            return null;
        }
        Matcher name = EXCEPTION_NAME.matcher(message.strip().split("[:\\s]", 2)[0]);
        return name.matches() ? name.group() : null;
    }

    private static String simple(String type) {
        return type.substring(type.lastIndexOf('.') + 1);
    }
}
