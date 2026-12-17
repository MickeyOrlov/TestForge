package io.testforge.console;

import java.nio.file.Path;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Where the console reads a project's runs from. Every directory is relative
 * to {@code root} unless absolute; the defaults are what {@code module-quality}
 * and {@code module-reporting} write when left alone.
 *
 * <pre>
 * forge:
 *   console:
 *     enabled: true                        # the launcher sets it; off in any other application
 *     root: .                              # the project directory
 *     quality-dir: build/quality           # quality.json, release.json
 *     runs-dir: build/testforge-artifacts  # one directory per run, each with manifest.json
 *     history-dir: build/quality/history   # run-*.json, one entry per judged run
 *     max-file-bytes: 5242880              # a larger artifact is listed, never served
 *     allowed-hosts: [localhost, 127.0.0.1, "[::1]"]
 *     jobs-file: testforge.yml             # the only commands the console can start
 *     audit-file: build/testforge-console/audit.jsonl   # one line per start, cancel, refusal
 *     max-log-lines: 2000                  # newest output lines kept per job run
 *     quality-config: quality.yml          # where decisions add forge.quality.accepted entries
 *     quality-command: module-quality/build/install/testforge-quality/bin/testforge-quality  # promotes the baseline
 *     max-accept-days: 90                  # the furthest an acceptance may run until
 *     testgen-config: testgen.yml          # forge.api-discovery.specs and forge.testgen of the Generate view
 *     testgen-command: module-testgen/build/install/testforge-testgen/bin/testforge-testgen  # generates tests
 * </pre>
 *
 * @param enabled      serve the console; the {@code testforge-console} launcher switches it on
 * @param root         the project directory the others are resolved against
 * @param qualityDir   {@code forge.quality.output-dir} of the project
 * @param runsDir      the run index root, {@code forge.quality.artifacts-root} of the project
 * @param historyDir   {@code forge.quality.history.dir} of the project
 * @param maxFileBytes the largest artifact file served
 * @param allowedHosts {@code Host} header names accepted; anything else is refused (DNS rebinding)
 * @param jobsFile     the declared jobs ({@link ConsoleJobs}); without it the console starts nothing
 * @param auditFile    where every action is appended
 * @param maxLogLines  newest output lines kept per job run
 * @param qualityConfig  the project's forge.quality YAML, the file accept and quarantine edit
 * @param qualityCommand testforge-quality, which a baseline promotion runs; without it there is none
 * @param maxAcceptDays  the furthest {@code until} an acceptance may have
 * @param testgenConfig  the project's forge.api-discovery and forge.testgen YAML: the specs Generate offers and
 *                       {@code forge.testgen.output-dir}, the only directory it writes to
 * @param testgenCommand testforge-testgen, which Generate runs into a temporary directory; without it there is none
 */
@ConfigurationProperties(prefix = "forge.console")
public record ConsoleProperties(boolean enabled, String root, String qualityDir, String runsDir, String historyDir,
                                Long maxFileBytes, List<String> allowedHosts, String jobsFile, String auditFile,
                                Integer maxLogLines, String qualityConfig, String qualityCommand,
                                Integer maxAcceptDays, String testgenConfig, String testgenCommand) {

    /** Without Generate's settings: both at their defaults. */
    public ConsoleProperties(boolean enabled, String root, String qualityDir, String runsDir, String historyDir,
                             Long maxFileBytes, List<String> allowedHosts, String jobsFile, String auditFile,
                             Integer maxLogLines, String qualityConfig, String qualityCommand,
                             Integer maxAcceptDays) {
        this(enabled, root, qualityDir, runsDir, historyDir, maxFileBytes, allowedHosts, jobsFile, auditFile,
                maxLogLines, qualityConfig, qualityCommand, maxAcceptDays, null, null);
    }

    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public ConsoleProperties {
        root = blank(root) ? "." : root;
        qualityDir = blank(qualityDir) ? "build/quality" : qualityDir;
        runsDir = blank(runsDir) ? "build/testforge-artifacts" : runsDir;
        historyDir = blank(historyDir) ? "build/quality/history" : historyDir;
        maxFileBytes = maxFileBytes == null ? 5L * 1024 * 1024 : maxFileBytes;
        allowedHosts = allowedHosts == null || allowedHosts.isEmpty()
                ? List.of("localhost", "127.0.0.1", "[::1]") : List.copyOf(allowedHosts);
        jobsFile = blank(jobsFile) ? "testforge.yml" : jobsFile;
        auditFile = blank(auditFile) ? "build/testforge-console/audit.jsonl" : auditFile;
        maxLogLines = maxLogLines == null || maxLogLines < 1 ? 2000 : maxLogLines;
        qualityConfig = blank(qualityConfig) ? "quality.yml" : qualityConfig;
        qualityCommand = blank(qualityCommand) ? null : qualityCommand;
        maxAcceptDays = maxAcceptDays == null || maxAcceptDays < 1 ? 90 : maxAcceptDays;
        testgenConfig = blank(testgenConfig) ? "testgen.yml" : testgenConfig;
        testgenCommand = blank(testgenCommand) ? null : testgenCommand;
    }

    /** The defaults, reading the project in {@code root}. */
    public static ConsoleProperties of(String root) {
        return new ConsoleProperties(true, root, null, null, null, null, null, null, null, null, null, null, null);
    }

    Path rootPath() {
        return Path.of(root).toAbsolutePath().normalize();
    }

    Path resolve(String dir) {
        Path path = Path.of(dir);
        return (path.isAbsolute() ? path : rootPath().resolve(path)).normalize();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
