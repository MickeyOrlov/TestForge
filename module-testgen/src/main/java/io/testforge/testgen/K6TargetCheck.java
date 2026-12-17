package io.testforge.testgen;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The k6 target's own check: {@code k6 inspect} loads the script as a run would — TypeScript, imports, the
 * init code and its options — with the staircase of the model passed as {@code TESTFORGE_LOAD_STEP_RATES} and
 * {@code TESTFORGE_LOAD_STEP_HOLD_SECONDS}, and must find the {@code capacity} scenario module-load reads.
 * It sends nothing: {@code inspect} runs no {@code setup()} and no iteration. Without a k6 the check is skipped
 * and says so, never passed.
 */
final class K6TargetCheck {

    static final int MAX_ERRORS = 20;
    static final String SCENARIO = "capacity";
    private static final long TIMEOUT_SECONDS = 120;
    private static final Pattern VERSION = Pattern.compile("k6 v(\\d+\\.\\d+\\.\\d+)");
    private static final Pattern LOG_ERROR = Pattern.compile("level=error msg=\"((?:[^\"\\\\]|\\\\.)*)\"");
    private static final Pattern LINE = Pattern.compile("^(\\S+?): Line (\\d+):\\d+ (.*)$");
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * @param passed {@code true} or {@code false}, or {@code null} when it could not run ({@code skipped} says why)
     * @param checks what ran
     */
    record Result(Boolean passed, List<String> errors, String skipped, List<String> checks) {
    }

    private record Output(int exitCode, String text) {
    }

    private K6TargetCheck() {
    }

    static Result check(Path project, String k6, String script, List<Double> rates, int stepHoldSeconds) {
        Output version;
        try {
            version = run(project, k6, "version");
        } catch (IOException e) {
            return new Result(null, List.of(), "no k6 " + k6 + ": " + e.getMessage(), List.of());
        }
        Matcher recognized = VERSION.matcher(version.text());
        if (version.exitCode() != 0 || !recognized.find()) {
            return new Result(null, List.of(), k6 + " did not start as k6: " + firstLine(version.text()), List.of());
        }
        String check = "k6 " + recognized.group(1) + " inspect";
        Output inspect;
        try {
            inspect = run(project, k6, "inspect",
                    "-e", "TESTFORGE_LOAD_STEP_RATES=" + rates.stream().map(K6TargetCheck::rate)
                            .collect(Collectors.joining(",")),
                    "-e", "TESTFORGE_LOAD_STEP_HOLD_SECONDS=" + stepHoldSeconds,
                    script);
        } catch (IOException e) {
            return new Result(false, List.of("k6 inspect could not start: " + e.getMessage()), null, List.of(check));
        }
        if (inspect.exitCode() != 0) {
            return new Result(false, errors(inspect.text(), project), null, List.of(check));
        }
        try {
            String text = inspect.text();
            JsonNode options = JSON.readTree(text.substring(Math.max(0, text.indexOf('{'))));
            if (!options.path("scenarios").has(SCENARIO)) {
                return new Result(false, List.of(script + ": no " + SCENARIO
                        + " scenario in its options: module-load reads the staircase from it"), null, List.of(check));
            }
        } catch (IOException | RuntimeException e) {
            return new Result(false, List.of("k6 inspect printed no options: " + lastLine(inspect.text())), null,
                    List.of(check));
        }
        return new Result(true, List.of(), null, List.of(check));
    }

    /** {@code level=error msg="… 'file:///…/load.ts': …/load.ts: Line 3:7 Unexpected …"} becomes {@code load.ts:3: Unexpected …}. */
    static List<String> errors(String output, Path project) {
        String root = "file://" + realPath(project) + "/";
        List<String> errors = new ArrayList<>();
        for (String line : output.lines().toList()) {
            Matcher matcher = LOG_ERROR.matcher(line);
            if (!matcher.find()) {
                continue;
            }
            String message = matcher.group(1).replace("\\\"", "\"").replace("\\n", " ").replace("\\t", " ")
                    .replace(root, "");
            // the last "<file>': " names what failed; what came before repeats it
            int at = message.lastIndexOf("': ");
            if (at >= 0) {
                message = message.substring(at + 3);
            }
            Matcher located = LINE.matcher(message.strip());
            errors.add(located.matches() ? located.group(1) + ":" + located.group(2) + ": " + located.group(3)
                    : message.strip());
        }
        if (errors.isEmpty()) {
            errors.add("k6 inspect failed: " + lastLine(output));
        }
        return errors.size() <= MAX_ERRORS ? List.copyOf(errors) : List.copyOf(errors.subList(0, MAX_ERRORS));
    }

    /** {@code 5.0} as module-load writes it, {@code 5}; {@code 2.5} stays. */
    static String rate(double rate) {
        return rate == Math.rint(rate) ? String.valueOf((long) rate)
                : BigDecimal.valueOf(rate).stripTrailingZeros().toPlainString();
    }

    private static String realPath(Path project) {
        try {
            return project.toRealPath().toString();
        } catch (IOException e) {
            return project.toAbsolutePath().normalize().toString();
        }
    }

    private static Output run(Path project, String k6, String... arguments) throws IOException {
        List<String> command = new ArrayList<>(List.of(k6));
        command.addAll(List.of(arguments));
        Path log = Files.createTempFile("testforge-k6-check", ".log");
        try {
            ProcessBuilder builder = new ProcessBuilder(command)
                    .directory(project.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile());
            // the check never needs a target or a token: nothing of the run's environment reaches it
            builder.environment().keySet().removeIf(name -> name.startsWith("TESTFORGE_") || name.startsWith("K6_"));
            builder.environment().put("K6_NO_USAGE_REPORT", "true");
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

    private static String firstLine(String text) {
        return text.lines().filter(line -> !line.isBlank()).findFirst().orElse("(no output)").strip();
    }

    private static String lastLine(String text) {
        List<String> lines = text.lines().filter(line -> !line.isBlank()).toList();
        return lines.isEmpty() ? "(no output)" : lines.getLast().strip();
    }
}
