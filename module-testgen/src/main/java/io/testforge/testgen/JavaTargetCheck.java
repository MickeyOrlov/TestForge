package io.testforge.testgen;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * The Java target's own check: {@code javac} over everything under the
 * output's {@code src/test/java}, generated and kept files together. Output
 * that does not compile fails the generation instead of whoever runs it next.
 */
final class JavaTargetCheck {

    static final int MAX_ERRORS = 20;

    /** What generated tests import; each must be on a file classpath for the check to mean anything. */
    static final List<String> REQUIRED_CLASSES = List.of(
            "io.testforge.core.TestForgeCoreAutoConfiguration",
            "io.testforge.http.ApiClient",
            "io.testforge.auth.AsUser",
            "io.restassured.response.Response",
            "org.junit.jupiter.api.Test",
            "org.springframework.boot.test.context.SpringBootTest",
            "org.springframework.boot.autoconfigure.ImportAutoConfiguration",
            "org.springframework.beans.factory.annotation.Autowired",
            "org.springframework.context.annotation.PropertySource");

    /**
     * @param compiled {@code true} or {@code false}, or {@code null} when the
     *        check could not run ({@code skipped} says why)
     */
    record Result(Boolean compiled, List<String> errors, String skipped) {
    }

    private JavaTargetCheck() {
    }

    static Result compile(Path sourceRoot, Path classesDir) {
        List<Path> files;
        try (var walk = Files.walk(sourceRoot)) {
            files = walk.filter(path -> path.toString().endsWith(".java")).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to list " + sourceRoot, e);
        }
        if (files.isEmpty()) {
            return new Result(true, List.of(), null);
        }
        Set<String> classpath = new LinkedHashSet<>();
        for (String entry : System.getProperty("java.class.path", "").split(File.pathSeparator)) {
            if (!entry.isBlank()) {
                classpath.add(entry);
            }
        }
        for (String required : REQUIRED_CLASSES) {
            URL location = locate(required);
            if (location == null) {
                return new Result(null, List.of(), required + " is not on the classpath: the Java target needs "
                        + "module-http, module-auth, REST Assured, JUnit and spring-boot-test next to module-testgen");
            }
            if (!"file".equals(location.getProtocol())) {
                return new Result(null, List.of(), required + " was loaded from " + location
                        + ", which javac cannot read (a Spring Boot fat jar, for example); generate from a test task");
            }
            try {
                classpath.add(Path.of(location.toURI()).toString());
            } catch (URISyntaxException | IllegalArgumentException e) {
                return new Result(null, List.of(), required + " has an unreadable location " + location);
            }
        }
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            return new Result(null, List.of(), "no system Java compiler (the JVM is a JRE, not a JDK)");
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fileManager =
                compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            Files.createDirectories(classesDir);
            List<String> options = List.of(
                    "-classpath", String.join(File.pathSeparator, classpath),
                    "-d", classesDir.toString(),
                    "-encoding", "UTF-8",
                    "-proc:none",
                    "-parameters",
                    "-Xlint:none");
            boolean ok = Boolean.TRUE.equals(compiler.getTask(null, fileManager, diagnostics, options, null,
                    fileManager.getJavaFileObjectsFromFiles(files.stream().map(Path::toFile).toList())).call());
            List<String> errors = errors(sourceRoot, diagnostics);
            if (!ok && errors.isEmpty()) {
                errors = List.of("the compiler failed without reporting an error");
            }
            return new Result(ok, errors, null);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to compile " + sourceRoot, e);
        }
    }

    private static URL locate(String className) {
        try {
            Class<?> type = Class.forName(className, false, JavaTargetCheck.class.getClassLoader());
            CodeSource source = type.getProtectionDomain().getCodeSource();
            return source == null ? null : source.getLocation();
        } catch (ClassNotFoundException | LinkageError e) {
            return null;
        }
    }

    private static List<String> errors(Path sourceRoot, DiagnosticCollector<JavaFileObject> diagnostics) {
        List<String> errors = new ArrayList<>();
        int total = 0;
        for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics.getDiagnostics()) {
            if (diagnostic.getKind() != Diagnostic.Kind.ERROR) {
                continue;
            }
            total++;
            if (errors.size() < MAX_ERRORS) {
                String file = diagnostic.getSource() == null ? "(no file)"
                        : relative(sourceRoot, Path.of(diagnostic.getSource().toUri()));
                errors.add(file + ":" + diagnostic.getLineNumber() + ": "
                        + diagnostic.getMessage(Locale.ROOT).lines().findFirst().orElse(""));
            }
        }
        if (total > errors.size()) {
            errors.add("... and " + (total - errors.size()) + " more");
        }
        return List.copyOf(errors);
    }

    private static String relative(Path root, Path file) {
        return file.startsWith(root) ? root.relativize(file).toString().replace(File.separatorChar, '/')
                : file.getFileName().toString();
    }
}
