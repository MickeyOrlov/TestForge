package io.testforge.security.audit;

import io.testforge.security.audit.SecurityAuditProfile.Asset;
import io.testforge.security.audit.SecurityAuditProfile.Engine;
import io.testforge.security.audit.SecurityAuditProfile.Layer;
import io.testforge.security.audit.SecurityAuditProfile.TargetKind;

import java.net.URI;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * The services layer's Nuclei engine. It does not drive Nuclei itself: it starts module-security's
 * reviewed header scan as a command ({@code io.testforge.security.SecurityNucleiCli}) on the
 * application's own classpath, so the pinned image, the one hash-checked template, the scoped
 * read-only gateway and the redaction stay the ones module-security already proves. That command
 * prints a security v1 report, which the executor imports under engine NUCLEI. This module still
 * compiles against core only. There is no broad or default template set: only the reviewed policy runs.
 *
 * <p>Trusted application configuration, never profile data: the Java and Docker executables, the
 * classpath holding module-security, the Nuclei release inside its pinned image, the literal GET pages
 * to check with an alias each ({@code "/health" -> "health"}) and the request budgets. The asset's URL
 * is the service origin with an optional literal base path; the pages are resolved below it. Nuclei
 * sends requests to the service, so the asset must sit in the profile's explicit allowlist like every
 * other target. An asset with a credential reference is checked with that credential, which only the
 * gateway sends, when a {@link SecurityAuditCredentials.Placement} is configured, and refused otherwise
 * rather than checked anonymously. Pages that did not answer 2xx through the gateway, and runs
 * that failed, stay not_measured. A matched header rule is an info finding: the policy reports presence,
 * not exploitability.
 */
public final class NucleiAuditAdapter implements SecurityAuditAdapter {
    static final String BRIDGE = "io.testforge.security.SecurityNucleiCli";
    /**
     * The matcher names of module-security's reviewed header template. A finding's target is {@code GET
     * <page> <matcher>}; its alias is {@code <page alias>-<matcher>}.
     */
    static final List<String> MATCHERS =
            List.of(
                    "strict-transport-security",
                    "content-security-policy",
                    "permissions-policy",
                    "x-frame-options",
                    "x-content-type-options",
                    "x-permitted-cross-domain-policies",
                    "referrer-policy",
                    "cross-origin-embedder-policy",
                    "cross-origin-opener-policy",
                    "cross-origin-resource-policy",
                    "missing-content-type",
                    "content-type-charset-specification");

    private static final int MAX_PAGES = 50;
    /** A page alias leaves room for the longest matcher within the 64-character alias limit. */
    private static final int MAX_PAGE_ALIAS = 29;

    private static final long CLEANUP_MARGIN_SECONDS = 60;
    private final Path java;
    private final List<Path> classpath;
    private final Path docker;
    private final String version;
    private final List<String> pages;
    private final Map<String, String> targetAliases;
    private final int maxRequests;
    private final int maxRequestsPerSecond;
    private final int timeBudgetSeconds;
    private final SecurityAuditCredentials.Placement credentials;

    /**
     * @param version the Nuclei release inside module-security's pinned image (3.11.1 for its default
     *     digest); the profile's engine version must match it
     * @param pageAliases the literal GET pages to check ({@code /}, {@code /health}), 1 to 50, each with
     *     a distinct alias of at most 29 characters
     */
    public NucleiAuditAdapter(
            Path java,
            List<Path> classpath,
            Path docker,
            String version,
            Map<String, String> pageAliases,
            int maxRequests,
            int maxRequestsPerSecond,
            int timeBudgetSeconds) {
        this(
                java,
                classpath,
                docker,
                version,
                pageAliases,
                maxRequests,
                maxRequestsPerSecond,
                timeBudgetSeconds,
                null);
    }

    /**
     * @param credentials where an asset's resolved credential goes on every scanned request; {@code
     *     null} refuses assets that declare one
     */
    public NucleiAuditAdapter(
            Path java,
            List<Path> classpath,
            Path docker,
            String version,
            Map<String, String> pageAliases,
            int maxRequests,
            int maxRequestsPerSecond,
            int timeBudgetSeconds,
            SecurityAuditCredentials.Placement credentials) {
        this.credentials = credentials;
        this.java = AuditBridgeCommands.executable(java, "Nuclei");
        this.docker = AuditBridgeCommands.executable(docker, "Nuclei");
        this.classpath = AuditBridgeCommands.classpath(classpath, "Nuclei");
        new SecurityAuditProfile.EnginePolicy(Engine.NUCLEI, true, version);
        this.version = version;
        if (pageAliases == null || pageAliases.isEmpty() || pageAliases.size() > MAX_PAGES)
            throw SecurityAuditProfile.invalid("Nuclei adapter needs 1 to 50 pages with an alias each");
        var aliases = new TreeMap<String, String>();
        pageAliases.forEach(
                (page, alias) -> {
                    if (page == null
                            || page.length() > 250
                            || !page.matches("/(?:[A-Za-z0-9._~-]+/)*[A-Za-z0-9._~-]*")
                            || !URI.create(page).normalize().getPath().equals(page))
                        throw SecurityAuditProfile.invalid("Nuclei pages are literal GET paths");
                    SecurityAuditProfile.alias(alias);
                    if (alias.length() > MAX_PAGE_ALIAS)
                        throw SecurityAuditProfile.invalid(
                                "Nuclei page aliases are at most 29 characters");
                    aliases.put("GET " + page, alias);
                    for (String matcher : MATCHERS)
                        aliases.put("GET " + page + " " + matcher, alias + "-" + matcher);
                });
        if (aliases.values().stream().distinct().count() != aliases.size())
            throw SecurityAuditProfile.invalid("Nuclei page aliases must be distinct");
        this.pages = pageAliases.keySet().stream().sorted().toList();
        this.targetAliases = Map.copyOf(aliases);
        // module-security's Nuclei properties allow at most 200 requests, 10 per second, 10 minutes
        if (maxRequests < pages.size()
                || maxRequests > 200
                || maxRequestsPerSecond < 1
                || maxRequestsPerSecond > 10
                || timeBudgetSeconds < 1
                || timeBudgetSeconds > 600)
            throw SecurityAuditProfile.invalid(
                    "Nuclei adapter budgets exceed module-security bounds or the page count");
        this.maxRequests = maxRequests;
        this.maxRequestsPerSecond = maxRequestsPerSecond;
        this.timeBudgetSeconds = timeBudgetSeconds;
    }

    @Override
    public Engine engine() {
        return Engine.NUCLEI;
    }

    @Override
    public String version() {
        return version;
    }

    @Override
    public SecurityAuditCommand prepare(SecurityAuditExecutionContext context) throws Exception {
        Asset asset = context.asset();
        if (asset.layer() != Layer.SERVICES || asset.kind() != TargetKind.URL)
            throw SecurityAuditProfile.invalid("Nuclei checks service URLs");
        if (asset.credentialRef() != null && credentials == null)
            throw SecurityAuditProfile.invalid(
                    "Nuclei adapter has no credential placement; refusing an anonymous scan");
        URI target = SecurityAuditTargets.url(asset.location());
        if (target.getRawQuery() != null
                || !target.getRawPath().matches("(?:/[A-Za-z0-9_~-][A-Za-z0-9._~-]*)*/?")
                || !target.normalize().getRawPath().equals(target.getRawPath()))
            throw SecurityAuditProfile.invalid(
                    "Nuclei service URL is an origin with an optional literal base path");
        long remaining = TimeUnit.NANOSECONDS.toSeconds(context.remainingNanos());
        long budget = Math.min(timeBudgetSeconds, remaining - CLEANUP_MARGIN_SECONDS);
        if (budget < 1)
            throw SecurityAuditProfile.invalid("Nuclei scan does not fit the remaining run");
        var job = new LinkedHashMap<String, Object>();
        job.put("target", target.toString().replaceAll("/+$", ""));
        job.put("allowedHost", target.getHost());
        job.put("paths", pages);
        job.put("docker", docker.toString());
        job.put("maxRequests", maxRequests);
        job.put("maxRequestsPerSecond", maxRequestsPerSecond);
        job.put("timeBudgetSeconds", (int) budget);
        return new SecurityAuditCommand(
                java,
                AuditBridgeCommands.javaArguments(context.directory(), classpath, BRIDGE),
                SecurityAuditCredentials.jobFor(context, job, credentials),
                targetAliases,
                Set.of(0));
    }

    @Override
    public String toString() {
        return "NucleiAuditAdapter[" + version + ",redacted]";
    }
}
