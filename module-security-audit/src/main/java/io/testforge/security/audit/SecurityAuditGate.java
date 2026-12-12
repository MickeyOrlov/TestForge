package io.testforge.security.audit;

import com.fasterxml.jackson.databind.JsonMappingException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The audit gate over a finding ledger and a triage file. It decides; it stores nothing.
 *
 * <p>An open finding blocks when its severity is in the gate's fail-on set and no current acceptance
 * covers it. An acceptance names a finding by its ledger key and must carry a reason and an expiry date
 * at most a year ahead; once expired it covers nothing and is listed, so the finding blocks again. An
 * acceptance whose finding is not open is listed as stale. A run with an incomplete or blocked job fails
 * the gate as well, unless the caller explicitly allows incomplete runs: what was not measured cannot be
 * passed as clean.
 */
public final class SecurityAuditGate {
    static final int TRIAGE_FORMAT_VERSION = 1;
    static final int MAX_TRIAGE_BYTES = 1024 * 1024;
    static final int MAX_ACCEPTANCES = 10000;
    static final int MAX_REASON = 500;
    static final int MAX_DAYS_AHEAD = 366;

    private final Set<String> failOn;
    private final boolean allowIncomplete;

    /**
     * @param failOn severities that block when open and not accepted ({@code critical}, {@code high},
     *     {@code medium}, {@code low}, {@code info})
     * @param allowIncomplete whether incomplete or blocked jobs may pass; {@code false} for a real gate
     */
    public SecurityAuditGate(Set<String> failOn, boolean allowIncomplete) {
        if (failOn == null || !SecurityAuditHistory.SEVERITIES.containsAll(failOn))
            throw SecurityAuditProfile.invalid("gate fail-on severities are unknown");
        this.failOn = Set.copyOf(failOn);
        this.allowIncomplete = allowIncomplete;
    }

    /** One accepted risk: a ledger key, why it is accepted, and the last day the acceptance holds. */
    public record Acceptance(String key, String reason, String expires) {
        public Acceptance {
            if (key == null || !key.matches("[0-9a-f]{32}"))
                throw SecurityAuditProfile.invalid("acceptances name a finding by its ledger key");
            if (reason == null || reason.isBlank() || reason.length() > MAX_REASON)
                throw SecurityAuditProfile.invalid(
                        "acceptances need a reason of at most 500 characters");
            date(expires);
        }

        LocalDate expiry() {
            return date(expires);
        }
    }

    public record Triage(int formatVersion, List<Acceptance> accepted) {
        public Triage {
            if (formatVersion != TRIAGE_FORMAT_VERSION)
                throw SecurityAuditProfile.invalid("unsupported triage format version");
            accepted = List.copyOf(accepted == null ? List.of() : accepted);
            if (accepted.size() > MAX_ACCEPTANCES)
                throw SecurityAuditProfile.invalid("triage exceeds its acceptance limit");
            if (accepted.stream().map(Acceptance::key).distinct().count() != accepted.size())
                throw SecurityAuditProfile.invalid("each finding is accepted at most once");
        }

        public static Triage none() {
            return new Triage(TRIAGE_FORMAT_VERSION, List.of());
        }
    }

    /**
     * @param blocking open findings that fail the gate (ledger keys)
     * @param accepted open findings a current acceptance covers
     * @param expired acceptances past their expiry; their findings are judged as unaccepted
     * @param stale acceptances whose finding is not open (resolved or unknown): due for removal
     * @param incomplete jobs that were not measured, as {@code asset/ENGINE}
     */
    public record Verdict(
            boolean passed,
            List<String> blocking,
            List<String> accepted,
            List<String> expired,
            List<String> stale,
            List<String> incomplete) {
        public Verdict {
            blocking = List.copyOf(blocking);
            accepted = List.copyOf(accepted);
            expired = List.copyOf(expired);
            stale = List.copyOf(stale);
            incomplete = List.copyOf(incomplete);
        }
    }

    /** Reads a triage file; no file means nothing is accepted. Acceptances must expire within a year. */
    public static Triage readTriage(Path file, LocalDate today) throws IOException {
        file = file.toAbsolutePath().normalize();
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return Triage.none();
        Triage triage;
        try {
            triage =
                    SecurityAuditHistory.mapper()
                            .readValue(SecurityAuditFiles.read(file, MAX_TRIAGE_BYTES), Triage.class);
        } catch (JsonMappingException e) {
            throw SecurityAuditProfile.invalid("triage file is not valid");
        }
        if (triage == null) throw SecurityAuditProfile.invalid("triage file is not valid");
        for (Acceptance acceptance : triage.accepted())
            if (acceptance.expiry().isAfter(today.plusDays(MAX_DAYS_AHEAD)))
                throw SecurityAuditProfile.invalid("acceptances must expire within a year");
        return triage;
    }

    public Verdict evaluate(
            SecurityAuditHistory.Ledger ledger,
            Triage triage,
            SecurityAuditReport report,
            LocalDate today) {
        Objects.requireNonNull(today, "today");
        if (!ledger.profile().equals(report.profile()))
            throw SecurityAuditProfile.invalid("history belongs to another audit profile");
        Map<String, Acceptance> acceptances = new HashMap<>();
        triage.accepted().forEach(a -> acceptances.put(a.key(), a));
        var blocking = new ArrayList<String>();
        var accepted = new ArrayList<String>();
        var open = new HashSet<String>();
        for (SecurityAuditHistory.Entry entry : ledger.openEntries()) {
            open.add(entry.key());
            Acceptance acceptance = acceptances.get(entry.key());
            if (acceptance != null && !acceptance.expiry().isBefore(today)) accepted.add(entry.key());
            else if (failOn.contains(entry.severity())) blocking.add(entry.key());
        }
        var expired = new ArrayList<String>();
        var stale = new ArrayList<String>();
        for (Acceptance acceptance : triage.accepted()) {
            if (acceptance.expiry().isBefore(today)) expired.add(acceptance.key());
            if (!open.contains(acceptance.key())) stale.add(acceptance.key());
        }
        var incomplete = new ArrayList<String>();
        for (SecurityAuditReport.Job job : report.jobs())
            if (job.status() == SecurityAuditReport.Status.INCOMPLETE
                    || job.status() == SecurityAuditReport.Status.BLOCKED)
                incomplete.add(job.asset() + "/" + job.engine());
        return new Verdict(
                blocking.isEmpty() && (allowIncomplete || incomplete.isEmpty()),
                sorted(blocking),
                sorted(accepted),
                sorted(expired),
                sorted(stale),
                sorted(incomplete));
    }

    private static List<String> sorted(List<String> values) {
        return values.stream().sorted().toList();
    }

    static LocalDate date(String value) {
        try {
            return LocalDate.parse(Objects.requireNonNull(value, "date"));
        } catch (DateTimeParseException | NullPointerException e) {
            throw SecurityAuditProfile.invalid("acceptance expiry is an ISO date (YYYY-MM-DD)");
        }
    }
}
