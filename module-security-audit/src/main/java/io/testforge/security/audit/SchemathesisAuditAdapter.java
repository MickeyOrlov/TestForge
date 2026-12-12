package io.testforge.security.audit;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.testforge.security.audit.SecurityAuditProfile.Asset;
import io.testforge.security.audit.SecurityAuditProfile.Engine;
import io.testforge.security.audit.SecurityAuditProfile.Layer;
import io.testforge.security.audit.SecurityAuditProfile.TargetKind;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * The application layer's Schemathesis engine. It does not drive Schemathesis itself: it starts
 * module-api-fuzz's fuzz run as a command ({@code io.testforge.api.fuzz.ApiFuzzAuditCli}) on the
 * application's own classpath, so the generated method policy (GET, HEAD and OPTIONS only, unexpected
 * methods suppressed in the coverage phase), the command, the report ingestion and the redaction stay
 * the ones module-api-fuzz already proves. That command prints a security v1 report, which the executor
 * imports under engine SCHEMATHESIS. This module still compiles against core only.
 *
 * <p>Trusted application configuration, never profile data: the Java executable, the classpath holding
 * module-api-fuzz, the absolute path of the Schemathesis CLI and its exact release, an alias for every
 * read-only operation the asset's OpenAPI document declares ({@code "GET /items/{id}" -> "item-read"}),
 * the examples per operation and a fixed seed, so a run can be reproduced. Schemathesis sends requests
 * straight to the service, so the asset must sit in the profile's explicit allowlist like every other
 * target. Version 1 fuzzes without credentials: an asset with a credential reference is refused.
 *
 * <p>Findings are {@code low}: a server error or a schema violation is a defect to investigate, not
 * proof of an exploitable vulnerability. An operation Schemathesis finished no scenario for, a failed
 * run, a different release or a finding on an operation without an alias stays not_measured.
 */
public final class SchemathesisAuditAdapter implements SecurityAuditAdapter {
    static final String BRIDGE = "io.testforge.api.fuzz.ApiFuzzAuditCli";

    private static final long CLEANUP_MARGIN_SECONDS = 30;
    private final Path java;
    private final List<Path> classpath;
    private final Path schemathesis;
    private final String version;
    private final Map<String, String> operationAliases;
    private final int maxExamples;
    private final long seed;
    private final int timeBudgetSeconds;

    /**
     * @param version the exact Schemathesis release the CLI reports (module-api-fuzz is tested with
     *     4.24.3); the profile's engine version must match it
     * @param operationAliases every read-only {@code "METHOD /template"} operation of the document, each
     *     with a distinct alias
     */
    public SchemathesisAuditAdapter(
            Path java,
            List<Path> classpath,
            Path schemathesis,
            String version,
            Map<String, String> operationAliases,
            int maxExamples,
            long seed,
            int timeBudgetSeconds) {
        this.java = AuditBridgeCommands.executable(java, "Schemathesis");
        this.schemathesis = AuditBridgeCommands.executable(schemathesis, "Schemathesis");
        this.classpath = AuditBridgeCommands.classpath(classpath, "Schemathesis");
        new SecurityAuditProfile.EnginePolicy(Engine.SCHEMATHESIS, true, version);
        if (!version.matches("[0-9]{1,4}\\.[0-9]{1,4}\\.[0-9]{1,4}"))
            throw SecurityAuditProfile.invalid("Schemathesis version is an exact x.y.z release");
        this.version = version;
        if (operationAliases == null || operationAliases.isEmpty() || operationAliases.size() > 1000)
            throw SecurityAuditProfile.invalid(
                    "Schemathesis adapter needs an alias per fuzzed operation");
        operationAliases.forEach(
                (operation, alias) -> {
                    if (operation == null
                            || !operation.matches("(GET|HEAD|OPTIONS) /[^\\s]{0,2000}"))
                        throw SecurityAuditProfile.invalid(
                                "Schemathesis operations are read-only 'METHOD /template' keys");
                    SecurityAuditProfile.alias(alias);
                });
        if (operationAliases.values().stream().distinct().count() != operationAliases.size())
            throw SecurityAuditProfile.invalid("Schemathesis operation aliases must be distinct");
        this.operationAliases = Map.copyOf(operationAliases);
        // module-api-fuzz's bridge accepts 1-1000 examples and at most an hour
        if (maxExamples < 1
                || maxExamples > 1000
                || seed < 0
                || timeBudgetSeconds < 1
                || timeBudgetSeconds > 3600)
            throw SecurityAuditProfile.invalid(
                    "Schemathesis adapter budgets exceed module-api-fuzz bounds");
        this.maxExamples = maxExamples;
        this.seed = seed;
        this.timeBudgetSeconds = timeBudgetSeconds;
    }

    @Override
    public Engine engine() {
        return Engine.SCHEMATHESIS;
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
            throw SecurityAuditProfile.invalid(
                    "Schemathesis fuzzes application URLs with a local OpenAPI");
        if (asset.credentialRef() != null)
            throw SecurityAuditProfile.invalid(
                    "Schemathesis adapter v1 does not fuzz with credentials; refusing an anonymous run");
        URI target = SecurityAuditTargets.url(asset.location());
        Path openApi = Path.of(asset.openApi()).toAbsolutePath().normalize();
        if (!Files.isRegularFile(openApi))
            throw SecurityAuditProfile.invalid(
                    "Schemathesis asset OpenAPI document is not a local file");
        long remaining = TimeUnit.NANOSECONDS.toSeconds(context.remainingNanos());
        long budget = Math.min(timeBudgetSeconds, remaining - CLEANUP_MARGIN_SECONDS);
        if (budget < 1)
            throw SecurityAuditProfile.invalid("Schemathesis run does not fit the remaining run");
        var job = new LinkedHashMap<String, Object>();
        job.put("target", target.toString().replaceAll("/+$", ""));
        job.put("openApi", openApi.toString());
        job.put("schemathesis", schemathesis.toString());
        job.put("version", version);
        job.put("operations", operationAliases.keySet().stream().sorted().toList());
        job.put("maxExamples", maxExamples);
        job.put("seed", seed);
        job.put("timeoutSeconds", (int) budget);
        return new SecurityAuditCommand(
                java,
                AuditBridgeCommands.javaArguments(context.directory(), classpath, BRIDGE),
                new ObjectMapper().writeValueAsBytes(job),
                operationAliases,
                Set.of(0));
    }

    @Override
    public String toString() {
        return "SchemathesisAuditAdapter[" + version + ",redacted]";
    }
}
