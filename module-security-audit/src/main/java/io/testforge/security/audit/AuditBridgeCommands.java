package io.testforge.security.audit;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

/** Shared shape of the adapters that start a Java bridge process on the application's classpath. */
final class AuditBridgeCommands {
    private AuditBridgeCommands() {}

    static Path executable(Path path, String engine) {
        if (path == null || !path.isAbsolute() || !path.normalize().equals(path))
            throw SecurityAuditProfile.invalid(engine + " adapter executables must be absolute paths");
        return path;
    }

    static List<Path> classpath(List<Path> classpath, String engine) {
        if (classpath == null
                || classpath.isEmpty()
                || classpath.size() > 2000
                || classpath.stream()
                        .anyMatch(
                                p ->
                                        p == null
                                                || !p.isAbsolute()
                                                || p.toString().contains("\"")
                                                || p.toString().contains("\\")
                                                || p.toString()
                                                        .chars()
                                                        .anyMatch(Character::isISOControl)))
            throw SecurityAuditProfile.invalid(
                    engine + " adapter needs an absolute bridge classpath");
        return List.copyOf(classpath);
    }

    /**
     * A real classpath is longer than one command argument may be: a Java argument file in the
     * job's private directory carries it. Returns the JVM arguments that start {@code mainClass}.
     */
    static List<String> javaArguments(Path directory, List<Path> classpath, String mainClass)
            throws Exception {
        Path arguments = directory.resolve("bridge.args");
        Files.writeString(
                arguments,
                "-cp \""
                        + classpath.stream()
                                .map(Path::toString)
                                .collect(Collectors.joining(File.pathSeparator))
                        + "\"\n");
        return List.of("-Xmx512m", "@" + arguments, mainClass);
    }
}
