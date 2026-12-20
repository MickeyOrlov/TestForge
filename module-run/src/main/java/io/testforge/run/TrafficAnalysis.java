package io.testforge.run;

import com.github.tomakehurst.wiremock.common.Gzip;
import com.github.tomakehurst.wiremock.extension.Parameters;
import com.github.tomakehurst.wiremock.extension.ServeEventListener;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.LoggedResponse;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.testforge.api.explorer.ContractGuard;
import io.testforge.api.explorer.RuntimeExchange;
import io.testforge.http.HttpTrafficSummary;
import io.testforge.security.PassiveSecurityChecks;
import io.testforge.security.SecurityCollector;
import io.testforge.security.SecurityTargets;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Hands every exchange the proxy completed, and every one {@link HarTraffic} reads, to the producers a Java run
 * feeds from its REST Assured filters — {@link HttpTrafficSummary}, the {@link ContractGuard},
 * {@link PassiveSecurityChecks} — with the same inputs those filters give them. The bodies live only for the
 * call: nothing here keeps or writes a value.
 *
 * <p>Runs on the proxy's threads; every producer it calls is thread-safe. A producer that throws never fails
 * the exchange: the client already has its response.
 */
final class TrafficAnalysis implements ServeEventListener {

    static final String NAME = "testforge-traffic-analysis";
    private static final String PROXY_FAILURE = " failure trying to make a proxied request from WireMock";

    private final String upstream;
    private final HttpTrafficSummary summary;
    private final ContractGuard guard;
    private final PassiveSecurityChecks passive;
    private final SecurityCollector collector;
    private final AtomicLong exchanges = new AtomicLong();
    private final AtomicLong unanalysed = new AtomicLong();
    private final AtomicLong withoutBody = new AtomicLong();

    /**
     * One request and its response, held only while it is judged.
     *
     * @param address the absolute URL the client meant: the upstream's, never the proxy's
     * @param path    the path below the upstream's base path, without the query: what the document's paths read
     * @param status  {@code -1} when no response arrived
     * @param headers the response's, by case-insensitive name
     * @param body    decompressed; {@code null} when it was not recorded
     * @param origin  the request's {@code Origin}, or {@code null}
     */
    record Exchange(String method, String address, String path, int status, Map<String, List<String>> headers,
                    String body, boolean authenticated, String origin, long millis) {

        /** Without its values: an exchange never reaches a log by accident. */
        @Override
        public String toString() {
            return "Exchange";
        }
    }

    /**
     * @param upstream  the job's {@code run.upstream}, without a trailing slash: what the client meant to call
     * @param guard     {@code null} when the contract guard is off
     * @param passive   {@code null} when the passive security checks are off
     */
    TrafficAnalysis(String upstream, HttpTrafficSummary summary, ContractGuard guard, PassiveSecurityChecks passive,
                    SecurityCollector collector) {
        this.upstream = upstream.replaceAll("/+$", "");
        this.summary = summary;
        this.guard = guard;
        this.passive = passive;
        this.collector = collector;
    }

    @Override
    public String getName() {
        return NAME;
    }

    @Override
    public void afterComplete(ServeEvent event, Parameters parameters) {
        Exchange exchange;
        try {
            exchange = exchange(event);
        } catch (RuntimeException e) {
            exchanges.incrementAndGet();
            unanalysed.incrementAndGet();
            return;
        }
        take(exchange);
    }

    /** One exchange, from the proxy or from a HAR: the producers cannot tell them apart. */
    void take(Exchange exchange) {
        exchanges.incrementAndGet();
        try {
            analyse(exchange);
        } catch (RuntimeException e) {
            unanalysed.incrementAndGet();
        }
    }

    long exchanges() {
        return exchanges.get();
    }

    /** Exchanges a producer could not take: the reports undercount them. */
    long unanalysed() {
        return unanalysed.get();
    }

    /** Exchanges whose response body a HAR did not hold: counted in the summary, judged by nothing else. */
    long withoutBody() {
        return withoutBody.get();
    }

    /** What the recording proxy saw, as the producers take it. */
    private Exchange exchange(ServeEvent event) {
        LoggedRequest request = event.getRequest();
        LoggedResponse response = event.getResponse();
        String method = request.getMethod().getName();
        String url = request.getUrl();
        // the address the client meant: host and base path of the service, never the proxy's
        String address = upstream + (url.startsWith("/") ? url : "/" + url);
        boolean authenticated = request.containsHeader("Authorization") || request.containsHeader("Cookie");
        String origin = request.containsHeader("Origin") ? request.getHeader("Origin") : null;
        String body = response == null ? null : body(response);
        boolean answered = response != null && !failedToReachUpstream(response, body);
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (answered && response.getHeaders() != null) {
            for (HttpHeader header : response.getHeaders().all()) {
                headers.computeIfAbsent(header.key(), ignored -> new ArrayList<>()).addAll(header.values());
            }
            // the proxy's own, not the service's
            headers.remove(RecordingProxy.MARK);
        }
        return new Exchange(method, address, path(url), answered ? response.getStatus() : -1, headers, body,
                authenticated, origin, millis(event));
    }

    private void analyse(Exchange exchange) {
        summary.record(exchange.method(), exchange.address(), exchange.status(), exchange.millis());
        if (exchange.status() < 0) {
            return;
        }
        String target = SecurityTargets.endpoint(exchange.method(), exchange.address());
        if (exchange.body() == null) {
            // a verdict on a body nobody saw would be a pass nobody earned
            withoutBody.incrementAndGet();
            if (passive != null) {
                collector.covered("passive", target, null, "not_measured", "the response body was not recorded");
            }
            return;
        }
        if (guard != null) {
            Map<String, String> firstHeaders = new LinkedHashMap<>();
            exchange.headers().forEach((name, values) -> firstHeaders.put(name, values.isEmpty() ? "" : values.getFirst()));
            guard.check(exchange.method(), exchange.path(), new RuntimeExchange(Map.of(), null, exchange.status(),
                    exchange.headers().getOrDefault("Content-Type", List.of()).stream().findFirst().orElse(null),
                    firstHeaders, exchange.body(), exchange.millis(), null));
        }
        if (passive != null) {
            try {
                passive.inspect(exchange.method(), exchange.address(), exchange.authenticated(), exchange.origin(),
                        exchange.status(), exchange.headers(), exchange.body());
                collector.covered("passive-response", target, null, "measured", null);
            } catch (RuntimeException e) {
                collector.covered("passive", target, null, "not_measured", "response inspection failed");
            }
        }
    }

    /** WireMock answers 500 with this text when it cannot reach the upstream: no response arrived. */
    private static boolean failedToReachUpstream(LoggedResponse response, String body) {
        return response.getStatus() == 500 && body != null && body.contains(PROXY_FAILURE)
                && (body.startsWith("Network") || body.startsWith("SSL"));
    }

    /** The body as the client reads it: decompressed when the service gzipped it. */
    private static String body(LoggedResponse response) {
        byte[] bytes = response.getBody();
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        if (bytes.length > 2 && (bytes[0] & 0xff) == 0x1f && (bytes[1] & 0xff) == 0x8b) {
            return Gzip.unGzipToString(bytes);
        }
        return response.getBodyAsString() != null ? response.getBodyAsString()
                : new String(bytes, StandardCharsets.UTF_8);
    }

    /** The path relative to the upstream's base path, without the query: what the document's paths read. */
    private static String path(String url) {
        int query = url.indexOf('?');
        String path = query < 0 ? url : url.substring(0, query);
        return path.isEmpty() ? "/" : path;
    }

    private static long millis(ServeEvent event) {
        try {
            Integer total = event.getTiming() == null ? null : event.getTiming().getTotalTime();
            return total == null ? 0 : total;
        } catch (RuntimeException e) {
            return 0;
        }
    }
}
