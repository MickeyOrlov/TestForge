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
 * Hands every exchange the proxy completed to the producers a Java run feeds from its REST Assured filters —
 * {@link HttpTrafficSummary}, the {@link ContractGuard}, {@link PassiveSecurityChecks} — with the same inputs
 * those filters give them. The bodies live only for the call: nothing here keeps or writes a value.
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
        exchanges.incrementAndGet();
        try {
            analyse(event);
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

    private void analyse(ServeEvent event) {
        LoggedRequest request = event.getRequest();
        LoggedResponse response = event.getResponse();
        String method = request.getMethod().getName();
        String url = request.getUrl();
        // the address the client meant: host and base path of the service, never the proxy's
        String address = upstream + (url.startsWith("/") ? url : "/" + url);
        long millis = millis(event);
        String body = response == null ? null : body(response);
        if (response == null || failedToReachUpstream(response, body)) {
            summary.record(method, address, -1, millis);
            return;
        }
        int status = response.getStatus();
        summary.record(method, address, status, millis);
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Map<String, String> firstHeaders = new LinkedHashMap<>();
        if (response.getHeaders() != null) {
            for (HttpHeader header : response.getHeaders().all()) {
                headers.computeIfAbsent(header.key(), ignored -> new ArrayList<>()).addAll(header.values());
                firstHeaders.putIfAbsent(header.key(), header.firstValue());
            }
        }
        if (guard != null) {
            String contentType = headers.getOrDefault("Content-Type", List.of()).stream().findFirst().orElse(null);
            guard.check(method, path(url), new RuntimeExchange(Map.of(), null, status, contentType, firstHeaders,
                    body, millis, null));
        }
        if (passive != null) {
            String target = SecurityTargets.endpoint(method, address);
            try {
                boolean authenticated = request.containsHeader("Authorization") || request.containsHeader("Cookie");
                String origin = request.containsHeader("Origin") ? request.getHeader("Origin") : null;
                passive.inspect(method, address, authenticated, origin, status, headers, body == null ? "" : body);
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
