package io.testforge.security.audit;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.testforge.security.audit.SecurityAuditProfile.Asset;
import io.testforge.security.audit.SecurityAuditProfile.Engine;
import io.testforge.security.audit.SecurityAuditProfile.Layer;
import io.testforge.security.audit.SecurityAuditProfile.TargetKind;

import java.net.URI;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * The network layer's testssl.sh engine. It does not drive testssl.sh itself: it starts module-security's
 * reviewed TLS assessment as a command ({@code io.testforge.security.SecurityTestsslCli}) on the
 * application's own classpath, so the pinned image, the fixed policy (protocols, cipher categories,
 * forward secrecy, certificate, known vulnerabilities) and the evidence redaction stay the ones
 * module-security already proves. That command prints a security v1 report, which the executor imports
 * under engine TESTSSL. This module still compiles against core only.
 *
 * <p>Trusted application configuration, never profile data: the Java and Docker executables, the
 * classpath holding module-security, the testssl.sh release inside its pinned image and the host names
 * the container resolves to the Docker host (for an endpoint served on the scanning machine). The
 * asset's HTTPS URL is reduced to {@code https://host:port}; its path and query never reach the scan.
 * testssl.sh sends vulnerability probes, so the asset must sit in the profile's explicit allowlist like
 * every other target; credentials are refused. A run that did not complete stays not_measured.
 */
public final class TestsslAuditAdapter implements SecurityAuditAdapter {
    static final String BRIDGE = "io.testforge.security.SecurityTestsslCli";
    /** The single alias every finding and coverage row of one endpoint is imported under. */
    static final String ENDPOINT = "endpoint";

    private static final long CLEANUP_MARGIN_SECONDS = 60;
    private static final int MAX_ALIASES = 16;
    private final Path java;
    private final List<Path> classpath;
    private final Path docker;
    private final String version;
    private final List<String> hostAliases;
    private final int timeBudgetSeconds;

    /**
     * @param version the testssl.sh release inside module-security's pinned image (3.2.5 for its
     *     default digest); the profile's engine version must match it
     * @param hostAliases host names the container maps to the Docker host; empty for endpoints it
     *     reaches through ordinary DNS
     */
    public TestsslAuditAdapter(
            Path java,
            List<Path> classpath,
            Path docker,
            String version,
            Set<String> hostAliases,
            int timeBudgetSeconds) {
        this.java = AuditBridgeCommands.executable(java, "testssl.sh");
        this.docker = AuditBridgeCommands.executable(docker, "testssl.sh");
        this.classpath = AuditBridgeCommands.classpath(classpath, "testssl.sh");
        new SecurityAuditProfile.EnginePolicy(Engine.TESTSSL, true, version);
        this.version = version;
        if (hostAliases == null || hostAliases.size() > MAX_ALIASES)
            throw SecurityAuditProfile.invalid("testssl.sh host aliases are at most 16 host names");
        for (String alias : hostAliases)
            if (alias == null
                    || !alias.matches("[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?"))
                throw SecurityAuditProfile.invalid("testssl.sh host aliases are host names");
        this.hostAliases =
                hostAliases.stream().map(a -> a.toLowerCase(Locale.ROOT)).sorted().toList();
        // module-security's testssl.sh properties allow at most 30 minutes
        if (timeBudgetSeconds < 1 || timeBudgetSeconds > 1800)
            throw SecurityAuditProfile.invalid("testssl.sh time budget must be 1 to 1800 seconds");
        this.timeBudgetSeconds = timeBudgetSeconds;
    }

    @Override
    public Engine engine() {
        return Engine.TESTSSL;
    }

    @Override
    public String version() {
        return version;
    }

    @Override
    public SecurityAuditCommand prepare(SecurityAuditExecutionContext context) throws Exception {
        Asset asset = context.asset();
        if (asset.layer() != Layer.NETWORK || asset.kind() != TargetKind.URL)
            throw SecurityAuditProfile.invalid("testssl.sh checks network HTTPS endpoints");
        if (asset.credentialRef() != null)
            throw SecurityAuditProfile.invalid(
                    "testssl.sh adapter does not use credentials; refusing the asset");
        URI target = SecurityAuditTargets.url(asset.location());
        if (!target.getScheme().equals("https"))
            throw SecurityAuditProfile.invalid("testssl.sh checks need an explicit HTTPS endpoint");
        long remaining = TimeUnit.NANOSECONDS.toSeconds(context.remainingNanos());
        long budget = Math.min(timeBudgetSeconds, remaining - CLEANUP_MARGIN_SECONDS);
        if (budget < 1)
            throw SecurityAuditProfile.invalid("testssl.sh run does not fit the remaining run");
        String endpoint =
                "https://"
                        + target.getHost().toLowerCase(Locale.ROOT)
                        + ":"
                        + (target.getPort() < 0 ? 443 : target.getPort());
        var job = new LinkedHashMap<String, Object>();
        job.put("target", endpoint);
        job.put("docker", docker.toString());
        job.put("hostAliases", hostAliases);
        job.put("timeBudgetSeconds", (int) budget);
        return new SecurityAuditCommand(
                java,
                AuditBridgeCommands.javaArguments(context.directory(), classpath, BRIDGE),
                new ObjectMapper().writeValueAsBytes(job),
                Map.of(endpoint, ENDPOINT),
                Set.of(0));
    }

    @Override
    public String toString() {
        return "TestsslAuditAdapter[" + version + ",redacted]";
    }
}
