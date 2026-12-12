package io.testforge.security.audit;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.testforge.security.audit.SecurityAuditProfile.Asset;
import io.testforge.security.audit.SecurityAuditProfile.Engine;
import io.testforge.security.audit.SecurityAuditProfile.Layer;
import io.testforge.security.audit.SecurityAuditProfile.TargetKind;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * The network layer's Nmap engine. It starts {@link NmapAuditBridge} as a Java process; the bridge runs
 * the native pinned Nmap once, as an unprivileged TCP connect scan of the asset's explicit ports, and
 * prints a security v1 report, which the executor imports under engine NMAP.
 *
 * <p>Trusted application configuration, never profile data: the Java and Nmap executables, the bridge
 * classpath, the Nmap release the executable must report, the ports the application declares as
 * exposed, and a time budget. An open port is inventory: it is reported as an info finding when it is
 * declared exposed, and as a medium finding (unhealthy) when it is not. The service behind a port is
 * never guessed: no version detection, NSE scripts or banner-derived vulnerabilities.
 *
 * <p>Only literal IP addresses are scanned, so the address Nmap connects to is the approved one; a DNS
 * name is refused rather than resolved. Credentials are refused: a connect scan uses none.
 */
public final class NmapAuditAdapter implements SecurityAuditAdapter {
    static final String BRIDGE = NmapAuditBridge.class.getName();
    private static final long CLEANUP_MARGIN_SECONDS = 30;

    private final Path java;
    private final List<Path> classpath;
    private final Path nmap;
    private final String version;
    private final List<Integer> exposedPorts;
    private final int timeBudgetSeconds;

    /**
     * @param nmap the absolute path of the native Nmap executable
     * @param version the Nmap release that executable must report; the profile's engine version must
     *     match it too
     * @param exposedPorts TCP ports the application declares as reachable on purpose; any other open
     *     port is reported as an unexpected exposure
     * @param timeBudgetSeconds the most one scan may take, 1 to 600 seconds
     */
    public NmapAuditAdapter(
            Path java,
            List<Path> classpath,
            Path nmap,
            String version,
            Set<Integer> exposedPorts,
            int timeBudgetSeconds) {
        this.java = AuditBridgeCommands.executable(java, "Nmap");
        this.nmap = AuditBridgeCommands.executable(nmap, "Nmap");
        this.classpath = AuditBridgeCommands.classpath(classpath, "Nmap");
        new SecurityAuditProfile.EnginePolicy(Engine.NMAP, true, version);
        this.version = version;
        if (exposedPorts == null
                || exposedPorts.size() > 100
                || exposedPorts.stream().anyMatch(p -> p == null || p < 1 || p > 65535))
            throw SecurityAuditProfile.invalid("Nmap exposed ports must be at most 100 TCP ports");
        this.exposedPorts = exposedPorts.stream().sorted().toList();
        if (timeBudgetSeconds < 1 || timeBudgetSeconds > 600)
            throw SecurityAuditProfile.invalid("Nmap time budget must be 1 to 600 seconds");
        this.timeBudgetSeconds = timeBudgetSeconds;
    }

    @Override
    public Engine engine() {
        return Engine.NMAP;
    }

    @Override
    public String version() {
        return version;
    }

    @Override
    public SecurityAuditCommand prepare(SecurityAuditExecutionContext context) throws Exception {
        Asset asset = context.asset();
        if (asset.layer() != Layer.NETWORK || asset.kind() != TargetKind.HOST)
            throw SecurityAuditProfile.invalid("Nmap scans network hosts");
        if (asset.credentialRef() != null)
            throw SecurityAuditProfile.invalid(
                    "Nmap adapter does not use credentials; refusing the asset");
        if (asset.ports().isEmpty())
            throw SecurityAuditProfile.invalid("Nmap needs an explicit bounded port list");
        String address = address(asset.location());
        long remaining = TimeUnit.NANOSECONDS.toSeconds(context.remainingNanos());
        long budget = Math.min(timeBudgetSeconds, remaining - CLEANUP_MARGIN_SECONDS);
        if (budget < 1)
            throw SecurityAuditProfile.invalid("Nmap scan does not fit the remaining run");
        var job = new LinkedHashMap<String, Object>();
        job.put("address", address);
        job.put("ports", asset.ports().stream().sorted().toList());
        job.put("nmap", nmap.toString());
        job.put("version", version);
        job.put("exposedPorts", exposedPorts);
        job.put("timeBudgetSeconds", (int) budget);
        return new SecurityAuditCommand(
                java,
                AuditBridgeCommands.javaArguments(context.directory(), classpath, BRIDGE),
                new ObjectMapper().writeValueAsBytes(job),
                Map.of(NmapAuditBridge.TARGET, NmapAuditBridge.TARGET),
                Set.of(0));
    }

    /**
     * The canonical text of one individual literal IP address; names, multicast, unspecified and
     * broadcast addresses are refused.
     */
    static String address(String location) {
        String host = SecurityAuditTargets.host(location);
        boolean literal = host.contains(":") || host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}");
        if (!literal)
            throw SecurityAuditProfile.invalid(
                    "Nmap scans literal IP addresses; DNS names are refused");
        InetAddress ip;
        try {
            // A validated literal: no name lookup happens.
            ip = InetAddress.getByName(host);
        } catch (UnknownHostException e) {
            throw SecurityAuditProfile.invalid("Nmap scans literal IP addresses");
        }
        if (ip.isMulticastAddress()
                || ip.isAnyLocalAddress()
                || ip.getHostAddress().equals("255.255.255.255"))
            throw SecurityAuditProfile.invalid("Nmap scans one individual IP address");
        return ip.getHostAddress();
    }

    @Override
    public String toString() {
        return "NmapAuditAdapter[" + version + ",redacted]";
    }
}
