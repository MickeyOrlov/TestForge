package io.testforge.run;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * The files a job's command wrote under the paths it declares. One rule for JUnit XML and HAR: a file older than
 * the command is a previous run's, counted and left alone, so a run that wrote nothing is not judged on
 * yesterday's files.
 */
final class WrittenFiles {

    /** File systems keep modification times at a coarser grain than the clock: a little slack. */
    private static final long SLACK_MILLIS = 2_000;

    /** @param index the declared path, by position, that {@code file} was found under; {@code root} is that path */
    record Written(int index, Path root, Path file) {
    }

    record Found(List<Written> written, int stale) {
    }

    private WrittenFiles() {
    }

    /**
     * @param workdir   the job's working directory; {@code declared} paths are relative to it
     * @param suffix    the file name's ending, {@code .xml} or {@code .har}
     * @param notBefore when the command started
     */
    static Found find(Path workdir, List<String> declared, String suffix, Instant notBefore) throws IOException {
        List<Written> written = new ArrayList<>();
        int stale = 0;
        for (int i = 0; i < declared.size(); i++) {
            Path root = workdir.resolve(declared.get(i)).normalize();
            if (!root.startsWith(workdir) || !Files.exists(root)) {
                continue;
            }
            List<Path> files;
            try (Stream<Path> walk = Files.walk(root)) {
                files = walk.filter(Files::isRegularFile)
                        .filter(file -> file.getFileName().toString().endsWith(suffix))
                        .sorted().toList();
            }
            for (Path file : files) {
                if (Files.getLastModifiedTime(file).toMillis() + SLACK_MILLIS < notBefore.toEpochMilli()) {
                    stale++;
                } else {
                    written.add(new Written(i, root, file));
                }
            }
        }
        return new Found(List.copyOf(written), stale);
    }
}
