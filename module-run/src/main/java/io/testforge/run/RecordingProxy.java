package io.testforge.run;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.common.Slf4jNotifier;
import com.github.tomakehurst.wiremock.extension.ResponseTransformerV2;
import com.github.tomakehurst.wiremock.extension.ServeEventListener;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.Response;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.util.UUID;

/**
 * The embedded reverse proxy a recorded job's tests call instead of the service: WireMock on {@code 127.0.0.1},
 * one stub that forwards every request to the job's upstream — and nowhere else. It is not a forward proxy
 * (browser proxying stays off), so an absolute URL a client sends still goes to the upstream. No request
 * journal and no recorded mappings: each exchange goes to the analysis as it completes and is then dropped.
 */
final class RecordingProxy implements AutoCloseable {

    /** The one header the proxy adds to a response; the analysis does not see it. */
    static final String MARK = "TestForge-Proxy";

    private final WireMockServer server;
    private final String baseUrl;
    private final String mark;

    private RecordingProxy(WireMockServer server, String mark) {
        this.server = server;
        this.baseUrl = "http://127.0.0.1:" + server.port();
        this.mark = mark;
    }

    /** @param upstream the job's {@code run.upstream}, already checked against its targets */
    static RecordingProxy start(String upstream, ServeEventListener analysis) {
        String mark = UUID.randomUUID().toString();
        WireMockServer server = new WireMockServer(options()
                .bindAddress("127.0.0.1")
                .dynamicPort()
                .enableBrowserProxying(false)
                .disableRequestJournal()
                .notifier(new Slf4jNotifier(false))
                .extensions(analysis, new Marker(mark)));
        server.start();
        try {
            server.stubFor(any(anyUrl()).willReturn(aResponse().proxiedFrom(upstream.replaceAll("/+$", ""))));
            return new RecordingProxy(server, mark);
        } catch (RuntimeException e) {
            server.stop();
            throw e;
        }
    }

    /** {@code TESTFORGE_BASE_URL}: the upstream, base path included, as seen through the proxy. */
    String baseUrl() {
        return baseUrl;
    }

    /**
     * The value of {@value #MARK} in every response this proxy returns, its own "could not reach the service"
     * included: random, new for each run. A HAR entry that carries it was already counted here.
     */
    String mark() {
        return mark;
    }

    @Override
    public void close() {
        server.stop();
    }

    private record Marker(String mark) implements ResponseTransformerV2 {

        @Override
        public Response transform(Response response, ServeEvent event) {
            return Response.Builder.like(response).but()
                    .headers(response.getHeaders().plus(new HttpHeader(MARK, mark))).build();
        }

        @Override
        public String getName() {
            return "testforge-proxy-mark";
        }
    }
}
