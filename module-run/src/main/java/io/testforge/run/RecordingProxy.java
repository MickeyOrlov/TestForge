package io.testforge.run;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.common.Slf4jNotifier;
import com.github.tomakehurst.wiremock.extension.ServeEventListener;

/**
 * The embedded reverse proxy a recorded job's tests call instead of the service: WireMock on {@code 127.0.0.1},
 * one stub that forwards every request to the job's upstream — and nowhere else. It is not a forward proxy
 * (browser proxying stays off), so an absolute URL a client sends still goes to the upstream. No request
 * journal and no recorded mappings: each exchange goes to the analysis as it completes and is then dropped.
 */
final class RecordingProxy implements AutoCloseable {

    private final WireMockServer server;

    private RecordingProxy(WireMockServer server) {
        this.server = server;
    }

    /** @param upstream the job's {@code run.upstream}, already checked against its targets */
    static RecordingProxy start(String upstream, ServeEventListener analysis) {
        WireMockServer server = new WireMockServer(options()
                .bindAddress("127.0.0.1")
                .dynamicPort()
                .enableBrowserProxying(false)
                .disableRequestJournal()
                .notifier(new Slf4jNotifier(false))
                .extensions(analysis));
        server.start();
        try {
            server.stubFor(any(anyUrl()).willReturn(aResponse().proxiedFrom(upstream.replaceAll("/+$", ""))));
        } catch (RuntimeException e) {
            server.stop();
            throw e;
        }
        return new RecordingProxy(server);
    }

    /** {@code TESTFORGE_BASE_URL}: the upstream, base path included, as seen through the proxy. */
    String baseUrl() {
        return "http://127.0.0.1:" + server.port();
    }

    @Override
    public void close() {
        server.stop();
    }
}
