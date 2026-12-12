package io.testforge.security.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Export of a finding ledger as a DefectDojo Generic Findings Import report (JSON).
 *
 * <p>DefectDojo stays the optional long-lived store and UI; this class only writes its community import
 * format and calls nothing. The report holds structural data the ledger already has — aliases, engine,
 * check, severity, provenance and times — never hosts, URLs, evidence or credentials. Only fields the
 * parser knows are emitted, because it rejects unknown keys.
 *
 * <p>Each entry's ledger key is its {@code unique_id_from_tool}, so a reimport into the same test
 * matches findings by identity instead of by title. Resolved entries are exported as mitigated, so a
 * reimport closes them; an open entry covered by a current acceptance is exported as risk accepted and
 * inactive, with the reason and expiry in its description.
 */
public final class SecurityAuditDefectDojo {
    /** Test Type the findings are imported under; DefectDojo appends its parser name. */
    public static final String TEST_TYPE = "TestForge Security Audit";

    static final int MAX_TITLE = 511;

    private SecurityAuditDefectDojo() {}

    public static ObjectNode export(
            SecurityAuditHistory.Ledger ledger, SecurityAuditGate.Triage triage, LocalDate today) {
        Objects.requireNonNull(today, "today");
        Map<String, SecurityAuditGate.Acceptance> acceptances = new HashMap<>();
        triage.accepted().forEach(a -> acceptances.put(a.key(), a));
        ObjectNode report = new ObjectMapper().createObjectNode();
        report.put("type", TEST_TYPE);
        report.put("description", "TestForge security audit history of profile " + ledger.profile());
        report.put("dynamic_tool", true);
        ArrayNode findings = report.putArray("findings");
        for (SecurityAuditHistory.Entry entry : ledger.entries()) {
            SecurityAuditGate.Acceptance acceptance = acceptances.get(entry.key());
            boolean accepted =
                    entry.isOpen() && acceptance != null && !acceptance.expiry().isBefore(today);
            ObjectNode finding = findings.addObject();
            finding.put("title", title(entry));
            finding.put("severity", severity(entry.severity()));
            finding.put("description", description(entry, accepted ? acceptance : null));
            finding.put("date", SecurityAuditHistory.instant(entry.firstSeen()).toString().substring(0, 10));
            finding.put("unique_id_from_tool", entry.key());
            finding.put("vuln_id_from_tool", entry.check());
            finding.put("service", entry.asset());
            finding.put("active", entry.isOpen() && !accepted);
            finding.put("verified", false);
            finding.put("risk_accepted", accepted);
            finding.put("is_mitigated", !entry.isOpen());
            if (!entry.isOpen()) finding.put("mitigated", entry.resolvedAt());
            finding.put("dynamic_finding", true);
            finding.putArray("tags")
                    .add("testforge")
                    .add(entry.engine().name().toLowerCase(Locale.ROOT));
        }
        return report;
    }

    private static String title(SecurityAuditHistory.Entry entry) {
        String title =
                entry.engine().name().toLowerCase(Locale.ROOT) + " " + entry.check() + " on "
                        + entry.asset() + "/" + entry.target();
        return title.length() <= MAX_TITLE ? title : title.substring(0, MAX_TITLE);
    }

    private static String severity(String severity) {
        return severity.substring(0, 1).toUpperCase(Locale.ROOT) + severity.substring(1);
    }

    private static String description(
            SecurityAuditHistory.Entry entry, SecurityAuditGate.Acceptance acceptance) {
        var text = new StringBuilder();
        line(text, "Asset", entry.asset());
        line(text, "Engine", entry.engine().name());
        line(text, "Check", entry.check());
        line(text, "Target", entry.target());
        line(text, "State", entry.state().name());
        line(text, "First seen", entry.firstSeen());
        line(text, "Last seen", entry.lastSeen());
        if (entry.resolvedAt() != null) line(text, "Resolved", entry.resolvedAt());
        line(text, "Reopened", Integer.toString(entry.reopened()));
        if (entry.confidence() != null) line(text, "Confidence", entry.confidence());
        if (entry.exposure() != null) line(text, "Exposure", entry.exposure());
        if (entry.provenance() != null) {
            if (entry.provenance().engineVersion() != null)
                line(text, "Engine version", entry.provenance().engineVersion());
            if (entry.provenance().sourceVersion() != null)
                line(text, "Source version", entry.provenance().sourceVersion());
        }
        line(text, "Ledger key", entry.key());
        if (acceptance != null) {
            line(text, "Accepted until", acceptance.expires());
            line(text, "Acceptance reason", acceptance.reason());
        }
        return text.toString().stripTrailing();
    }

    private static void line(StringBuilder text, String label, String value) {
        text.append(label).append(": ").append(value).append('\n');
    }
}
