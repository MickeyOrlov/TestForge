package io.testforge.security.audit;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.testforge.security.audit.SecurityAuditProfile.Asset;
import io.testforge.security.audit.SecurityAuditProfile.Engine;
import io.testforge.security.audit.SecurityAuditProfile.Layer;
import io.testforge.security.audit.SecurityAuditProfile.TargetKind;

import java.io.File;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * The application layer's ZAP engine. It does not drive ZAP itself: it starts module-security's reviewed
 * active scan as a command ({@code io.testforge.security.SecurityZapCli}) on the application's own
 * classpath, so the scoped read-only gateway, the pinned image, the reviewed rules and the redaction
 * stay the ones module-security already proves. That command prints a security v1 report, which the
 * executor imports under engine ZAP. This module still compiles against core only.
 *
 * <p>Trusted application configuration, never profile data: the Java and Docker executables, the
 * classpath holding module-security, the pinned ZAP release and an explicit alias for every operation
 * the asset's OpenAPI document declares ({@code "GET /owners/{id}" -> "owner-read"}). Version 1 scans
 * without credentials: an asset with a credential reference is refused rather than scanned
 * anonymously. Auth failures and operations that never answered successfully stay not_measured.
 */
public final class ZapAuditAdapter implements SecurityAuditAdapter {
    static final String BRIDGE = "io.testforge.security.SecurityZapCli";
    /** The fixed alias of module-security's coverage row for requests the gateway kept out of scope. */
    static final String OUTSIDE_SCOPE = "outside-scope";
    /** The fixed alias of module-security's row for a scan that did not complete as a whole. */
    static final String SCAN_RUN = "scan-run";

    private static final long CLEANUP_MARGIN_SECONDS = 60;
    private final Path java;
    private final List<Path> classpath;
    private final Path docker;
    private final String version;
    private final Map<String, String> operationAliases;
    private final int maxRequests;
    private final int maxRequestsPerSecond;
    private final int timeBudgetSeconds;

    /**
     * @param version the ZAP release inside module-security's pinned image (2.17.0 for its default
     *     digest); the profile's engine version must match it
     */
    public ZapAuditAdapter(
            Path java,
            List<Path> classpath,
            Path docker,
            String version,
            Map<String, String> operationAliases,
            int maxRequests,
            int maxRequestsPerSecond,
            int timeBudgetSeconds) {
        this.java = executable(java);
        this.docker = executable(docker);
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
                                                || p.toString().chars().anyMatch(Character::isISOControl)))
            throw SecurityAuditProfile.invalid("ZAP adapter needs an absolute bridge classpath");
        this.classpath = List.copyOf(classpath);
        new SecurityAuditProfile.EnginePolicy(Engine.ZAP, true, version);
        this.version = version;
        if (operationAliases == null || operationAliases.isEmpty() || operationAliases.size() > 1000)
            throw SecurityAuditProfile.invalid("ZAP adapter needs an alias per scanned operation");
        operationAliases.forEach(
                (operation, alias) -> {
                    if (operation == null
                            || !operation.matches("(GET|HEAD|OPTIONS) /[^\\s]{0,2000}"))
                        throw SecurityAuditProfile.invalid(
                                "ZAP operations are read-only 'METHOD /template' keys");
                    SecurityAuditProfile.alias(alias);
                });
        var aliases = new LinkedHashMap<>(operationAliases);
        aliases.put("outside-declared-scope", OUTSIDE_SCOPE);
        aliases.put("run", SCAN_RUN);
        if (aliases.values().stream().distinct().count() != aliases.size())
            throw SecurityAuditProfile.invalid("ZAP operation aliases must be distinct");
        this.operationAliases = Map.copyOf(aliases);
        if (maxRequests < 1
                || maxRequests > 10000
                || maxRequestsPerSecond < 1
                || maxRequestsPerSecond > 20
                || timeBudgetSeconds < 1
                || timeBudgetSeconds > 3600)
            throw SecurityAuditProfile.invalid("ZAP adapter budgets exceed module-security bounds");
        this.maxRequests = maxRequests;
        this.maxRequestsPerSecond = maxRequestsPerSecond;
        this.timeBudgetSeconds = timeBudgetSeconds;
    }

    @Override
    public Engine engine() {
        return Engine.ZAP;
    }

    @Override
    public String version() {
        return version;
    }

    @Override
    public SecurityAuditCommand prepare(SecurityAuditExecutionContext context) throws Exception {
        Asset asset = context.asset();
        if (asset.layer() != Layer.APPLICATION
                || asset.kind() != TargetKind.URL
                || asset.openApi() == null)
            throw SecurityAuditProfile.invalid("ZAP scans application URLs with a local OpenAPI");
        if (asset.credentialRef() != null)
            throw SecurityAuditProfile.invalid(
                    "ZAP adapter v1 does not scan with credentials; refusing an anonymous scan");
        URI target = SecurityAuditTargets.url(asset.location());
        Path openApi = Path.of(asset.openApi()).toAbsolutePath().normalize();
        if (!Files.isRegularFile(openApi))
            throw SecurityAuditProfile.invalid("ZAP asset OpenAPI document is not a local file");
        long remaining = TimeUnit.NANOSECONDS.toSeconds(context.remainingNanos());
        long budget = Math.min(timeBudgetSeconds, remaining - CLEANUP_MARGIN_SECONDS);
        if (budget < 1) throw SecurityAuditProfile.invalid("ZAP scan does not fit the remaining run");
        var job = new LinkedHashMap<String, Object>();
        job.put("target", target.toString().replaceAll("/+$", ""));
        job.put("allowedHost", target.getHost());
        job.put("openApi", openApi.toString());
        job.put("docker", docker.toString());
        job.put("maxRequests", maxRequests);
        job.put("maxRequestsPerSecond", maxRequestsPerSecond);
        job.put("timeBudgetSeconds", (int) budget);
        byte[] input = new ObjectMapper().writeValueAsBytes(job);
        // A real classpath is longer than one command argument may be: a Java argument file in the
        // job's private directory carries it.
        Path arguments = context.directory().resolve("bridge.args");
        Files.writeString(
                arguments,
                "-cp \""
                        + classpath.stream()
                                .map(Path::toString)
                                .collect(Collectors.joining(File.pathSeparator))
                        + "\"\n");
        return new SecurityAuditCommand(
                java,
                List.of("-Xmx512m", "@" + arguments, BRIDGE),
                input,
                operationAliases,
                Set.of(0));
    }

    private static Path executable(Path path) {
        if (path == null || !path.isAbsolute() || !path.normalize().equals(path))
            throw SecurityAuditProfile.invalid("ZAP adapter executables must be absolute paths");
        return path;
    }

    @Override
    public String toString() {
        return "ZapAuditAdapter[" + version + ",redacted]";
    }
}
