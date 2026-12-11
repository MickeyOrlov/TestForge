package io.testforge.security.audit;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.testforge.security.audit.SecurityAuditProfile.Asset;
import io.testforge.security.audit.SecurityAuditProfile.Engine;
import io.testforge.security.audit.SecurityAuditProfile.Layer;
import io.testforge.security.audit.SecurityAuditProfile.TargetKind;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * The services layer's Trivy engine. It starts {@link TrivyAuditBridge} as a Java process; the bridge
 * runs the pinned Trivy image offline on one artifact and prints a security v1 report, which the
 * executor imports under engine TRIVY.
 *
 * <p>Trusted application configuration, never profile data: the Java and Docker executables, the
 * bridge classpath, the Trivy image pinned by digest and the release inside it, a vulnerability
 * database directory the application filled beforehand ({@code trivy image --download-db-only}) and
 * its maximum age, and the severities that make a result unhealthy. A repository asset is scanned for
 * vulnerable dependencies, misconfigurations and secrets; an image asset for vulnerable packages and
 * secrets, and only if the local Docker daemon already holds it under its digest. Credentials are
 * refused: nothing here signs in to a registry.
 */
public final class TrivyAuditAdapter implements SecurityAuditAdapter {
    static final String BRIDGE = TrivyAuditBridge.class.getName();
    private static final long CLEANUP_MARGIN_SECONDS = 60;
    private static final List<String> SEVERITIES =
            List.of("critical", "high", "medium", "low", "info");

    private final Path java;
    private final List<Path> classpath;
    private final Path docker;
    private final String image;
    private final String version;
    private final Path database;
    private final int maxDatabaseAgeHours;
    private final List<String> failOn;
    private final int timeBudgetSeconds;

    /**
     * @param image the Trivy image by digest, for example {@code aquasec/trivy@sha256:...}
     * @param version the Trivy release inside that image; the profile's engine version and the
     *     version Trivy reports must both match it
     * @param database Trivy's cache directory holding {@code db/trivy.db}; mounted read-only
     */
    public TrivyAuditAdapter(
            Path java,
            List<Path> classpath,
            Path docker,
            String image,
            String version,
            Path database,
            int maxDatabaseAgeHours,
            Set<String> failOn,
            int timeBudgetSeconds) {
        this.java = AuditBridgeCommands.executable(java, "Trivy");
        this.docker = AuditBridgeCommands.executable(docker, "Trivy");
        this.classpath = AuditBridgeCommands.classpath(classpath, "Trivy");
        if (image == null
                || !image.matches("([a-z0-9.-]+(:[0-9]{1,5})?/)?[a-z0-9._/-]+@sha256:[a-f0-9]{64}"))
            throw SecurityAuditProfile.invalid("Trivy image must be pinned by digest");
        this.image = image;
        new SecurityAuditProfile.EnginePolicy(Engine.TRIVY, true, version);
        this.version = version;
        if (database == null
                || !database.isAbsolute()
                || !database.normalize().equals(database)
                || database.toString().contains(",")
                || database.toString().contains("="))
            throw SecurityAuditProfile.invalid(
                    "Trivy database directory must be an absolute plain path");
        this.database = database;
        if (maxDatabaseAgeHours < 1 || maxDatabaseAgeHours > 24 * 30)
            throw SecurityAuditProfile.invalid("Trivy database age limit must be 1 to 720 hours");
        this.maxDatabaseAgeHours = maxDatabaseAgeHours;
        if (failOn == null || !SEVERITIES.containsAll(failOn))
            throw SecurityAuditProfile.invalid("Trivy failOn must list severities");
        this.failOn = SEVERITIES.stream().filter(failOn::contains).toList();
        if (timeBudgetSeconds < 1 || timeBudgetSeconds > 3600)
            throw SecurityAuditProfile.invalid("Trivy time budget must be 1 to 3600 seconds");
        this.timeBudgetSeconds = timeBudgetSeconds;
    }

    @Override
    public Engine engine() {
        return Engine.TRIVY;
    }

    @Override
    public String version() {
        return version;
    }

    @Override
    public SecurityAuditCommand prepare(SecurityAuditExecutionContext context) throws Exception {
        Asset asset = context.asset();
        if (asset.layer() != Layer.SERVICES
                || asset.kind() != TargetKind.IMAGE && asset.kind() != TargetKind.REPOSITORY)
            throw SecurityAuditProfile.invalid("Trivy scans service images and repositories");
        if (asset.credentialRef() != null)
            throw SecurityAuditProfile.invalid(
                    "Trivy adapter does not use registry credentials; refusing the asset");
        if (asset.kind() == TargetKind.REPOSITORY) {
            String location = asset.location();
            if (location.contains(",") || location.contains("="))
                throw SecurityAuditProfile.invalid("Trivy repository path may not contain ',' or '='");
            if (!Files.isDirectory(Path.of(location)))
                throw SecurityAuditProfile.invalid("Trivy repository is not a local directory");
        }
        long remaining = TimeUnit.NANOSECONDS.toSeconds(context.remainingNanos());
        long budget = Math.min(timeBudgetSeconds, remaining - CLEANUP_MARGIN_SECONDS);
        if (budget < 1)
            throw SecurityAuditProfile.invalid("Trivy scan does not fit the remaining run");
        var job = new LinkedHashMap<String, Object>();
        job.put("kind", asset.kind().name());
        job.put("location", asset.location());
        job.put("docker", docker.toString());
        job.put("image", image);
        job.put("version", version);
        job.put("cacheDir", database.toString());
        job.put("workDir", context.directory().toString());
        job.put("maxDatabaseAgeHours", maxDatabaseAgeHours);
        job.put("failOn", failOn);
        job.put("timeBudgetSeconds", (int) budget);
        return new SecurityAuditCommand(
                java,
                AuditBridgeCommands.javaArguments(context.directory(), classpath, BRIDGE),
                new ObjectMapper().writeValueAsBytes(job),
                Map.of(TrivyAuditBridge.TARGET, TrivyAuditBridge.TARGET),
                Set.of(0));
    }

    @Override
    public String toString() {
        return "TrivyAuditAdapter[" + version + ",redacted]";
    }
}
