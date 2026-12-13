package io.testforge.security;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The optional credential a process bridge receives in its stdin job. Only the scoped gateway ever sends
 * it, on the upstream side: the scanner sees neither the value nor where it goes.
 *
 * <p>Two optional job fields, present together or not at all: {@code role} (a non-sensitive name that
 * labels coverage rows) and {@code credential}: {@code {"kind":"header","name":"Authorization",
 * "prefix":"Bearer ","value":"..."}}, {@code {"kind":"cookie","value":"session=..."}} or {@code
 * {"kind":"query","name":"api_key","value":"..."}}. The value is printable ASCII without spaces, at most
 * 4096 characters. Nothing about it is ever printed.
 */
final class SecurityBridgeCredential {
    static final Set<String> FIELDS = Set.of("credential", "role");
    private static final Set<String> CREDENTIAL_FIELDS = Set.of("kind", "name", "prefix", "value");
    private static final Pattern HEADER = Pattern.compile("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,64}");
    private static final Pattern QUERY = Pattern.compile("[A-Za-z0-9._~-]{1,64}");
    private static final Pattern ROLE = Pattern.compile("[a-zA-Z][a-zA-Z0-9_-]{0,63}");
    private static final Pattern VALUE = Pattern.compile("[\\x21-\\x7E]{1,4096}");
    private static final Pattern PREFIX = Pattern.compile("[\\x20-\\x7E]{0,32}");
    private static final Pattern COOKIE = Pattern.compile("[A-Za-z0-9!#$%&'*+.^_`|~-]+=[^;,]*");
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

    record Parsed(SecurityScanGateway.Credential credential, String role) {
        boolean anonymous() {
            return role == null;
        }

        @Override
        public String toString() {
            return "SecurityBridgeCredential[redacted]";
        }
    }

    private SecurityBridgeCredential() {}

    /** Anonymous when the job has neither field; invalid when it has one, or either is malformed. */
    static Parsed parse(JsonNode job) {
        boolean credential = job.has("credential"), role = job.has("role");
        if (!credential && !role) return new Parsed(SecurityScanGateway.Credential.anonymous(), null);
        if (credential != role) throw invalid();
        JsonNode roleNode = job.get("role");
        if (!roleNode.isTextual() || !ROLE.matcher(roleNode.textValue()).matches()) throw invalid();
        JsonNode node = job.get("credential");
        if (!node.isObject()) throw invalid();
        node.fieldNames()
                .forEachRemaining(
                        field -> {
                            if (!CREDENTIAL_FIELDS.contains(field)) throw invalid();
                        });
        String kind = text(node, "kind");
        String value = text(node, "value");
        String name = node.has("name") ? text(node, "name") : null;
        String prefix = node.has("prefix") ? text(node, "prefix") : null;
        if (kind == null || value == null || !VALUE.matcher(value).matches()) throw invalid();
        var parsed =
                switch (kind) {
                    case "header" -> {
                        if (name == null
                                || !HEADER.matcher(name).matches()
                                || RESERVED.contains(name.toLowerCase(Locale.ROOT))
                                || prefix != null && !PREFIX.matcher(prefix).matches())
                            throw invalid();
                        yield new SecurityScanGateway.Credential(
                                name, (prefix == null ? "" : prefix) + value, null, null);
                    }
                    case "cookie" -> {
                        if (name != null || prefix != null || !COOKIE.matcher(value).matches())
                            throw invalid();
                        yield new SecurityScanGateway.Credential("Cookie", value, null, null);
                    }
                    case "query" -> {
                        if (name == null || prefix != null || !QUERY.matcher(name).matches())
                            throw invalid();
                        yield new SecurityScanGateway.Credential(null, null, name, value);
                    }
                    default -> throw invalid();
                };
        return new Parsed(parsed, roleNode.textValue());
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null) return null;
        if (!value.isTextual()) throw invalid();
        return value.textValue();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("invalid job credential");
    }
}
