package io.testforge.security.audit;

import static io.testforge.security.audit.SecurityAuditHistoryTest.T1;
import static io.testforge.security.audit.SecurityAuditHistoryTest.finding;
import static io.testforge.security.audit.SecurityAuditHistoryTest.job;
import static io.testforge.security.audit.SecurityAuditHistoryTest.report;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.testforge.security.audit.SecurityAuditGate.Acceptance;
import io.testforge.security.audit.SecurityAuditGate.Triage;
import io.testforge.security.audit.SecurityAuditHistory.Ledger;
import io.testforge.security.audit.SecurityAuditProfile.Engine;
import io.testforge.security.audit.SecurityAuditReport.Status;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

class SecurityAuditGateTest {
    static final LocalDate TODAY = LocalDate.parse("2026-12-12");
    static final String HIGH = SecurityAuditHistory.key("orders-api", Engine.ZAP, "zap-1", "item-read");
    static final String LOW = SecurityAuditHistory.key("orders-api", Engine.ZAP, "zap-2", "health");
    static final String GONE = SecurityAuditHistory.key("orders-api", Engine.ZAP, "zap-9", "health");

    @TempDir Path dir;

    private static SecurityAuditReport run(Status zap) {
        return report(
                job("orders-api", Engine.ZAP, "2.17.0", zap,
                        finding("zap-1", "item-read", "high"), finding("zap-2", "health", "low")));
    }

    private static Ledger ledger() {
        return SecurityAuditHistory.update(Ledger.empty("orders"), run(Status.MEASURED), T1);
    }

    private static Triage triage(Acceptance... acceptances) {
        return new Triage(1, List.of(acceptances));
    }

    private final SecurityAuditGate gate = new SecurityAuditGate(Set.of("critical", "high", "medium"), false);

    @Test
    void openFindingsAtOrAboveTheThresholdBlockAndLowerOnesDoNot() {
        var verdict = gate.evaluate(ledger(), Triage.none(), run(Status.MEASURED), TODAY);
        assertThat(verdict.passed()).isFalse();
        assertThat(verdict.blocking()).containsExactly(HIGH);
        assertThat(new SecurityAuditGate(Set.of("critical"), false)
                        .evaluate(ledger(), Triage.none(), run(Status.MEASURED), TODAY)
                        .passed())
                .isTrue();
    }

    @Test
    void aCurrentAcceptanceCoversAFindingUntilItExpires() {
        var accepted = triage(new Acceptance(HIGH, "compensating WAF rule, SEC-12", "2026-12-12"));
        var verdict = gate.evaluate(ledger(), accepted, run(Status.MEASURED), TODAY);
        assertThat(verdict.passed()).isTrue();
        assertThat(verdict.accepted()).containsExactly(HIGH);
        assertThat(verdict.expired()).isEmpty();

        var later = gate.evaluate(ledger(), accepted, run(Status.MEASURED), TODAY.plusDays(1));
        assertThat(later.passed()).isFalse();
        assertThat(later.blocking()).containsExactly(HIGH);
        assertThat(later.expired()).containsExactly(HIGH);
    }

    @Test
    void acceptancesOfFindingsThatAreNotOpenAreStale() {
        var verdict =
                gate.evaluate(
                        ledger(),
                        triage(new Acceptance(HIGH, "accepted", "2027-01-31"), new Acceptance(GONE, "fixed since", "2027-01-31")),
                        run(Status.MEASURED),
                        TODAY);
        assertThat(verdict.stale()).containsExactly(GONE);
        assertThat(verdict.passed()).isTrue();
    }

    @Test
    void anIncompleteRunFailsUnlessExplicitlyAllowed() {
        var verdict =
                new SecurityAuditGate(Set.of("critical"), false)
                        .evaluate(ledger(), Triage.none(), run(Status.INCOMPLETE), TODAY);
        assertThat(verdict.passed()).isFalse();
        assertThat(verdict.incomplete()).containsExactly("orders-api/ZAP");
        assertThat(new SecurityAuditGate(Set.of("critical"), true)
                        .evaluate(ledger(), Triage.none(), run(Status.INCOMPLETE), TODAY)
                        .passed())
                .isTrue();
    }

    @Test
    void triageFilesNeedAReasonAndAnExpiryWithinAYear() throws Exception {
        Path file = dir.toRealPath().resolve("triage.json");
        assertThat(SecurityAuditGate.readTriage(file, TODAY)).isEqualTo(Triage.none());
        Files.writeString(file,
                "{\"formatVersion\":1,\"accepted\":[{\"key\":\"" + HIGH + "\",\"reason\":\"SEC-12\",\"expires\":\"2027-06-30\"}]}");
        assertThat(SecurityAuditGate.readTriage(file, TODAY).accepted()).extracting(Acceptance::key).containsExactly(HIGH);
        for (String bad :
                List.of(
                        "{\"formatVersion\":1,\"accepted\":[{\"key\":\"" + HIGH + "\",\"reason\":\" \",\"expires\":\"2027-06-30\"}]}",
                        "{\"formatVersion\":1,\"accepted\":[{\"key\":\"" + HIGH + "\",\"reason\":\"x\"}]}",
                        "{\"formatVersion\":1,\"accepted\":[{\"key\":\"" + HIGH + "\",\"reason\":\"x\",\"expires\":\"2028-12-31\"}]}",
                        "{\"formatVersion\":1,\"accepted\":[{\"key\":\"" + HIGH + "\",\"reason\":\"x\",\"expires\":\"soon\"}]}",
                        "{\"formatVersion\":1,\"accepted\":[{\"key\":\"zap-1 item-read\",\"reason\":\"x\",\"expires\":\"2027-01-01\"}]}",
                        "{\"formatVersion\":1,\"accepted\":[{\"key\":\"" + HIGH + "\",\"reason\":\"x\",\"expires\":\"2027-01-01\"},"
                                + "{\"key\":\"" + HIGH + "\",\"reason\":\"y\",\"expires\":\"2027-01-01\"}]}",
                        "{\"formatVersion\":2,\"accepted\":[]}",
                        "{\"formatVersion\":1,\"accepted\":[],\"extra\":1}")) {
            Files.writeString(file, bad);
            assertThatThrownBy(() -> SecurityAuditGate.readTriage(file, TODAY)).as(bad).isInstanceOf(Exception.class);
        }
        assertThatThrownBy(() -> new SecurityAuditGate(Set.of("severe"), false)).hasMessageContaining("unknown");
    }
}
