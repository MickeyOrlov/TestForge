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
 * The TypeScript target's own check, over the whole project, the team's kept files included, with
 * the project's own {@code node_modules} (what {@code npm install} put there):
 * <ol>
 *   <li><b>types</b>: {@code tsc --noEmit} with the project's {@code tsconfig.json}, which is strict
 *       and refuses unused names, so it is the lint too;</li>
 *   <li><b>load</b>: {@code playwright test --list} loads the configuration and every test file.</li>
 * </ol>
 * Output that fails a part that ran fails the generation. Without {@code typescript} and
 * {@code @playwright/test} installed no part can run, and the result says so: never passed silently.
 * Nothing is written into the project: no emit, and the list goes to the console reporter only.
 */
final class TypeScriptTargetCheck {

    static final int MAX_ERRORS = 20;
    static final String TSC = "node_modules/typescript/bin/tsc";
    static final String PLAYWRIGHT = "node_modules/@playwright/test/cli.js";
    private static final long TIMEOUT_SECONDS = 180;
    private static final Pattern TSC_ERROR = Pattern.compile("^(\\S+?\\.[cm]?tsx?)\\((\\d+),\\d+\\): (?:error )?(.*)$");
    private static final Pattern LOAD_ERROR = Pattern.compile("^Error: (.+)$");
    private static final Pattern STACK_LOCATION = Pattern.compile("\\(([^()]+?\\.[cm]?tsx?):(\\d+):\\d+\\)");
    private static final Pattern SHORT_LOCATION = Pattern.compile("^\\s*at (\\S+?\\.[cm]?tsx?):(\\d+)\\s*$");

    /**
     * @param passed {@code true} or {@code false}, or {@code null} when no part could run ({@code skipped} says why)
     * @param skipped why the check did not run, or {@code null}
     * @param checks the parts that ran
     */
    record Result(Boolean passed, List<String> errors, String skipped, List<String> checks) {
    }

    private record Output(int exitCode, String text) {
    }

    private TypeScriptTargetCheck() {
    }

    static Result check(Path project, String node) {
        Output version;
        try {
            version = run(project, node, "--version");
        } catch (IOException e) {
            return new Result(null, List.of(), "no Node.js " + node + ": " + e.getMessage(),
                    List.of());
        }
        if (version.exitCode() != 0) {
            return new Result(null, List.of(), node + " did not start: " + firstLine(version.text()),
                    List.of());
        }
        List<String> missing = new ArrayList<>();
        if (!Files.isRegularFile(project.resolve(TSC))) {
            missing.add("typescript");
        }
        if (!Files.isRegularFile(project.resolve(PLAYWRIGHT))) {
            missing.add("@playwright/test");
        }
        if (!missing.isEmpty()) {
            return new Result(null, List.of(), String.join(" and ", missing)
                    + " not installed in node_modules: run npm install, then the check runs", List.of());
        }
        String runtime = "node " + firstLine(version.text()).replaceFirst("^v", "");
        List<String> checks = new ArrayList<>();

        Output types = runQuietly(project, node, TSC, "--noEmit", "-p", "tsconfig.json", "--pretty", "false");
        checks.add(runtime + " tsc --noEmit");
        if (types.exitCode() != 0) {
            return new Result(false, typeErrors(types.text()), null, checks);
        }

        Output list = runQuietly(project, node, PLAYWRIGHT, "test", "--list", "--reporter=list",
                "--pass-with-no-tests");
        checks.add("playwright test --list");
        if (list.exitCode() != 0) {
            return new Result(false, loadErrors(list.text(), project), null, checks);
        }
        return new Result(true, List.of(), null, checks);
    }

    /** {@code tests/x.spec.ts(3,5): error TS2304: …} becomes {@code tests/x.spec.ts:3: TS2304: …}. */
    static List<String> typeErrors(String output) {
        List<String> errors = new ArrayList<>();
        for (String line : output.lines().toList()) {
            Matcher matcher = TSC_ERROR.matcher(line);
            if (matcher.matches()) {
                errors.add(matcher.group(1) + ":" + matcher.group(2) + ": " + matcher.group(3).strip());
            }
        }
        if (errors.isEmpty()) {
            errors.add("tsc failed: " + lastLine(output));
        }
        return limit(errors);
    }

    /** {@code Error: Cannot find module …} with the stack's first project file becomes one error. */
    static List<String> loadErrors(String output, Path project) {
        String root = realPath(project);
        List<String> errors = new ArrayList<>();
        String message = null;
        String inProject = null;
        String shortLocation = null;
        for (String line : output.lines().toList()) {
            Matcher error = LOAD_ERROR.matcher(line);
            if (error.matches()) {
                if (message != null) {
                    errors.add(located(inProject, shortLocation, message));
                }
                message = error.group(1).strip();
                inProject = null;
                shortLocation = null;
                continue;
            }
            if (message == null || inProject != null) {
                continue;
            }
            Matcher stack = STACK_LOCATION.matcher(line);
            Matcher at = SHORT_LOCATION.matcher(line);
            if (stack.find() && stack.group(1).startsWith(root + "/")) {
                inProject = stack.group(1).substring(root.length() + 1) + ":" + stack.group(2);
            } else if (shortLocation == null && at.matches()) {
                shortLocation = at.group(1) + ":" + at.group(2);
            }
        }
        if (message != null) {
            errors.add(located(inProject, shortLocation, message));
        }
        if (errors.isEmpty()) {
            errors.add("playwright could not load the tests: " + lastLine(output));
        }
        return limit(errors);
    }

    /** The stack's path from the project root wins; the short one is relative to the test folder. */
    private static String located(String inProject, String shortLocation, String message) {
        String location = inProject != null ? inProject : shortLocation;
        return location == null ? message : location + ": " + message;
    }

    private static String realPath(Path project) {
        try {
            return project.toRealPath().toString();
        } catch (IOException e) {
            return project.toAbsolutePath().normalize().toString();
        }
    }

    private static Output runQuietly(Path project, String node, String... arguments) {
        try {
            return run(project, node, arguments);
        } catch (IOException e) {
            return new Output(-1, e.getMessage());
        }
    }

    private static Output run(Path project, String node, String... arguments) throws IOException {
        List<String> command = new ArrayList<>(List.of(node));
        command.addAll(List.of(arguments));
        Path log = Files.createTempFile("testforge-typescript-check", ".log");
        try {
            ProcessBuilder builder = new ProcessBuilder(command)
                    .directory(project.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile());
            // the check never needs a target or a token: nothing of the run's environment reaches it
            builder.environment().keySet().removeIf(name -> name.startsWith("TESTFORGE_"));
            builder.environment().put("NO_COLOR", "1");
            builder.environment().remove("FORCE_COLOR");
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

    private static String firstLine(String text) {
        return text.lines().filter(line -> !line.isBlank()).findFirst().orElse("(no output)").strip();
    }

    private static String lastLine(String text) {
        List<String> lines = text.lines().filter(line -> !line.isBlank()).toList();
        return lines.isEmpty() ? "(no output)" : lines.getLast().strip();
    }
}
