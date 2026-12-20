package io.testforge.run;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The {@code testforge} command:
 *
 * <pre>
 * testforge run &lt;job&gt; [--project dir] [--artifacts dir] [--run-id id]
 * </pre>
 *
 * Runs a job {@code testforge.yml} declares through the recording proxy (see {@link TestforgeRun}) and exits:
 *
 * <ul>
 *   <li>{@value #PASS} — the command exited 0;</li>
 *   <li>{@value #FAILED} — the command failed or timed out: the run directory still holds its evidence;</li>
 *   <li>{@value #REFUSED} — the job is not declared, not valid (an upstream outside its targets) or could not
 *       start: nothing ran;</li>
 *   <li>{@value #USAGE} — the command line is wrong.</li>
 * </ul>
 *
 * The verdict is the quality gate's, read from the run directory:
 * {@code testforge-quality check --set junit-results=<run>/junit --set run-id=<id>}.
 */
public final class RunCli {

    static final int PASS = 0;
    static final int FAILED = 1;
    static final int REFUSED = 2;
    static final int USAGE = 64;

    private RunCli() {
    }

    public static void main(String[] args) {
        // the libraries log through SLF4J and the command ships no provider: its own output is the report
        System.setProperty("slf4j.internal.verbosity", "ERROR");
        System.exit(run(args, System.out, System.err));
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        List<String> arguments = new ArrayList<>(List.of(args));
        if (arguments.isEmpty() || !arguments.removeFirst().equals("run")) {
            return usage(err, "the only command is run");
        }
        String job = null;
        Path project = Path.of(".");
        Path artifacts = Path.of("build/testforge-artifacts");
        String runId = null;
        for (int i = 0; i < arguments.size(); i++) {
            String argument = arguments.get(i);
            if (argument.startsWith("--")) {
                if (i + 1 >= arguments.size()) {
                    return usage(err, argument + " takes a value");
                }
                String value = arguments.get(++i);
                switch (argument) {
                    case "--project" -> project = Path.of(value);
                    case "--artifacts" -> artifacts = Path.of(value);
                    case "--run-id" -> runId = value;
                    default -> {
                        return usage(err, "unknown option " + argument);
                    }
                }
            } else if (job == null) {
                job = argument;
            } else {
                return usage(err, "one job at a time");
            }
        }
        if (job == null) {
            return usage(err, "which job?");
        }
        try {
            TestforgeRun.Result result = new TestforgeRun(project, artifacts, out).run(job, runId);
            out.println("testforge run " + result.job() + ": exit " + result.exitCode()
                    + (result.timedOut() ? " (timed out)" : "") + ", " + result.exchanges() + " exchanges"
                    + (result.har() == null ? "" : " (" + result.har().judged() + " from HAR)") + ", "
                    + result.junitFiles() + " JUnit files" + (result.staleJunitFiles() > 0
                    ? " (" + result.staleJunitFiles() + " older than the run left out)" : ""));
            out.println("  run " + result.runId() + ": " + result.runDirectory());
            out.println("  measured: " + (result.measured().isEmpty() ? "nothing" : String.join(", ", result.measured())));
            new java.util.TreeMap<>(result.notMeasured()).forEach((report, why) ->
                    out.println("  NOT MEASURED " + report + ": " + why));
            out.println("  judge it: testforge-quality check --set junit-results=" + result.junitDirectory()
                    + " --set artifacts-root=" + result.runDirectory().getParent() + " --set run-id=" + result.runId());
            return result.passed() ? PASS : FAILED;
        } catch (TestforgeRun.Refused e) {
            err.println("testforge run: " + e.getMessage());
            return REFUSED;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            err.println("testforge run: interrupted");
            return FAILED;
        } catch (java.io.IOException | RuntimeException e) {
            err.println("testforge run: " + e.getMessage());
            return REFUSED;
        }
    }

    private static int usage(PrintStream err, String problem) {
        err.println("testforge: " + problem);
        err.println("usage: testforge run <job> [--project dir] [--artifacts dir] [--run-id id]");
        return USAGE;
    }
}
