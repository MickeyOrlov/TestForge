package io.testforge.run;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

/**
 * Copies the JUnit XML the job's command wrote into the run directory, where module-quality reads it as it
 * reads a Gradle run's. A report older than the command is a previous run's and stays behind: counted, never
 * copied, so a run that wrote nothing is not judged on yesterday's results.
 */
final class JunitCollector {

    /** File systems keep modification times at a coarser grain than the clock: a little slack. */
    private static final long SLACK_MILLIS = 2_000;

    record Collected(int files, int stale) {
    }

    private JunitCollector() {
    }

    /**
     * @param workdir   the job's working directory; {@code dirs} are relative to it
     * @param notBefore when the command started
     * @param target    {@code <run>/junit}: each declared directory gets a numbered folder under it
     */
    static Collected collect(Path workdir, List<String> dirs, Instant notBefore, Path target) throws IOException {
        int files = 0;
        int stale = 0;
        for (int i = 0; i < dirs.size(); i++) {
            Path root = workdir.resolve(dirs.get(i)).normalize();
            if (!root.startsWith(workdir) || !Files.exists(root)) {
                continue;
            }
            List<Path> reports;
            try (Stream<Path> walk = Files.walk(root)) {
                reports = walk.filter(Files::isRegularFile)
                        .filter(file -> file.getFileName().toString().endsWith(".xml"))
                        .sorted().toList();
            }
            for (Path report : reports) {
                if (Files.getLastModifiedTime(report).toMillis() + SLACK_MILLIS < notBefore.toEpochMilli()) {
                    stale++;
                    continue;
                }
                Path relative = Files.isDirectory(root) ? root.relativize(report) : report.getFileName();
                Path copy = target.resolve(String.valueOf(i + 1)).resolve(relative.toString());
                Files.createDirectories(copy.getParent());
                Files.copy(report, copy, StandardCopyOption.REPLACE_EXISTING);
                files++;
            }
        }
        return new Collected(files, stale);
    }
}
