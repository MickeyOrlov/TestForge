package io.testforge.security.audit;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.testforge.security.audit.TrivyAuditBridge.Commands;
import io.testforge.security.audit.TrivyAuditBridge.ProcessCommands;
import io.testforge.security.audit.TrivyAuditBridge.Result;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;

/**
 * The process {@link NmapAuditAdapter} starts: it checks that the native Nmap reports the pinned
 * release, runs one unprivileged TCP connect scan of the job's explicit ports on one literal address,
 * and prints a security v1 report on stdout, nothing else. Host discovery, DNS, ARP, service and OS
 * detection and NSE scripts are all off: a port's state is the only thing observed.
 *
 * <p>Every requested port gets a coverage row; a port whose state Nmap left ambiguous or did not report
 * stays not_measured. A port declared exposed that did not accept a connection stays not_measured too:
 * the declaration and what this runner sees disagree. When every port is filtered — no connection and
 * no refusal — nothing shows the host was reached from this runner, so every port stays not_measured
 * rather than reading as closed. An open port declared exposed is an info finding, any other open port
 * a medium one. Nmap's XML is parsed with document type declarations refused (its own bare one is removed
 * first) and must describe exactly the scan that was asked for, or every port stays not_measured.
 *
 * <p>Exit codes: 0 a report was printed (a failed scan prints an incomplete one), 2 the job is
 * invalid, 3 anything else.
 */
public final class NmapAuditBridge {
    static final String TARGET = "host";
    private static final int MAX_JOB_BYTES = 64 * 1024;
    private static final int MAX_XML_BYTES = 1024 * 1024;
    private static final Set<String> STATES =
            Set.of("open", "closed", "filtered", "unfiltered", "open|filtered", "closed|filtered");
    private static final List<String> SEVERITIES =
            List.of("critical", "high", "medium", "low", "info");

    record Job(
            String address,
            List<Integer> ports,
            String nmap,
            String version,
            List<Integer> exposedPorts,
            int timeBudgetSeconds) {}

    private NmapAuditBridge() {}

    public static void main(String[] args) {
        PrintStream report = System.out;
        // Nothing but the report may reach stdout, whatever a library prints.
        System.setOut(System.err);
        int code = run(System.in, report, new ProcessCommands());
        report.flush();
        System.exit(code);
    }

    static int run(InputStream in, OutputStream out, Commands commands) {
        Job job;
        try {
            job = job(in.readNBytes(MAX_JOB_BYTES + 1));
        } catch (IllegalArgumentException | JsonProcessingException e) {
            return 2;
        } catch (Exception e) {
            return 3;
        }
        try {
            out.write(
                    mapper().writerWithDefaultPrettyPrinter()
                            .writeValueAsBytes(scan(job, commands)));
            out.flush();
            return 0;
        } catch (Exception e) {
            return 3;
        }
    }

    static Job job(byte[] bytes) throws Exception {
        if (bytes.length > MAX_JOB_BYTES) throw invalid("Nmap job exceeds its bounds");
        JsonNode node = mapper().readTree(bytes);
        Set<String> fields =
                Set.of("address", "ports", "nmap", "version", "exposedPorts", "timeBudgetSeconds");
        if (node == null || !node.isObject() || node.size() != fields.size())
            throw invalid("Nmap job has missing or unknown fields");
        node.fieldNames()
                .forEachRemaining(
                        f -> {
                            if (!fields.contains(f)) throw invalid("Nmap job has unknown fields");
                        });
        Job job = mapper().treeToValue(node, Job.class);
        if (job.address() == null
                || !NmapAuditAdapter.address(job.address()).equals(job.address()))
            throw invalid("Nmap job needs one canonical literal IP address");
        if (!ports(job.ports(), 1) || !ports(job.exposedPorts(), 0))
            throw invalid("Nmap job ports must be 1 to 100 distinct sorted TCP ports");
        SecurityAuditTargets.localPath(job.nmap());
        if (!Files.isExecutable(Path.of(job.nmap())))
            throw invalid("Nmap job needs an executable Nmap");
        new SecurityAuditProfile.EnginePolicy(SecurityAuditProfile.Engine.NMAP, true, job.version());
        if (job.timeBudgetSeconds() < 1 || job.timeBudgetSeconds() > 600)
            throw invalid("Nmap job budget exceeds its bounds");
        return job;
    }

    private static boolean ports(List<Integer> ports, int min) {
        return ports != null
                && ports.size() >= min
                && ports.size() <= 100
                && ports.stream().allMatch(p -> p != null && p >= 1 && p <= 65535)
                && ports.equals(new ArrayList<>(new TreeSet<>(ports)));
    }

    private static ObjectNode scan(Job job, Commands commands) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(job.timeBudgetSeconds());
        Result version =
                commands.run(
                        List.of(job.nmap(), "--version"),
                        Math.min(TimeUnit.SECONDS.toNanos(10), remaining(deadline)));
        if (version.exit() != 0
                || !Pattern.compile(
                                "\\A\\s*Nmap version " + Pattern.quote(job.version()) + "(\\s|$)")
                        .matcher(new String(version.stdout(), StandardCharsets.UTF_8))
                        .find())
            return report(job, Map.of(), "Nmap does not report the pinned release");
        // Nmap gets a little less than the bridge so it can still write its XML.
        long hostTimeout = Math.max(1, job.timeBudgetSeconds() - 2);
        var command =
                new ArrayList<>(
                        List.of(
                                job.nmap(),
                                "--unprivileged",
                                "-sT",
                                "-Pn",
                                "-n",
                                "--disable-arp-ping",
                                "--max-rate",
                                "15",
                                "--max-retries",
                                "1",
                                "--host-timeout",
                                hostTimeout + "s",
                                "-p",
                                String.join(",", job.ports().stream().map(String::valueOf).toList()),
                                "--no-stylesheet",
                                "-oX",
                                "-"));
        if (job.address().contains(":")) command.add("-6");
        command.add(job.address());
        Result scan = commands.run(command, remaining(deadline));
        if (scan.exit() == -1)
            return report(job, Map.of(), "Nmap did not finish within its time budget");
        if (scan.exit() != 0) return report(job, Map.of(), "Nmap exited with a failure");
        if (scan.stdout().length > MAX_XML_BYTES)
            return report(job, Map.of(), "Nmap output exceeds its bounds");
        Map<Integer, String> states;
        try {
            states = states(scan.stdout(), job);
        } catch (Exception e) {
            return report(job, Map.of(), "Nmap XML does not describe the requested scan");
        }
        return report(job, states, null);
    }

    /** The state Nmap observed for each requested port; a port it did not settle is left out. */
    static Map<Integer, String> states(byte[] xml, Job job) throws Exception {
        String text = new String(xml, StandardCharsets.UTF_8);
        // Native Nmap writes a bare DOCTYPE; anything else declared is refused by the parser.
        text = text.replaceFirst("<!DOCTYPE nmaprun>", "");
        var factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        factory.setNamespaceAware(false);
        var builder = factory.newDocumentBuilder();
        builder.setErrorHandler(null);
        Document document =
                builder.parse(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
        Element root = document.getDocumentElement();
        Element scan = only(root, "scaninfo");
        Element finished = only(only(root, "runstats"), "finished");
        List<Element> hosts = children(root, "host");
        Set<Integer> requested = Set.copyOf(job.ports());
        if (!root.getTagName().equals("nmaprun")
                || !root.getAttribute("scanner").equals("nmap")
                || !root.getAttribute("version").equals(job.version())
                || !finished.getAttribute("exit").equals("success")
                || !scan.getAttribute("type").equals("connect")
                || !scan.getAttribute("protocol").equals("tcp")
                || !scan.getAttribute("numservices").equals(String.valueOf(requested.size()))
                || !services(scan.getAttribute("services")).equals(requested)
                || hosts.size() != 1) throw new IllegalArgumentException("unexpected run");
        Element host = hosts.get(0);
        var addresses = new ArrayList<InetAddress>();
        for (Element address : children(host, "address"))
            if (Set.of("ipv4", "ipv6").contains(address.getAttribute("addrtype")))
                addresses.add(literal(address.getAttribute("addr")));
        if (!addresses.equals(List.of(literal(job.address()))))
            throw new IllegalArgumentException("unexpected address");
        Element table = only(host, "ports");
        var states = new TreeMap<Integer, String>();
        for (Element row : children(table, "port")) {
            int port = Integer.parseInt(row.getAttribute("portid"));
            String state = only(row, "state").getAttribute("state");
            if (!row.getAttribute("protocol").equals("tcp")
                    || !requested.contains(port)
                    || states.containsKey(port)
                    || !STATES.contains(state)) throw new IllegalArgumentException("unexpected port");
            states.put(port, state);
        }
        // Nmap groups ports that share a state. Only assign it when one group accounts for every
        // port not listed, so no port's state is guessed.
        var remaining = new TreeSet<>(requested);
        remaining.removeAll(states.keySet());
        List<Element> extra = children(table, "extraports");
        if (extra.size() == 1
                && STATES.contains(extra.get(0).getAttribute("state"))
                && extra.get(0).getAttribute("count").equals(String.valueOf(remaining.size())))
            remaining.forEach(p -> states.put(p, extra.get(0).getAttribute("state")));
        return states;
    }

    /** Expand Nmap's compact port list; ranges are only accepted as Nmap's own echo of the job. */
    private static Set<Integer> services(String services) {
        var ports = new TreeSet<Integer>();
        for (String token : services.split(",", -1)) {
            String[] ends = token.split("-", -1);
            if (ends.length > 2) throw new IllegalArgumentException("bad port list");
            int first = Integer.parseInt(ends[0]), last = Integer.parseInt(ends[ends.length - 1]);
            if (first < 1 || last > 65535 || first > last || last - first >= 100)
                throw new IllegalArgumentException("bad port list");
            for (int p = first; p <= last; p++) ports.add(p);
            if (ports.size() > 100) throw new IllegalArgumentException("bad port list");
        }
        return ports;
    }

    private static InetAddress literal(String address) throws Exception {
        if (!address.contains(":") && !address.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}"))
            throw new IllegalArgumentException("not a literal address");
        return InetAddress.getByName(address);
    }

    private static Element only(Element parent, String name) {
        List<Element> found = children(parent, name);
        if (found.size() != 1) throw new IllegalArgumentException("expected one " + name);
        return found.get(0);
    }

    private static List<Element> children(Element parent, String name) {
        var found = new ArrayList<Element>();
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling())
            if (n instanceof Element e && e.getTagName().equals(name)) found.add(e);
        return found;
    }

    /**
     * One coverage row per requested port; {@code failure} marks every port not_measured. Open ports
     * become findings: info when declared exposed, medium otherwise.
     */
    private static ObjectNode report(Job job, Map<Integer, String> states, String failure) {
        var findings = new ArrayList<ObjectNode>();
        ObjectNode report = mapper().createObjectNode();
        var rows = mapper().createArrayNode();
        boolean measured = false, complete = true;
        boolean unreached =
                failure == null
                        && job.ports().stream().allMatch(p -> "filtered".equals(states.get(p)));
        for (int port : job.ports()) {
            String state = failure == null ? states.get(port) : null;
            String reason =
                    failure != null
                            ? failure
                            : unreached
                                    ? "no port answered; the host may be unreachable from this runner"
                                    : state == null
                                            ? "Nmap did not report this port's state"
                                            : state.equals("open|filtered")
                                                    ? "Nmap could not tell open from filtered"
                                                    : job.exposedPorts().contains(port)
                                                                    && !state.equals("open")
                                                            ? "declared exposed but did not accept a"
                                                                    + " connection from this runner"
                                                            : null;
            ObjectNode row = rows.addObject().put("check", "nmap-tcp-" + port).put("target", TARGET);
            row.putNull("role");
            row.put("status", reason == null ? "measured" : "not_measured");
            if (reason == null) row.putNull("reason");
            else row.put("reason", reason);
            measured |= reason == null;
            complete &= reason == null;
            if (reason == null && state.equals("open")) {
                boolean declared = job.exposedPorts().contains(port);
                String check = "nmap-open-tcp-" + port;
                ObjectNode finding = mapper().createObjectNode();
                finding.put("id", check + " " + TARGET)
                        .put("check", check)
                        .put("severity", declared ? "info" : "medium")
                        .put("target", TARGET)
                        .put(
                                "evidence",
                                declared
                                        ? "TCP port accepted a connection from this runner; it is"
                                                + " declared exposed"
                                        : "TCP port accepted a connection from this runner but is"
                                                + " not declared exposed");
                if (declared) finding.putNull("owasp");
                else finding.put("owasp", "API8:2023");
                finding.put("status", "new").putNull("reason");
                findings.add(finding);
            }
        }
        complete &= measured;
        boolean healthy =
                complete && findings.stream().allMatch(f -> f.path("severity").asText().equals("info"));
        report.put("formatVersion", 1)
                .put("enabled", true)
                .put("measured", measured)
                .put("complete", complete)
                .put("healthy", healthy);
        report.putArray("findings").addAll(findings);
        report.set("coverage", rows);
        ObjectNode counts = report.putObject("newCounts");
        SEVERITIES.forEach(
                s ->
                        counts.put(
                                s,
                                findings.stream()
                                        .filter(f -> f.path("severity").asText().equals(s))
                                        .count()));
        return report;
    }

    private static long remaining(long deadline) {
        return Math.max(1, deadline - System.nanoTime());
    }

    private static ObjectMapper mapper() {
        return new ObjectMapper(
                        JsonFactory.builder()
                                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                                .streamReadConstraints(
                                        StreamReadConstraints.builder().maxNestingDepth(16).build())
                                .build())
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);
    }

    private static IllegalArgumentException invalid(String message) {
        return SecurityAuditProfile.invalid(message);
    }
}
