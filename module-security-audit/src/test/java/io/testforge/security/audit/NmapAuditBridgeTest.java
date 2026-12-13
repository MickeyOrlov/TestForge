package io.testforge.security.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.testforge.security.audit.SecurityAuditProfile.Engine;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** The bridge against recorded Nmap 7.993 XML: no Nmap, no network, every report imported. */
class NmapAuditBridgeTest {
    private static final String VERSION_OUTPUT =
            "Nmap version 7.993 ( https://nmap.org )\nPlatform: arm-apple-darwin24.6.0\n";

    /** Trimmed from a real `nmap --unprivileged -sT ... -oX -` run on loopback. */
    private static final String XML =
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE nmaprun>
            <!-- Nmap 7.993 scan initiated Sat Dec 12 11:48:52 2026 as: /opt/homebrew/bin/nmap -->
            <nmaprun scanner="nmap" args="/opt/homebrew/bin/nmap" start="1797072532" version="%s" xmloutputversion="1.05">
            <scaninfo type="connect" protocol="tcp" numservices="%d" services="%s"/>
            <verbose level="0"/>
            <debugging level="0"/>
            <host starttime="1797072532" endtime="1797072532"><status state="up" reason="user-set" reason_ttl="0"/>
            <address addr="%s" addrtype="ipv4"/>
            <hostnames>
            </hostnames>
            <ports>%s</ports>
            <times srtt="48" rttvar="3753" to="100000"/>
            </host>
            <runstats><finished time="1797072532" elapsed="0.08" exit="success"/><hosts up="1" down="0" total="1"/>
            </runstats>
            </nmaprun>
            """;

    private static final String PORTS =
            """
            <extraports state="closed" count="2"><extrareasons reason="conn-refused" count="2" proto="tcp" ports="18082-18083"/></extraports>
            <port protocol="tcp" portid="18080"><state state="open" reason="syn-ack" reason_ttl="0"/></port>
            <port protocol="tcp" portid="18081"><state state="open" reason="syn-ack" reason_ttl="0"/></port>
            """;

    @TempDir Path dir;
    private Path nmap;
    private final List<List<String>> calls = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        dir = dir.toRealPath();
        nmap = Files.createFile(dir.resolve("nmap"));
        nmap.toFile().setExecutable(true);
    }

    private String job(String address, String ports, String exposed) {
        return """
                {"address":"%s","ports":%s,"nmap":"%s","version":"7.993",
                 "exposedPorts":%s,"timeBudgetSeconds":60}
                """
                .formatted(address, ports, nmap, exposed);
    }

    private static String xml(String version, int count, String services, String address, String ports) {
        return XML.formatted(version, count, services, address, ports);
    }

    private static final String RECORDED = xml("7.993", 4, "18080-18083", "127.0.0.1", PORTS);

    private Run run(String job, Function<List<String>, TrivyAuditBridge.Result> answer) {
        var out = new ByteArrayOutputStream();
        int exit =
                NmapAuditBridge.run(
                        new ByteArrayInputStream(job.getBytes(StandardCharsets.UTF_8)),
                        out,
                        (command, timeout) -> {
                            calls.add(command);
                            return answer.apply(command);
                        });
        return new Run(exit, out.toString(StandardCharsets.UTF_8));
    }

    private static Function<List<String>, TrivyAuditBridge.Result> nmapPrints(String xml) {
        return command ->
                new TrivyAuditBridge.Result(
                        0,
                        (command.contains("--version") ? VERSION_OUTPUT : xml)
                                .getBytes(StandardCharsets.UTF_8));
    }

    private record Run(int exit, String stdout) {
        JsonNode imported() throws Exception {
            var evidence =
                    new SecurityAuditImports(new SecurityAuditResultsProperties(null, null, null))
                            .normalizedReport(
                                    "edge",
                                    Engine.NMAP,
                                    "7.993",
                                    stdout.getBytes(StandardCharsets.UTF_8),
                                    Map.of(NmapAuditBridge.TARGET, NmapAuditBridge.TARGET));
            assertThat(evidence.failure()).as("the executor accepts the report").isNull();
            return new ObjectMapper().readTree(stdout);
        }
    }

    private static List<String> rows(JsonNode report) {
        var rows = new ArrayList<String>();
        report.path("coverage")
                .forEach(r -> rows.add(r.path("check").asText() + " " + r.path("status").asText()));
        return rows;
    }

    private static List<String> findings(JsonNode report) {
        var found = new ArrayList<String>();
        report.path("findings")
                .forEach(f -> found.add(f.path("check").asText() + " " + f.path("severity").asText()));
        return found;
    }

    @Test
    void anOpenPortThatIsNotDeclaredExposedIsAnUnhealthyFinding() throws Exception {
        Run run = run(job("127.0.0.1", "[18080,18081,18082,18083]", "[18080]"), nmapPrints(RECORDED));
        assertThat(run.exit()).isZero();
        JsonNode report = run.imported();
        assertThat(rows(report))
                .containsExactly(
                        "nmap-tcp-18080 measured",
                        "nmap-tcp-18081 measured",
                        "nmap-tcp-18082 measured",
                        "nmap-tcp-18083 measured");
        assertThat(findings(report))
                .containsExactly("nmap-open-tcp-18080 info", "nmap-open-tcp-18081 medium");
        assertThat(report.path("complete").asBoolean()).isTrue();
        assertThat(report.path("healthy").asBoolean()).isFalse();
        assertThat(run.stdout()).doesNotContain(dir.toString(), "syn-ack", "homebrew");
        List<String> scan = calls.get(1);
        assertThat(scan)
                .containsSubsequence("--unprivileged", "-sT", "-Pn", "-n", "--disable-arp-ping")
                .containsSubsequence("-p", "18080,18081,18082,18083")
                .endsWith("127.0.0.1")
                .doesNotContain("-sV", "-O", "-A", "--script", "-6");
    }

    @Test
    void declaredExposureOnlyStaysHealthy() throws Exception {
        JsonNode report =
                run(job("127.0.0.1", "[18080,18081,18082,18083]", "[18080,18081]"), nmapPrints(RECORDED))
                        .imported();
        assertThat(findings(report))
                .containsExactly("nmap-open-tcp-18080 info", "nmap-open-tcp-18081 info");
        assertThat(report.path("healthy").asBoolean()).isTrue();
    }

    @Test
    void ambiguousOrUnreportedPortsStayUnmeasured() throws Exception {
        String ambiguous =
                xml(
                        "7.993",
                        3,
                        "18080-18082",
                        "127.0.0.1",
                        """
                        <port protocol="tcp" portid="18080"><state state="open|filtered" reason="no-response"/></port>
                        <port protocol="tcp" portid="18081"><state state="closed" reason="conn-refused"/></port>
                        """);
        JsonNode report = run(job("127.0.0.1", "[18080,18081,18082]", "[]"), nmapPrints(ambiguous)).imported();
        assertThat(rows(report))
                .containsExactly(
                        "nmap-tcp-18080 not_measured",
                        "nmap-tcp-18081 measured",
                        "nmap-tcp-18082 not_measured");
        assertThat(findings(report)).isEmpty();
        assertThat(report.path("complete").asBoolean()).isFalse();
        assertThat(report.path("healthy").asBoolean()).isFalse();
    }

    @Test
    void aHostWhereEveryPortIsFilteredIsNotReadAsClosed() throws Exception {
        // the stage 9 pilot: an unreachable public host answered nothing on any port
        String silent =
                xml(
                        "7.993",
                        4,
                        "22,80,9929,31337",
                        "45.33.32.156",
                        """
                        <extraports state="filtered" count="4"><extrareasons reason="no-response" count="4" proto="tcp" ports="22,80,9929,31337"/></extraports>
                        """);
        JsonNode report =
                run(job("45.33.32.156", "[22,80,9929,31337]", "[]"), nmapPrints(silent)).imported();
        assertThat(rows(report))
                .containsExactly(
                        "nmap-tcp-22 not_measured",
                        "nmap-tcp-80 not_measured",
                        "nmap-tcp-9929 not_measured",
                        "nmap-tcp-31337 not_measured");
        assertThat(report.path("coverage").get(0).path("reason").asText())
                .contains("host may be unreachable");
        assertThat(report.path("measured").asBoolean()).isFalse();
        assertThat(report.path("healthy").asBoolean()).isFalse();
    }

    @Test
    void aDeclaredExposedPortThatRefusesIsNotMeasured() throws Exception {
        // 18082 is declared exposed but refused the connection; the refusal shows the host was reached,
        // so the undeclared ports stay measured
        JsonNode report =
                run(job("127.0.0.1", "[18080,18081,18082,18083]", "[18080,18081,18082]"), nmapPrints(RECORDED))
                        .imported();
        assertThat(rows(report))
                .containsExactly(
                        "nmap-tcp-18080 measured",
                        "nmap-tcp-18081 measured",
                        "nmap-tcp-18082 not_measured",
                        "nmap-tcp-18083 measured");
        assertThat(report.path("coverage").get(2).path("reason").asText())
                .isEqualTo("declared exposed but did not accept a connection from this runner");
        assertThat(report.path("complete").asBoolean()).isFalse();
    }

    @Test
    void xmlThatDoesNotDescribeTheRequestedScanLeavesEveryPortUnmeasured() throws Exception {
        String job = job("127.0.0.1", "[18080,18081,18082,18083]", "[]");
        for (String bad :
                List.of(
                        xml("7.992", 4, "18080-18083", "127.0.0.1", PORTS),
                        xml("7.993", 4, "18080-18083", "127.0.0.2", PORTS),
                        xml("7.993", 3, "18080-18082", "127.0.0.1", PORTS),
                        RECORDED.replace("type=\"connect\"", "type=\"syn\""),
                        RECORDED.replace("exit=\"success\"", "exit=\"error\""),
                        RECORDED.replace("portid=\"18081\"", "portid=\"22\""),
                        RECORDED.replace(
                                "<!DOCTYPE nmaprun>",
                                "<!DOCTYPE nmaprun [<!ENTITY x SYSTEM \"file:///etc/passwd\">]>"),
                        RECORDED.replace("<nmaprun ", "<!DOCTYPE other><nmaprun "),
                        "not xml")) {
            calls.clear();
            JsonNode report = run(job, nmapPrints(bad)).imported();
            assertThat(rows(report)).allMatch(r -> r.endsWith("not_measured"));
            assertThat(report.path("measured").asBoolean()).isFalse();
            assertThat(report.path("coverage").get(0).path("reason").asText())
                    .isEqualTo("Nmap XML does not describe the requested scan");
        }
    }

    @Test
    void aWrongReleaseFailureOrTimeoutIsNeverAClean() throws Exception {
        String job = job("127.0.0.1", "[18080]", "[]");
        Map<Function<List<String>, TrivyAuditBridge.Result>, String> cases =
                Map.of(
                        c -> new TrivyAuditBridge.Result(0, "Nmap version 7.95 ( https://nmap.org )".getBytes()),
                        "Nmap does not report the pinned release",
                        c ->
                                c.contains("--version")
                                        ? new TrivyAuditBridge.Result(0, VERSION_OUTPUT.getBytes())
                                        : new TrivyAuditBridge.Result(1, new byte[0]),
                        "Nmap exited with a failure",
                        c ->
                                c.contains("--version")
                                        ? new TrivyAuditBridge.Result(0, VERSION_OUTPUT.getBytes())
                                        : new TrivyAuditBridge.Result(-1, new byte[0]),
                        "Nmap did not finish within its time budget");
        for (var entry : cases.entrySet()) {
            calls.clear();
            JsonNode report = run(job, entry.getKey()).imported();
            assertThat(rows(report)).containsExactly("nmap-tcp-18080 not_measured");
            assertThat(report.path("coverage").get(0).path("reason").asText())
                    .isEqualTo(entry.getValue());
        }
    }

    @Test
    void anIpv6TargetIsScannedAsIpv6() throws Exception {
        String xml =
                xml("7.993", 1, "18080", "::1", "<port protocol=\"tcp\" portid=\"18080\"><state state=\"closed\"/></port>")
                        .replace("addrtype=\"ipv4\"", "addrtype=\"ipv6\"");
        JsonNode report = run(job("0:0:0:0:0:0:0:1", "[18080]", "[]"), nmapPrints(xml)).imported();
        assertThat(rows(report)).containsExactly("nmap-tcp-18080 measured");
        assertThat(calls.get(1)).endsWith("-6", "0:0:0:0:0:0:0:1");
    }

    @Test
    void refusesInvalidJobs() {
        for (String bad :
                List.of(
                        job("edge.example.test", "[18080]", "[]"),
                        job("127.0.0.01", "[18080]", "[]"),
                        job("224.0.0.1", "[18080]", "[]"),
                        job("0.0.0.0", "[18080]", "[]"),
                        job("127.0.0.1", "[]", "[]"),
                        job("127.0.0.1", "[18081,18080]", "[]"),
                        job("127.0.0.1", "[70000]", "[]"),
                        job("127.0.0.1", "[18080]", "null"),
                        job("127.0.0.1", "[18080]", "[]").replace("7.993", "latest"),
                        job("127.0.0.1", "[18080]", "[]").replace(nmap.toString(), "nmap"),
                        job("127.0.0.1", "[18080]", "[]").replace("60}", "60,\"extra\":1}"),
                        "{}",
                        "not json")) {
            calls.clear();
            Run run = run(bad, nmapPrints(RECORDED));
            assertThat(run.exit()).as(bad).isEqualTo(2);
            assertThat(run.stdout()).isEmpty();
            assertThat(calls).isEmpty();
        }
    }
}
