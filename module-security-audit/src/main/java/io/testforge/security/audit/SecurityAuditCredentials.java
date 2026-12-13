package io.testforge.security.audit;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Authenticated scanning for the ZAP and Nuclei adapters. A profile asset names its credential only by
 * reference ({@code credentialRef}); the executor resolves the reference through the configured {@link
 * SecurityAuditExecutionContext.Secrets}, and the adapter writes the value into the bridge's private
 * stdin job together with the trusted {@link Placement}. module-security's scoped gateway alone sends
 * it, upstream: the scanner sees neither the value nor where it goes, and the executor fails the attempt
 * if the value ever shows up in the bridge's arguments or output.
 */
public final class SecurityAuditCredentials {
    /** The prefix of the environment variable {@link #environment()} reads for a reference. */
    public static final String ENVIRONMENT_PREFIX = "TESTFORGE_AUDIT_CREDENTIAL_";

    private static final int MIN_VALUE = 8;
    private static final int MAX_VALUE = 4096;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private SecurityAuditCredentials() {}

    /**
     * Where the credential goes on every scanned request. Trusted application configuration, never
     * profile data.
     *
     * @param name the header or query parameter name; none for a cookie, whose value is {@code
     *     name=value}
     * @param prefix put before the value in a header, e.g. {@code "Bearer "}
     */
    public record Placement(Kind kind, String name, String prefix) {
        public enum Kind {
            HEADER,
            COOKIE,
            QUERY
        }

        // headers that steer the transport or the method: a credential never travels in one
        private static final Set<String> RESERVED =
                Set.of(
                        "host",
                        "content-length",
                        "content-type",
                        "connection",
                        "expect",
                        "keep-alive",
                        "te",
                        "trailer",
                        "transfer-encoding",
                        "upgrade",
                        "proxy-authorization",
                        "cookie",
                        "x-http-method-override",
                        "x-method-override",
                        "x-http-method");

        public Placement {
            prefix = prefix == null ? "" : prefix;
            if (kind == null) throw SecurityAuditProfile.invalid("credential placement needs a kind");
            boolean valid =
                    switch (kind) {
                        case HEADER ->
                                name != null
                                        && name.matches("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,64}")
                                        && !RESERVED.contains(name.toLowerCase(Locale.ROOT))
                                        && prefix.matches("[\\x20-\\x7E]{0,32}");
                        case COOKIE -> name == null && prefix.isEmpty();
                        case QUERY ->
                                name != null
                                        && name.matches("[A-Za-z0-9._~-]{1,64}")
                                        && prefix.isEmpty();
                    };
            if (!valid)
                throw SecurityAuditProfile.invalid(
                        "credential placement is a header, a cookie or a query parameter");
        }

        /** {@code header("Authorization", "Bearer")} sends {@code Authorization: Bearer <value>}. */
        public static Placement header(String name, String scheme) {
            return new Placement(
                    Kind.HEADER, name, scheme == null || scheme.isBlank() ? "" : scheme + " ");
        }

        /** The value is the whole cookie pair, {@code session=...}. */
        public static Placement cookie() {
            return new Placement(Kind.COOKIE, null, null);
        }

        public static Placement query(String name) {
            return new Placement(Kind.QUERY, name, null);
        }
    }

    /**
     * Resolves {@code orders-reader} from the environment variable {@code
     * TESTFORGE_AUDIT_CREDENTIAL_ORDERS_READER} of this process. Scanner processes never inherit it:
     * the executor starts them with an emptied environment.
     */
    public static SecurityAuditExecutionContext.Secrets environment() {
        return environment(System::getenv);
    }

    static SecurityAuditExecutionContext.Secrets environment(Function<String, String> variables) {
        return reference -> {
            String value = variables.apply(variable(reference));
            if (value == null || value.isEmpty())
                throw new IllegalStateException("audit credential " + reference + " is not set");
            return value.getBytes(StandardCharsets.UTF_8);
        };
    }

    static String variable(String reference) {
        return ENVIRONMENT_PREFIX
                + SecurityAuditProfile.alias(reference).toUpperCase(Locale.ROOT).replace('-', '_');
    }

    /**
     * The bridge's stdin job for {@code context}'s asset: anonymous when the asset declares no
     * credential, else with the resolved credential at {@code placement}.
     */
    static byte[] jobFor(
            SecurityAuditExecutionContext context, Map<String, Object> fields, Placement placement)
            throws Exception {
        String reference = context.asset().credentialRef();
        if (reference == null) return job(fields, null, null, null);
        byte[] secret = context.credential();
        try {
            return job(fields, placement, reference, secret);
        } finally {
            Arrays.fill(secret, (byte) 0);
        }
    }

    /**
     * The bridge's stdin job: {@code fields}, plus {@code role} and {@code credential} when {@code
     * placement} is given. The value is copied straight from {@code secret} into the job bytes and never
     * becomes a string here.
     */
    static byte[] job(
            Map<String, Object> fields, Placement placement, String role, byte[] secret)
            throws Exception {
        if (placement != null) {
            SecurityAuditProfile.alias(role);
            if (secret == null
                    || secret.length < MIN_VALUE
                    || secret.length > MAX_VALUE
                    || !printable(secret))
                throw SecurityAuditProfile.invalid(
                        "audit credential must be 8 to 4096 printable ASCII characters without"
                                + " spaces");
        }
        var out = new Wipeable();
        try {
            try (JsonGenerator json = MAPPER.createGenerator(out)) {
                json.writeStartObject();
                for (var field : fields.entrySet())
                    json.writeObjectField(field.getKey(), field.getValue());
                if (placement != null) {
                    json.writeStringField("role", role);
                    json.writeObjectFieldStart("credential");
                    json.writeStringField("kind", placement.kind().name().toLowerCase(Locale.ROOT));
                    if (placement.name() != null) json.writeStringField("name", placement.name());
                    if (!placement.prefix().isEmpty())
                        json.writeStringField("prefix", placement.prefix());
                    json.writeFieldName("value");
                    json.writeUTF8String(secret, 0, secret.length);
                    json.writeEndObject();
                }
                json.writeEndObject();
            }
            return out.toByteArray();
        } finally {
            out.wipe();
        }
    }

    private static boolean printable(byte[] value) {
        for (byte b : value) if (b < 0x21 || b > 0x7E) return false;
        return true;
    }

    /** Its buffer is zeroed once copied, so the job's only copy is the one handed to the command. */
    private static final class Wipeable extends ByteArrayOutputStream {
        synchronized void wipe() {
            Arrays.fill(buf, (byte) 0);
        }
    }
}
