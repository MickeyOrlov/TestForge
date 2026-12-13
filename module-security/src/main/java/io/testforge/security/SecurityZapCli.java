package io.testforge.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.parser.OpenAPIV3Parser;
import io.swagger.v3.parser.core.models.ParseOptions;
import io.testforge.artifact.ArtifactSink;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;

/**
 * The process bridge module-security-audit runs for its ZAP engine: the reviewed active scan of this
 * module, unchanged, started as a command. Private job input arrives on stdin; the security v1 report
 * leaves on stdout and nothing else does — library logging is moved to stderr before it starts.
 *
 * <p>Input (strict JSON, at most 64 KiB): {@code target}, {@code allowedHost}, {@code openApi} (absolute
 * path of a local OpenAPI 3.0 document), {@code docker} (absolute path of the Docker CLI), {@code
 * maxRequests}, {@code maxRequestsPerSecond}, {@code timeBudgetSeconds}, and optionally {@code role}
 * with {@code credential} ({@link SecurityBridgeCredential}): the gateway then sends the credential on
 * every scoped request, and ZAP never sees it. Exit 0 with a report — a scan
 * that could not complete is a report too, with not_measured coverage — 2 on invalid input, 3 when no
 * report could be produced. Neither input values nor causes are ever printed.
 */
public final class SecurityZapCli {
    static final int MAX_INPUT = 64 * 1024;
    private static final Set<String> FIELDS =
            Set.of(
                    "target",
                    "allowedHost",
                    "openApi",
                    "docker",
                    "maxRequests",
                    "maxRequestsPerSecond",
                    "timeBudgetSeconds");

    private SecurityZapCli() {}

    /** Runs one scan; {@code workDirectory} is private to this invocation and receives the run files. */
    static int run(InputStream in, OutputStream out, Path workDirectory, ZapEngineFactory engines) {
        try {
            byte[] bytes = in.readNBytes(MAX_INPUT + 1);
            if (bytes.length > MAX_INPUT) return 2;
            JsonNode job = new ObjectMapper().readTree(bytes);
            if (job == null || !job.isObject()) return 2;
            var credential = SecurityBridgeCredential.parse(job);
            int optional = credential.anonymous() ? 0 : SecurityBridgeCredential.FIELDS.size();
            if (job.size() != FIELDS.size() + optional) return 2;
            for (String field : FIELDS) if (!job.has(field)) return 2;
            Path openApi = absolute(text(job, "openApi"));
            Path docker = absolute(text(job, "docker"));
            if (!Files.isRegularFile(openApi) || !Files.isExecutable(docker)) return 2;
            var active =
                    new SecurityActiveProperties(
                            true,
                            true,
                            List.of(text(job, "allowedHost")),
                            number(job, "maxRequestsPerSecond"),
                            number(job, "maxRequests"),
                            Duration.ofSeconds(number(job, "timeBudgetSeconds")),
                            null,
                            null,
                            credential.role(),
                            SecurityActiveProperties.Mode.API,
                            null);
            var options = new ParseOptions();
            options.setResolve(false);
            OpenAPI document =
                    new OpenAPIV3Parser()
                            .readContents(Files.readString(openApi), null, options)
                            .getOpenAPI();
            if (document == null) return 2;
            SecurityCollector collector = new SecurityCollector(10000);
            new SecurityActiveRunner(
                            active,
                            collector,
                            engines.create(docker.toString()),
                            credential::credential)
                    .scan(document, text(job, "target"));
            Path output = workDirectory.resolve("security");
            new SecurityRunner(
                            new SecurityProperties(null, output.toString(), null, null, null, null),
                            collector,
                            ArtifactSink.NO_OP,
                            () -> true,
                            () -> Set.of("active"))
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

    /** Seam for tests; production always uses the pinned Docker ZAP engine. */
    @FunctionalInterface
    interface ZapEngineFactory {
        ZapEngine create(String docker);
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
                        ? run(System.in, report, Path.of("").toAbsolutePath(), DockerZapEngine::new)
                        : 2;
        report.flush();
        System.exit(code);
    }
}
