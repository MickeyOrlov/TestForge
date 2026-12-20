package io.testforge.run;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.List;

/**
 * Copies the JUnit XML the job's command wrote into the run directory, where module-quality reads it as it
 * reads a Gradle run's. A report older than the command is a previous run's and stays behind: counted, never
 * copied, so a run that wrote nothing is not judged on yesterday's results.
 */
final class JunitCollector {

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
        WrittenFiles.Found found = WrittenFiles.find(workdir, dirs, ".xml", notBefore);
        for (WrittenFiles.Written report : found.written()) {
            Path relative = Files.isDirectory(report.root()) ? report.root().relativize(report.file())
                    : report.file().getFileName();
            Path copy = target.resolve(String.valueOf(report.index() + 1)).resolve(relative.toString());
            Files.createDirectories(copy.getParent());
            Files.copy(report.file(), copy, StandardCopyOption.REPLACE_EXISTING);
        }
        return new Collected(found.written().size(), found.stale());
    }
}
