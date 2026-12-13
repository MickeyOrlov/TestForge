package io.testforge.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.testforge.artifact.ArtifactSink;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The process bridge module-security-audit runs for its Nuclei engine: this module's reviewed header
 * scan ({@link SecurityNucleiRunner} with {@link DockerNucleiEngine}), unchanged, started as a command.
 * Private job input arrives on stdin; the security v1 report leaves on stdout and nothing else does —
 * library logging is moved to stderr before it starts.
 *
 * <p>Input (strict JSON, at most 64 KiB): {@code target} (an HTTP(S) origin with an optional literal
 * base path), {@code allowedHost}, {@code paths} (the literal GET pages to scan), {@code docker}
 * (absolute path of the Docker CLI), {@code maxRequests}, {@code maxRequestsPerSecond} and {@code
 * timeBudgetSeconds}, and optionally {@code role} with {@code credential} ({@link
 * SecurityBridgeCredential}): the gateway then sends the credential on every page request, and Nuclei
 * never sees it. Only the pinned image and its one hash-checked template run, through the scoped
 * read-only gateway. Exit 0 with a report — a scan that did not complete is a report too, with its pages
 * not_measured — 2 on invalid input, 3 when no report could be produced. Neither input values nor causes
 * are printed.
 */
public final class SecurityNucleiCli {
    static final int MAX_INPUT = 64 * 1024;
    private static final Set<String> FIELDS =
            Set.of(
                    "target",
                    "allowedHost",
                    "paths",
                    "docker",
                    "maxRequests",
                    "maxRequestsPerSecond",
                    "timeBudgetSeconds");

    private SecurityNucleiCli() {}

    /** Runs one scan; {@code workDirectory} is private to this invocation and receives the run files. */
    static int run(InputStream in, OutputStream out, Path workDirectory, EngineFactory engines) {
        try {
            byte[] bytes = in.readNBytes(MAX_INPUT + 1);
            if (bytes.length > MAX_INPUT) return 2;
            JsonNode job = new ObjectMapper().readTree(bytes);
            if (job == null || !job.isObject()) return 2;
            var credential = SecurityBridgeCredential.parse(job);
            int optional = credential.anonymous() ? 0 : SecurityBridgeCredential.FIELDS.size();
            if (job.size() != FIELDS.size() + optional) return 2;
            for (String field : FIELDS) if (!job.has(field)) return 2;
            Path docker = absolute(text(job, "docker"));
            if (!Files.isExecutable(docker)) return 2;
            JsonNode pathNodes = job.path("paths");
            if (!pathNodes.isArray()) return 2;
            var paths = new ArrayList<String>();
            for (JsonNode path : pathNodes) {
                if (!path.isTextual()) return 2;
                paths.add(path.textValue());
            }
            // The record checks the budgets; the runner checks the target, the allowlist and the pages.
            var nuclei =
                    new SecurityNucleiProperties(
                            true,
                            true,
                            List.of(text(job, "allowedHost")),
                            Duration.ofSeconds(number(job, "timeBudgetSeconds")),
                            number(job, "maxRequests"),
                            number(job, "maxRequestsPerSecond"));
            SecurityCollector collector = new SecurityCollector(10000);
            new SecurityNucleiRunner(
                            nuclei,
                            collector,
                            engines.create(docker.toString()),
                            credential::credential,
                            credential.role())
                    .scanPages(List.copyOf(paths), text(job, "target"));
            Path output = workDirectory.resolve("security");
            new SecurityRunner(
                            new SecurityProperties(null, output.toString(), null, null, null, null),
                            collector,
                            ArtifactSink.NO_OP,
                            () -> true,
                            () -> Set.of("nuclei"))
                    .run();
            out.write(Files.readAllBytes(output.resolve("security-findings.json")));
            out.flush();
            return 0;
        } catch (IllegalArgumentException
                | IllegalStateException
                | com.fasterxml.jackson.core.JsonProcessingException e) {
            return 2;
        } catch (Exception e) {
            return 3;
        }
    }

    /** Seam for tests; production always uses the pinned Docker Nuclei engine. */
    @FunctionalInterface
    interface EngineFactory {
        NucleiEngine create(String docker);
    }

    private static String text(JsonNode job, String field) {
        JsonNode node = job.path(field);
        if (!node.isTextual() || node.textValue().isBlank() || node.textValue().length() > 4096)
            throw new IllegalArgumentException("invalid job field");
        return node.textValue();
    }

    private static int number(JsonNode job, String field) {
        JsonNode node = job.path(field);
        if (!node.isInt()) throw new IllegalArgumentException("invalid job field");
        return node.intValue();
    }

    private static Path absolute(String value) {
        Path path = Path.of(value);
        if (!path.isAbsolute() || !path.normalize().equals(path))
            throw new IllegalArgumentException("paths must be absolute and normalized");
        return path;
    }

    public static void main(String[] args) {
        PrintStream report = System.out;
        // Only the report may reach stdout: everything a library logs goes to stderr from here on.
        System.setOut(System.err);
        int code =
                args.length == 0
                        ? run(System.in, report, Path.of("").toAbsolutePath(), DockerNucleiEngine::new)
                        : 2;
        report.flush();
        System.exit(code);
    }
}
