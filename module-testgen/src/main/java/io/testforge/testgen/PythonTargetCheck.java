package io.testforge.testgen;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Python target's own check, over the whole project, the team's kept files included:
 * <ol>
 *   <li><b>syntax</b>: every {@code .py} file compiles ({@code compile()}, nothing written);</li>
 *   <li><b>import</b>: {@code pytest --collect-only} imports {@code conftest.py} and every test module,
 *       when pytest and httpx are installed for the interpreter;</li>
 *   <li><b>lint</b>: {@code ruff check}, or {@code pyflakes}, when one is installed.</li>
 * </ol>
 * Output that fails a part that ran fails the generation; a part that could not run is named, never
 * passed silently. Every Python process runs isolated ({@code -I}) and writes no bytecode ({@code -B}).
 */
final class PythonTargetCheck {

    static final int MAX_ERRORS = 20;
    private static final long TIMEOUT_SECONDS = 120;
    private static final Pattern LOCATION = Pattern.compile("^\\.?/?(\\S+\\.py):(\\d+):(?:\\d+:)? ?(.*)$");
    private static final Pattern PYTEST_LOCATION = Pattern.compile("^(\\S+\\.py):(\\d+): .*$");
    private static final Pattern PYTEST_ERROR = Pattern.compile("^E\\s+(.+)$");

    /** Compiles every {@code .py} of the project; skips generated/, build/, virtual environments, dot folders. */
    private static final String SYNTAX = """
            import os, sys
            root = sys.argv[1]
            skip = {"generated", "build", "venv", "__pycache__", "node_modules"}
            for folder, dirs, files in os.walk(root):
                dirs[:] = sorted(d for d in dirs if d not in skip and not d.startswith("."))
                for name in sorted(files):
                    if name.endswith(".py"):
                        path = os.path.join(folder, name)
                        relative = os.path.relpath(path, root).replace(os.sep, "/")
                        with open(path, "rb") as source:
                            try:
                                compile(source.read(), relative, "exec", dont_inherit=True)
                            except (SyntaxError, ValueError) as error:
                                print("%s:%s: %s" % (relative, getattr(error, "lineno", 0) or 0,
                                                     getattr(error, "msg", None) or error))
            """;

    /**
     * @param passed {@code true} or {@code false}, or {@code null} when no part could run ({@code skipped} says why)
     * @param skipped the parts that did not run and why, or {@code null}
     * @param checks the parts that ran
     */
    record Result(Boolean passed, List<String> errors, String skipped, List<String> checks) {
    }

    private record Output(int exitCode, String text) {
    }

    private PythonTargetCheck() {
    }

    static Result check(Path project, String python) {
        Output version;
        try {
            version = run(project, python, "-c", "import sys; print('%d.%d' % sys.version_info[:2])");
        } catch (IOException e) {
            return new Result(null, List.of(), "no Python interpreter " + python + ": " + e.getMessage(), List.of());
        }
        if (version.exitCode() != 0) {
            return new Result(null, List.of(), python + " did not start: " + firstLine(version.text()), List.of());
        }
        String interpreter = "python " + version.text().strip();
        List<String> checks = new ArrayList<>();
        List<String> skipped = new ArrayList<>();

        Output syntax = runQuietly(project, python, "-c", SYNTAX, project.toAbsolutePath().toString());
        checks.add(interpreter + " syntax");
        List<String> errors = syntax.exitCode() == 0 ? limit(syntax.text().lines().filter(l -> !l.isBlank()).toList())
                : List.of("the syntax check failed: " + firstLine(syntax.text()));
        if (!errors.isEmpty()) {
            return new Result(false, errors, null, checks);
        }

        if (runQuietly(project, python, "-c", "import pytest, httpx").exitCode() == 0) {
            Output collect = runQuietly(project, python, "-m", "pytest", "--collect-only", "-q",
                    "-p", "no:cacheprovider");
            checks.add("pytest --collect-only");
            // 5: no test collected, which is what a project with only blocked chains has
            if (collect.exitCode() != 0 && collect.exitCode() != 5) {
                return new Result(false, collectErrors(collect.text()), joined(skipped), checks);
            }
        } else {
            skipped.add("import: pytest and httpx are not installed for " + python);
        }

        if (runQuietly(project, python, "-m", "ruff", "--version").exitCode() == 0) {
            Output lint = runQuietly(project, python, "-m", "ruff", "check", "--no-cache",
                    "--output-format", "concise", ".");
            checks.add("ruff");
            if (lint.exitCode() != 0) {
                return new Result(false, lintErrors(lint.text()), joined(skipped), checks);
            }
        } else if (runQuietly(project, python, "-m", "pyflakes", "--version").exitCode() == 0) {
            Output lint = runQuietly(project, python, "-m", "pyflakes", ".");
            checks.add("pyflakes");
            if (lint.exitCode() != 0) {
                return new Result(false, lintErrors(lint.text()), joined(skipped), checks);
            }
        } else {
            skipped.add("lint: neither ruff nor pyflakes is installed for " + python);
        }
        return new Result(true, List.of(), joined(skipped), checks);
    }

    /** {@code tests/test_x.py:3: in <module>} followed by {@code E   ModuleNotFoundError: …} becomes one error. */
    static List<String> collectErrors(String output) {
        List<String> errors = new ArrayList<>();
        String location = null;
        for (String line : output.lines().toList()) {
            Matcher at = PYTEST_LOCATION.matcher(line);
            Matcher error = PYTEST_ERROR.matcher(line);
            if (at.matches()) {
                location = at.group(1) + ":" + at.group(2);
            } else if (error.matches() && location != null) {
                errors.add(location + ": " + error.group(1).strip());
                location = null;
            }
        }
        if (errors.isEmpty()) {
            errors.add("pytest could not collect the tests: " + lastLine(output));
        }
        return limit(errors);
    }

    /** ruff's concise format and pyflakes both say {@code path:line:col: message}. */
    static List<String> lintErrors(String output) {
        List<String> errors = new ArrayList<>();
        for (String line : output.lines().toList()) {
            Matcher matcher = LOCATION.matcher(line);
            if (matcher.matches()) {
                errors.add(matcher.group(1) + ":" + matcher.group(2) + ": " + matcher.group(3).strip());
            }
        }
        if (errors.isEmpty()) {
            errors.add("the lint failed: " + lastLine(output));
        }
        return limit(errors);
    }

    private static Output runQuietly(Path project, String python, String... arguments) {
        try {
            return run(project, python, arguments);
        } catch (IOException e) {
            return new Output(-1, e.getMessage());
        }
    }

    private static Output run(Path project, String python, String... arguments) throws IOException {
        List<String> command = new ArrayList<>(List.of(python, "-I", "-B"));
        command.addAll(List.of(arguments));
        Path log = Files.createTempFile("testforge-python-check", ".log");
        try {
            ProcessBuilder builder = new ProcessBuilder(command)
                    .directory(project.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile());
            // the check never needs a target or a token: nothing of the run's environment reaches it
            builder.environment().keySet().removeIf(name -> name.startsWith("TESTFORGE_"));
            Process process = builder.start();
            process.getOutputStream().close();
            try {
                if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    return new Output(-1, "timed out after " + TIMEOUT_SECONDS + " s");
                }
            } catch (InterruptedException e) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                throw new UncheckedIOException(new IOException("interrupted while checking " + project, e));
            }
            return new Output(process.exitValue(), new String(Files.readAllBytes(log), StandardCharsets.UTF_8));
        } finally {
            Files.deleteIfExists(log);
        }
    }

    private static List<String> limit(List<String> errors) {
        if (errors.size() <= MAX_ERRORS) {
            return List.copyOf(errors);
        }
        List<String> limited = new ArrayList<>(errors.subList(0, MAX_ERRORS));
        limited.add("... and " + (errors.size() - MAX_ERRORS) + " more");
        return List.copyOf(limited);
    }

    private static String joined(List<String> parts) {
        return parts.isEmpty() ? null : String.join("; ", parts);
    }

    private static String firstLine(String text) {
        return text.lines().filter(line -> !line.isBlank()).findFirst().orElse("(no output)").strip();
    }

    private static String lastLine(String text) {
        List<String> lines = text.lines().filter(line -> !line.isBlank()).toList();
        return lines.isEmpty() ? "(no output)" : lines.getLast().strip();
    }
}
