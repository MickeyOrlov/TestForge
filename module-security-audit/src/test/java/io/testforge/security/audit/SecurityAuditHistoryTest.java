package io.testforge.security.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.testforge.security.audit.SecurityAuditHistory.Entry;
import io.testforge.security.audit.SecurityAuditHistory.Ledger;
import io.testforge.security.audit.SecurityAuditHistory.State;
import io.testforge.security.audit.SecurityAuditProfile.Engine;
import io.testforge.security.audit.SecurityAuditProfile.Environment;
import io.testforge.security.audit.SecurityAuditProfile.Layer;
import io.testforge.security.audit.SecurityAuditProfile.TargetKind;
import io.testforge.security.audit.SecurityAuditReport.Job;
import io.testforge.security.audit.SecurityAuditReport.Status;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;

class SecurityAuditHistoryTest {
    static final ObjectMapper MAPPER = new ObjectMapper();
    static final Instant T1 = Instant.parse("2026-12-01T10:00:00Z");
    static final Instant T2 = Instant.parse("2026-12-02T10:00:00Z");
    static final Instant T3 = Instant.parse("2026-12-03T10:00:00Z");

    @TempDir Path dir;

    /** A finding as the importer projects it: check, target alias, severity, upstream status. */
    static String[] finding(String check, String target, String severity) {
        return new String[] {check, target, severity, "new"};
    }

    static Job job(String asset, Engine engine, String version, Status status, String[]... findings) {
        ObjectNode security = MAPPER.createObjectNode();
        var array = security.putArray("findings");
        for (String[] f : findings)
            array.addObject()
                    .put("check", f[0])
                    .put("target", f[1])
                    .put("severity", f[2])
                    .put("status", f[3]);
        return new Job(asset, Layer.APPLICATION, TargetKind.URL, engine, version, "1", status, "fixed reason", "security-v1", security);
    }

    static SecurityAuditReport report(Job... jobs) {
        boolean complete = Arrays.stream(jobs).allMatch(j -> j.status() == Status.MEASURED);
        return new SecurityAuditReport(1, "IMPORTED", "orders", Environment.TEST, true, true, complete, complete, List.of(jobs));
    }

    static Entry entry(Ledger ledger, String asset, Engine engine, String check, String target) {
        String key = SecurityAuditHistory.key(asset, engine, check, target);
        return ledger.entries().stream().filter(e -> e.key().equals(key)).findFirst().orElseThrow();
    }

    @Test
    void identityIsTheStructuralLocationOnly() {
        String key = SecurityAuditHistory.key("orders-api", Engine.ZAP, "zap-10021", "item-read");
        assertThat(key).matches("[0-9a-f]{32}");
        assertThat(SecurityAuditHistory.key("orders-api", Engine.ZAP, "zap-10021", "item-read")).isEqualTo(key);
        // the same issue from another engine is another finding with its own provenance
        assertThat(SecurityAuditHistory.key("orders-api", Engine.NUCLEI, "zap-10021", "item-read")).isNotEqualTo(key);
        assertThat(SecurityAuditHistory.key("orders-api", Engine.ZAP, "zap-10021", "health")).isNotEqualTo(key);
    }

    @Test
    void findingsOpenAndCarryProvenanceAndOnlyACompleteJobResolvesThem() {
        Ledger first =
                SecurityAuditHistory.update(
                        Ledger.empty("orders"),
                        report(
                                job("orders-api", Engine.ZAP, "2.17.0", Status.MEASURED,
                                        finding("zap-10021", "item-read", "MEDIUM"),
                                        finding("zap-10038", "health", "low")),
                                job("edge", Engine.NMAP, "7.993", Status.MEASURED,
                                        finding("nmap-open-tcp-8080", "host", "medium"))),
                        T1);
        assertThat(first.openEntries()).hasSize(3);
        Entry header = entry(first, "orders-api", Engine.ZAP, "zap-10021", "item-read");
        assertThat(header.severity()).isEqualTo("medium");
        assertThat(header.confidence()).as("never derived from severity").isNull();
        assertThat(header.exposure()).isNull();
        assertThat(header.firstSeen()).isEqualTo(T1.toString());
        assertThat(header.provenance().engineVersion()).isEqualTo("2.17.0");

        // run 2: ZAP incomplete and silent, Nmap complete and silent
        Ledger second =
                SecurityAuditHistory.update(
                        first,
                        report(
                                job("orders-api", Engine.ZAP, "2.17.0", Status.INCOMPLETE),
                                job("edge", Engine.NMAP, "7.993", Status.MEASURED)),
                        T2);
        assertThat(entry(second, "orders-api", Engine.ZAP, "zap-10021", "item-read"))
                .as("an incomplete scan never resolves")
                .isEqualTo(header);
        Entry port = entry(second, "edge", Engine.NMAP, "nmap-open-tcp-8080", "host");
        assertThat(port.state()).isEqualTo(State.RESOLVED);
        assertThat(port.resolvedAt()).isEqualTo(T2.toString());
        assertThat(port.lastSeen()).isEqualTo(T1.toString());

        // run 3: a missing job leaves its findings alone; the port is back and reopens
        Ledger third =
                SecurityAuditHistory.update(
                        second,
                        report(job("edge", Engine.NMAP, "7.993", Status.MEASURED,
                                finding("nmap-open-tcp-8080", "host", "medium"))),
                        T3);
        Entry reopened = entry(third, "edge", Engine.NMAP, "nmap-open-tcp-8080", "host");
        assertThat(reopened.state()).isEqualTo(State.OPEN);
        assertThat(reopened.reopened()).isEqualTo(1);
        assertThat(reopened.firstSeen()).isEqualTo(T1.toString());
        assertThat(reopened.resolvedAt()).isNull();
        assertThat(entry(third, "orders-api", Engine.ZAP, "zap-10038", "health").state()).isEqualTo(State.OPEN);
        assertThat(first.openEntries()).as("the previous ledger is unchanged").hasSize(3);
    }

    @Test
    void aCompleteJobResolvesOnlyItsOwnAssetAndEngineAndUpstreamResolvedCountsAsAbsent() {
        Ledger ledger =
                SecurityAuditHistory.update(
                        Ledger.empty("orders"),
                        report(
                                job("orders-api", Engine.ZAP, "2.17.0", Status.MEASURED, finding("zap-1", "item-read", "high")),
                                job("orders-api", Engine.SCHEMATHESIS, "4.24.3", Status.MEASURED,
                                        finding("schemathesis-not-a-server-error", "item-read", "low"))),
                        T1);
        String[] resolvedUpstream = {"zap-1", "item-read", "high", "resolved"};
        Ledger next =
                SecurityAuditHistory.update(
                        ledger,
                        report(job("orders-api", Engine.ZAP, "2.17.0", Status.MEASURED, resolvedUpstream)),
                        T2);
        assertThat(entry(next, "orders-api", Engine.ZAP, "zap-1", "item-read").state()).isEqualTo(State.RESOLVED);
        assertThat(entry(next, "orders-api", Engine.SCHEMATHESIS, "schemathesis-not-a-server-error", "item-read").state())
                .isEqualTo(State.OPEN);
    }

    @Test
    void theLedgerRoundTripsThroughItsFileAndRefusesAnotherProfileOrTampering() throws Exception {
        Path file = dir.toRealPath().resolve("history/security-audit-history.json");
        assertThat(SecurityAuditHistory.read(file, "orders")).isEqualTo(Ledger.empty("orders"));
        Ledger ledger =
                SecurityAuditHistory.update(
                        Ledger.empty("orders"),
                        report(job("orders-api", Engine.ZAP, "2.17.0", Status.MEASURED, finding("zap-1", "item-read", "high"))),
                        T1);
        SecurityAuditHistory.write(ledger, file);
        assertThat(SecurityAuditHistory.read(file, "orders")).isEqualTo(ledger);
        assertThat(Files.readString(file)).contains("\"firstSeen\" : \"2026-12-01T10:00:00Z\"").doesNotContain("isOpen", "openEntries");
        try (var files = Files.list(file.getParent())) {
            assertThat(files).as("no temporary file is left").hasSize(1);
        }
        assertThatThrownBy(() -> SecurityAuditHistory.read(file, "billing")).hasMessageContaining("another audit profile");
        assertThatThrownBy(
                        () -> SecurityAuditHistory.update(
                                ledger,
                                new SecurityAuditReport(1, "IMPORTED", "billing", Environment.TEST, true, true, true, true, List.of()),
                                T2))
                .hasMessageContaining("another audit profile");

        for (String tampered :
                List.of(
                        Files.readString(file).replace("\"item-read\"", "\"health\""),
                        Files.readString(file).replace("\"high\"", "\"urgent\""),
                        Files.readString(file).replace("\"OPEN\"", "\"RESOLVED\""),
                        Files.readString(file).replace("2026-12-01T10:00:00Z", "yesterday"),
                        Files.readString(file).replace("\"reopened\"", "\"extra\" : 1, \"reopened\""),
                        "not json")) {
            Path bad = dir.toRealPath().resolve("bad.json");
            Files.writeString(bad, tampered);
            assertThatThrownBy(() -> SecurityAuditHistory.read(bad, "orders")).isInstanceOf(Exception.class);
        }
    }
}
