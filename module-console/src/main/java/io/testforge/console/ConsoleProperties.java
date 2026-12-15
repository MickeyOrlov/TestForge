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
 * </pre>
 *
 * @param enabled      serve the console; the {@code testforge-console} launcher switches it on
 * @param root         the project directory the others are resolved against
 * @param qualityDir   {@code forge.quality.output-dir} of the project
 * @param runsDir      the run index root, {@code forge.quality.artifacts-root} of the project
 * @param historyDir   {@code forge.quality.history.dir} of the project
 * @param maxFileBytes the largest artifact file served
 * @param allowedHosts {@code Host} header names accepted; anything else is refused (DNS rebinding)
 */
@ConfigurationProperties(prefix = "forge.console")
public record ConsoleProperties(boolean enabled, String root, String qualityDir, String runsDir, String historyDir,
                                Long maxFileBytes, List<String> allowedHosts) {

    public ConsoleProperties {
        root = blank(root) ? "." : root;
        qualityDir = blank(qualityDir) ? "build/quality" : qualityDir;
        runsDir = blank(runsDir) ? "build/testforge-artifacts" : runsDir;
        historyDir = blank(historyDir) ? "build/quality/history" : historyDir;
        maxFileBytes = maxFileBytes == null ? 5L * 1024 * 1024 : maxFileBytes;
        allowedHosts = allowedHosts == null || allowedHosts.isEmpty()
                ? List.of("localhost", "127.0.0.1", "[::1]") : List.copyOf(allowedHosts);
    }

    /** The defaults, reading the project in {@code root}. */
    public static ConsoleProperties of(String root) {
        return new ConsoleProperties(true, root, null, null, null, null, null);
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
