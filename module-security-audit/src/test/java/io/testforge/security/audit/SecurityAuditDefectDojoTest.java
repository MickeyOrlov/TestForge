package io.testforge.security.audit;

import static io.testforge.security.audit.SecurityAuditHistoryTest.T1;
import static io.testforge.security.audit.SecurityAuditHistoryTest.T2;
import static io.testforge.security.audit.SecurityAuditHistoryTest.finding;
import static io.testforge.security.audit.SecurityAuditHistoryTest.job;
import static io.testforge.security.audit.SecurityAuditHistoryTest.report;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;

import io.testforge.security.audit.SecurityAuditGate.Acceptance;
import io.testforge.security.audit.SecurityAuditGate.Triage;
import io.testforge.security.audit.SecurityAuditHistory.Ledger;
import io.testforge.security.audit.SecurityAuditProfile.Engine;
import io.testforge.security.audit.SecurityAuditReport.Status;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

class SecurityAuditDefectDojoTest {
    static final LocalDate TODAY = LocalDate.parse("2026-12-12");
    static final String HIGH = SecurityAuditHistory.key("orders-api", Engine.ZAP, "zap-1", "item-read");
    static final String LOW = SecurityAuditHistory.key("orders-api", Engine.ZAP, "zap-2", "health");

    /** Every key the Generic Findings Import parser accepts that this export may use; it rejects others. */
    static final Set<String> REPORT_KEYS = Set.of("type", "description", "dynamic_tool", "findings");

    static final Set<String> FINDING_KEYS =
            Set.of(
                    "title", "severity", "description", "date", "unique_id_from_tool",
                    "vuln_id_from_tool", "service", "active", "verified", "risk_accepted",
                    "is_mitigated", "mitigated", "mitigation", "dynamic_finding", "tags");

    /** high and low open on day one; on day two a measured run no longer reports the low one. */
    private static Ledger ledger() {
        Ledger first =
                SecurityAuditHistory.update(
                        Ledger.empty("orders"),
                        report(job("orders-api", Engine.ZAP, "2.17.0", Status.MEASURED,
                                finding("zap-1", "item-read", "high"), finding("zap-2", "health", "low"))),
                        T1);
        return SecurityAuditHistory.update(
                first,
                report(job("orders-api", Engine.ZAP, "2.17.0", Status.MEASURED,
                        finding("zap-1", "item-read", "high"))),
                T2);
    }

    private static Map<String, JsonNode> byKey(JsonNode report) {
        var findings = new HashMap<String, JsonNode>();
        report.path("findings").forEach(f -> findings.put(f.path("unique_id_from_tool").asText(), f));
        return findings;
    }

    @Test
    void openAndResolvedEntriesBecomeActiveAndMitigatedFindings() {
        JsonNode report = SecurityAuditDefectDojo.export(ledger(), Triage.none(), TODAY);

        assertThat(report.path("type").asText()).isEqualTo("TestForge Security Audit");
        var findings = byKey(report);
        assertThat(findings).containsOnlyKeys(HIGH, LOW);

        JsonNode high = findings.get(HIGH);
        assertThat(high.path("title").asText()).isEqualTo("zap zap-1 on orders-api/item-read");
        assertThat(high.path("severity").asText()).isEqualTo("High");
        assertThat(high.path("date").asText()).isEqualTo("2026-12-01");
        assertThat(high.path("vuln_id_from_tool").asText()).isEqualTo("zap-1");
        assertThat(high.path("service").asText()).isEqualTo("orders-api");
        assertThat(high.path("active").asBoolean()).isTrue();
        assertThat(high.path("is_mitigated").asBoolean()).isFalse();
        assertThat(high.has("mitigated")).isFalse();
        assertThat(high.path("description").asText())
                .isEqualTo("Asset: orders-api\nEngine: ZAP\nCheck: zap-1\nTarget: item-read\nLedger key: " + HIGH);

        JsonNode low = findings.get(LOW);
        assertThat(low.path("severity").asText()).isEqualTo("Low");
        assertThat(low.path("active").asBoolean()).isFalse();
        assertThat(low.path("is_mitigated").asBoolean()).isTrue();
        assertThat(low.path("mitigated").asText()).isEqualTo(T2.toString());
    }

    @Test
    void onlyACurrentAcceptanceOfAnOpenFindingIsExportedAsRiskAccepted() {
        var triage =
                new Triage(
                        1,
                        List.of(
                                new Acceptance(HIGH, "compensating WAF rule", "2027-01-31"),
                                new Acceptance(LOW, "resolved anyway", "2027-01-31")));
        var findings = byKey(SecurityAuditDefectDojo.export(ledger(), triage, TODAY));
        assertThat(findings.get(HIGH).path("risk_accepted").asBoolean()).isTrue();
        assertThat(findings.get(HIGH).path("active").asBoolean()).isFalse();
        assertThat(findings.get(HIGH).path("mitigation").asText())
                .isEqualTo("Risk accepted until 2027-01-31: compensating WAF rule");
        assertThat(findings.get(LOW).path("risk_accepted").asBoolean()).as("not open").isFalse();

        var expired = new Triage(1, List.of(new Acceptance(HIGH, "old", "2026-12-11")));
        JsonNode high = byKey(SecurityAuditDefectDojo.export(ledger(), expired, TODAY)).get(HIGH);
        assertThat(high.path("risk_accepted").asBoolean()).isFalse();
        assertThat(high.path("active").asBoolean()).isTrue();
        assertThat(high.has("mitigation")).isFalse();
    }

    @Test
    void titleAndDescriptionStayTheSameFromRunToRun() {
        // DefectDojo's default reimport matching hashes them: a change would duplicate the finding
        var before = byKey(SecurityAuditDefectDojo.export(ledger(), Triage.none(), TODAY)).get(LOW);
        Ledger reopened =
                SecurityAuditHistory.update(
                        ledger(),
                        report(job("orders-api", Engine.ZAP, "2.18.0", Status.MEASURED,
                                finding("zap-1", "item-read", "high"), finding("zap-2", "health", "low"))),
                        T2.plusSeconds(86400));
        var triage = new Triage(1, List.of(new Acceptance(LOW, "reason", "2027-01-31")));
        var after = byKey(SecurityAuditDefectDojo.export(reopened, triage, TODAY)).get(LOW);
        assertThat(after.path("risk_accepted").asBoolean()).isTrue();
        assertThat(after.path("title")).isEqualTo(before.path("title"));
        assertThat(after.path("description")).isEqualTo(before.path("description"));
    }

    @Test
    void theReportUsesOnlyParserFieldsWithStrictTypes() {
        var triage = new Triage(1, List.of(new Acceptance(HIGH, "reason", "2027-01-31")));
        JsonNode report = SecurityAuditDefectDojo.export(ledger(), triage, TODAY);
        assertThat(names(report)).isSubsetOf(REPORT_KEYS);
        for (JsonNode finding : report.path("findings")) {
            assertThat(names(finding)).isSubsetOf(FINDING_KEYS);
            for (String flag : List.of("active", "verified", "risk_accepted", "is_mitigated", "dynamic_finding"))
                assertThat(finding.path(flag).isBoolean()).as(flag).isTrue();
            assertThat(finding.path("tags").isArray()).isTrue();
            assertThat(finding.path("severity").asText()).isIn("Critical", "High", "Medium", "Low", "Info");
        }
        assertThat(SecurityAuditDefectDojo.export(Ledger.empty("orders"), Triage.none(), TODAY)
                        .path("findings"))
                .isEmpty();
    }

    private static List<String> names(JsonNode node) {
        var names = new ArrayList<String>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
