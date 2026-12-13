package io.testforge.security.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.testforge.security.audit.SecurityAuditCredentials.Placement;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** Where an asset's credential comes from and how it reaches a bridge's private job. */
class SecurityAuditCredentialsTest {
    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void theEnvironmentResolverReadsOneFixedlyNamedVariablePerReference() throws Exception {
        var secrets =
                SecurityAuditCredentials.environment(
                        Map.of("TESTFORGE_AUDIT_CREDENTIAL_ORDERS_READER", "synthetic-token-1")::get);
        assertThat(new String(secrets.resolve("orders-reader"), StandardCharsets.UTF_8))
                .isEqualTo("synthetic-token-1");
        assertThatThrownBy(() -> secrets.resolve("orders-writer"))
                .hasMessage("audit credential orders-writer is not set");
        assertThatThrownBy(() -> secrets.resolve("../PATH"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theJobCarriesTheValueVerbatimAndEscapedWithoutEverMakingItAString() throws Exception {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("target", "http://127.0.0.1:8080");
        fields.put("maxRequests", 10);
        String tricky = "ab\"c\\d}e{f";
        byte[] job =
                SecurityAuditCredentials.job(
                        fields, Placement.header("X-Api-Key", null), "service-key", bytes(tricky));
        var parsed = new ObjectMapper().readTree(job);
        assertThat(parsed.path("target").asText()).isEqualTo("http://127.0.0.1:8080");
        assertThat(parsed.path("maxRequests").intValue()).isEqualTo(10);
        assertThat(parsed.path("credential").path("value").asText()).isEqualTo(tricky);
        assertThat(parsed.path("credential").has("prefix")).isFalse();
        assertThat(parsed.path("credential").path("name").asText()).isEqualTo("X-Api-Key");

        assertThat(new ObjectMapper().readTree(SecurityAuditCredentials.job(fields, null, null, null)))
                .hasSize(2);
    }

    @Test
    void aValueThatCouldHideInReportTextOrBreakARequestIsRefused() {
        for (String value : new String[] {"short", "two words", "line\nbreak", "ünïcode-value"})
            assertThatThrownBy(
                            () ->
                                    SecurityAuditCredentials.job(
                                            Map.of(), Placement.cookie(), "session", bytes(value)))
                    .as(value)
                    .hasMessageContaining("printable ASCII");
        assertThatThrownBy(
                        () ->
                                SecurityAuditCredentials.job(
                                        Map.of(), Placement.cookie(), "not a role", bytes("s=12345678")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void placementsAreAHeaderACookieOrAQueryParameter() {
        assertThat(Placement.header("Authorization", "Basic").prefix()).isEqualTo("Basic ");
        assertThat(Placement.query("api_key").name()).isEqualTo("api_key");
        for (Runnable invalid :
                new Runnable[] {
                    () -> Placement.header("Host", null),
                    () -> Placement.header("Cookie", null),
                    () -> Placement.header("Bad Name", null),
                    () -> Placement.header(null, "Bearer"),
                    () -> new Placement(Placement.Kind.COOKIE, "session", null),
                    () -> new Placement(Placement.Kind.QUERY, "api_key", "k "),
                    () -> Placement.query("a&b"),
                    () -> new Placement(null, "Authorization", null)
                })
            assertThatThrownBy(invalid::run).isInstanceOf(IllegalArgumentException.class);
    }
}
