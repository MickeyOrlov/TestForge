package io.testforge.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.testforge.artifact.ArtifactSink;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Set;

/**
 * The process bridge module-security-audit runs for its testssl.sh engine: this module's reviewed TLS
 * assessment ({@link DockerTestsslEngine} and {@link TestsslAssessment}), unchanged, started as a
 * command. Private job input arrives on stdin; the security v1 report leaves on stdout and nothing
 * else does — library logging is moved to stderr before it starts.
 *
 * <p>Input (strict JSON, at most 64 KiB): {@code target} ({@code https://host:port}, nothing more),
 * {@code docker} (absolute path of the Docker CLI), {@code hostAliases} (host names the container
 * resolves to the Docker host, for an endpoint served on the machine running the scan) and {@code
 * timeBudgetSeconds}. Only the JDK-independent testssl.sh assessment runs: the pinned image, its fixed
 * policy, and findings that carry identifiers but never testssl.sh's observed values. Exit 0 with a
 * report — a run that did not complete is a report too, with {@code tls-testssl} not_measured — 2 on
 * invalid input, 3 when no report could be produced. Neither input values nor causes are printed.
 */
public final class SecurityTestsslCli {
    static final int MAX_INPUT = 64 * 1024;
    static final int MAX_ALIASES = 16;
    private static final Set<String> FIELDS =
            Set.of("target", "docker", "hostAliases", "timeBudgetSeconds");

    private SecurityTestsslCli() {}

    /** Runs one assessment; {@code workDirectory} is private to this invocation. */
    static int run(InputStream in, OutputStream out, Path workDirectory, EngineFactory engines) {
        try {
            byte[] bytes = in.readNBytes(MAX_INPUT + 1);
            if (bytes.length > MAX_INPUT) return 2;
            JsonNode job = new ObjectMapper().readTree(bytes);
            if (job == null || !job.isObject() || job.size() != FIELDS.size()) return 2;
            for (String field : FIELDS) if (!job.has(field)) return 2;
            URI target = endpoint(text(job, "target"));
            Path docker = absolute(text(job, "docker"));
            if (!Files.isExecutable(docker)) return 2;
            JsonNode aliasNodes = job.path("hostAliases");
            if (!aliasNodes.isArray() || aliasNodes.size() > MAX_ALIASES) return 2;
            var aliases = new ArrayList<String>();
            for (JsonNode alias : aliasNodes) {
                if (!alias.isTextual()) return 2;
                aliases.add(alias.textValue());
            }
            // The record checks the aliases and the budget, and keeps module-security's pinned image.
            var testssl =
                    new SecurityTransportProperties.Testssl(
                            true,
                            true,
                            null,
                            Duration.ofSeconds(number(job, "timeBudgetSeconds")),
                            aliases);
            SecurityCollector collector = new SecurityCollector(10000);
            collector.observedBlock("transport");
            String label = target.getScheme() + "://" + target.getHost() + ":" + target.getPort();
            Path scratch = Files.createDirectory(workDirectory.resolve("testssl"));
            TestsslEngine.Result result;
            try {
                result =
                        engines.create(docker.toString())
                                .execute(
                                        scratch,
                                        target.getHost() + ":" + target.getPort(),
                                        testssl);
            } catch (Exception e) {
                result = new TestsslEngine.Result(null, TestsslEngine.Phase.EXECUTION, -1);
            } finally {
                // testssl.sh's raw JSON holds observed values; it never outlives the assessment.
                TestsslAssessment.delete(scratch);
            }
            new TestsslAssessment(collector).apply(label, result);
            Path output = workDirectory.resolve("security");
            new SecurityRunner(
                            new SecurityProperties(null, output.toString(), null, null, null, null),
                            collector,
                            ArtifactSink.NO_OP,
                            () -> true,
                            () -> Set.of("transport"))
                    .run();
            out.write(auditChecks(Files.readAllBytes(output.resolve("security-findings.json"))));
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

    /**
     * The audit's check names are lower-case and dash-separated; testssl.sh's ids keep their own case
     * and underscores ({@code testssl-TLS1_1} becomes {@code testssl-tls1-1}). Ids follow their checks.
     */
    static byte[] auditChecks(byte[] report) throws java.io.IOException {
        var mapper = new ObjectMapper();
        JsonNode root = mapper.readTree(report);
        for (JsonNode finding : root.path("findings")) {
            var f = (com.fasterxml.jackson.databind.node.ObjectNode) finding;
            String check = auditCheck(f.path("check").asText());
            f.put("id", check + " " + f.path("target").asText());
            f.put("check", check);
        }
        for (JsonNode row : root.path("coverage"))
            ((com.fasterxml.jackson.databind.node.ObjectNode) row)
                    .put("check", auditCheck(row.path("check").asText()));
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(root);
    }

    static String auditCheck(String check) {
        return check.toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
    }

    /** Seam for tests; production always uses the pinned Docker testssl.sh engine. */
    @FunctionalInterface
    interface EngineFactory {
        TestsslEngine create(String docker);
    }

    /** {@code https://host:port} exactly: no credentials, path, query or fragment. */
    static URI endpoint(String value) {
        URI uri = URI.create(value);
        if (!"https".equals(uri.getScheme())
                || uri.getHost() == null
                || uri.getPort() < 1
                || uri.getRawUserInfo() != null
                || !(uri.getRawPath() == null || uri.getRawPath().isEmpty())
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null
                || !uri.getHost().matches("[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?"))
            throw new IllegalArgumentException("testssl.sh targets are https://host:port");
        return uri;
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
                        ? run(
                                System.in,
                                report,
                                Path.of("").toAbsolutePath(),
                                DockerTestsslEngine::new)
                        : 2;
        report.flush();
        System.exit(code);
    }
}
