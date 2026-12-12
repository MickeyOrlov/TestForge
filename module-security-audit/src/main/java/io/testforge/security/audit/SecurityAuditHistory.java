package io.testforge.security.audit;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.testforge.security.audit.SecurityAuditProfile.Engine;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Finding history across audit runs: a local ledger file, not a database or a UI.
 *
 * <p>A finding's identity is its structural location only — asset alias, engine, check and target
 * alias — hashed into a stable {@code key}; titles, evidence and severity never take part, so two engines
 * reporting the same issue stay two findings with their own provenance. Each entry keeps the engine
 * release that last reported it and when it was first and last seen (ISO-8601 UTC instants).
 *
 * <p>Resolution is conservative: an open finding absent from a run becomes RESOLVED only when that run's
 * job for the same asset and engine was MEASURED (its upstream assessment complete). An incomplete,
 * blocked, disabled or missing job leaves every finding of that asset and engine exactly as it was. A
 * resolved finding reported again is reopened. Severity is the engine's; confidence and exposure stay
 * separate fields and are {@code null} until a source supplies them — they are never derived from
 * severity.
 */
public final class SecurityAuditHistory {
    static final int FORMAT_VERSION = 1;
    static final int MAX_BYTES = 8 * 1024 * 1024;
    static final int MAX_ENTRIES = 50000;
    static final Set<String> SEVERITIES = Set.of("critical", "high", "medium", "low", "info");

    private SecurityAuditHistory() {}

    public enum State {
        OPEN,
        RESOLVED
    }

    /** Where an entry came from most recently: the engine release and the upstream format version. */
    public record Provenance(String engineVersion, String sourceVersion) {}

    public record Entry(
            String key,
            String asset,
            Engine engine,
            String check,
            String target,
            String severity,
            String confidence,
            String exposure,
            State state,
            String firstSeen,
            String lastSeen,
            String resolvedAt,
            int reopened,
            Provenance provenance) {
        public Entry {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(engine, "engine");
            Objects.requireNonNull(state, "state");
            SecurityAuditProfile.alias(asset);
            if (check == null || target == null || !key.equals(SecurityAuditHistory.key(asset, engine, check, target)))
                throw SecurityAuditProfile.invalid("history entry key does not match its location");
            if (!SEVERITIES.contains(severity))
                throw SecurityAuditProfile.invalid("history entry severity is unknown");
            instant(firstSeen);
            instant(lastSeen);
            if (resolvedAt != null) instant(resolvedAt);
            if ((state == State.RESOLVED) != (resolvedAt != null) || reopened < 0)
                throw SecurityAuditProfile.invalid("history entry state is inconsistent");
        }

        @JsonIgnore
        public boolean isOpen() {
            return state == State.OPEN;
        }
    }

    public record Ledger(int formatVersion, String profile, List<Entry> entries) {
        public Ledger {
            if (formatVersion != FORMAT_VERSION)
                throw SecurityAuditProfile.invalid("unsupported history format version");
            SecurityAuditProfile.alias(profile);
            entries =
                    (entries == null ? List.<Entry>of() : entries)
                            .stream()
                                    .sorted(Comparator.comparing(Entry::key))
                                    .toList();
            if (entries.size() > MAX_ENTRIES)
                throw SecurityAuditProfile.invalid("history exceeds its entry limit");
            if (entries.stream().map(Entry::key).distinct().count() != entries.size())
                throw SecurityAuditProfile.invalid("history entries must be unique");
        }

        public static Ledger empty(String profile) {
            return new Ledger(FORMAT_VERSION, profile, List.of());
        }

        @JsonIgnore
        public List<Entry> openEntries() {
            return entries.stream().filter(Entry::isOpen).toList();
        }
    }

    /**
     * The stable identity of a finding: hex SHA-256 over the NUL-joined asset alias, engine, check and
     * target alias, first 32 characters.
     */
    public static String key(String asset, Engine engine, String check, String target) {
        try {
            String joined = String.join("\u0000", asset, engine.name(), check, target);
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(joined.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 32);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Applies one run to the ledger; the previous ledger is not modified. */
    public static Ledger update(Ledger previous, SecurityAuditReport report, Instant now) {
        String at = Objects.requireNonNull(now, "now").toString();
        if (!previous.profile().equals(report.profile()))
            throw SecurityAuditProfile.invalid("history belongs to another audit profile");
        var entries = new LinkedHashMap<String, Entry>();
        previous.entries().forEach(e -> entries.put(e.key(), e));
        for (SecurityAuditReport.Job job : report.jobs()) {
            JsonNode security = job.security();
            if (security == null) continue;
            var present = new LinkedHashMap<String, JsonNode>();
            for (JsonNode finding : security.path("findings"))
                if (!finding.path("status").asText().equals("resolved"))
                    present.put(
                            key(
                                    job.asset(),
                                    job.engine(),
                                    finding.path("check").asText(),
                                    finding.path("target").asText()),
                            finding);
            var provenance = new Provenance(job.version(), job.sourceVersion());
            present.forEach(
                    (key, finding) -> {
                        Entry old = entries.get(key);
                        entries.put(
                                key,
                                new Entry(
                                        key,
                                        job.asset(),
                                        job.engine(),
                                        finding.path("check").asText(),
                                        finding.path("target").asText(),
                                        finding.path("severity").asText().toLowerCase(Locale.ROOT),
                                        old == null ? null : old.confidence(),
                                        old == null ? null : old.exposure(),
                                        State.OPEN,
                                        old == null ? at : old.firstSeen(),
                                        at,
                                        null,
                                        old == null ? 0 : old.reopened() + (old.isOpen() ? 0 : 1),
                                        provenance));
                    });
            // only a complete assessment of this asset by this engine can prove a finding gone
            if (job.status() != SecurityAuditReport.Status.MEASURED) continue;
            for (Entry entry : List.copyOf(entries.values()))
                if (entry.isOpen()
                        && entry.asset().equals(job.asset())
                        && entry.engine() == job.engine()
                        && !present.containsKey(entry.key()))
                    entries.put(
                            entry.key(),
                            new Entry(
                                    entry.key(),
                                    entry.asset(),
                                    entry.engine(),
                                    entry.check(),
                                    entry.target(),
                                    entry.severity(),
                                    entry.confidence(),
                                    entry.exposure(),
                                    State.RESOLVED,
                                    entry.firstSeen(),
                                    entry.lastSeen(),
                                    at,
                                    entry.reopened(),
                                    entry.provenance()));
        }
        return new Ledger(FORMAT_VERSION, previous.profile(), new ArrayList<>(entries.values()));
    }

    /** Reads a ledger, or returns an empty one for the profile when the file does not exist yet. */
    public static Ledger read(Path file, String profile) throws IOException {
        file = file.toAbsolutePath().normalize();
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return Ledger.empty(profile);
        Ledger ledger;
        try {
            ledger = mapper().readValue(SecurityAuditFiles.read(file, MAX_BYTES), Ledger.class);
        } catch (com.fasterxml.jackson.databind.JsonMappingException e) {
            throw SecurityAuditProfile.invalid("history file is not a valid ledger");
        }
        if (ledger == null || !ledger.profile().equals(profile))
            throw SecurityAuditProfile.invalid("history belongs to another audit profile");
        return ledger;
    }

    /** Writes the ledger through a temporary file in the same directory and an atomic move. */
    public static void write(Ledger ledger, Path file) throws IOException {
        byte[] bytes = mapper().writerWithDefaultPrettyPrinter().writeValueAsBytes(ledger);
        if (bytes.length > MAX_BYTES)
            throw SecurityAuditProfile.invalid("history exceeds its size limit");
        file = file.toAbsolutePath().normalize();
        Path parent = file.getParent();
        SecurityAuditFiles.noLinks(parent);
        Files.createDirectories(parent);
        if (Files.isSymbolicLink(file)) throw new IOException("history file must not be a link");
        Path temporary = Files.createTempFile(parent, ".security-audit-history-", ".json");
        try {
            Files.write(temporary, bytes);
            Files.move(
                    temporary,
                    file,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    static Instant instant(String value) {
        try {
            return Instant.parse(Objects.requireNonNull(value, "instant"));
        } catch (DateTimeParseException e) {
            throw SecurityAuditProfile.invalid("history times are ISO-8601 instants");
        }
    }

    static ObjectMapper mapper() {
        return new ObjectMapper()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }
}
