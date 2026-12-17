package io.testforge.console;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * The console's own guard, ahead of everything else:
 * <ul>
 *   <li>only a loopback {@code Host} (a page on another site cannot reach it through DNS rebinding);</li>
 *   <li>{@code GET} and {@code HEAD} anywhere; {@code POST} only to start a declared job or cancel one,
 *       to preview a decision and write a previewed one, or to preview a generation and write a previewed one,
 *       with the session token in {@value #TOKEN_HEADER} and, when the browser says, from the same
 *       origin — a page elsewhere can neither read the token nor send the header without CORS,
 *       which the console never grants;</li>
 *   <li>headers that keep the page to its own origin: no inline script or style, no frame, no referrer.</li>
 * </ul>
 */
public class ConsoleGuardFilter extends OncePerRequestFilter {

    static final String CONTENT_SECURITY_POLICY = "default-src 'none'; script-src 'self'; style-src 'self'; "
            + "img-src 'self' data:; connect-src 'self'; font-src 'self'; base-uri 'none'; form-action 'none'; "
            + "frame-ancestors 'none'";
    static final String TOKEN_HEADER = "X-Console-Token";
    static final Pattern ACTIONS =
            Pattern.compile("^/api/(jobs/[a-z0-9][a-z0-9-]{0,62}/start|executions/[0-9a-f-]{36}/cancel"
                    + "|decisions/preview|decisions/[0-9a-f-]{36}/apply|generate/preview|generate/[0-9a-f-]{36}/apply)$");

    private final List<String> allowedHosts;
    private final String token;

    public ConsoleGuardFilter(List<String> allowedHosts, String token) {
        this.allowedHosts = allowedHosts.stream().map(h -> h.toLowerCase(Locale.ROOT)).toList();
        this.token = token;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader("Content-Security-Policy", CONTENT_SECURITY_POLICY);
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Cross-Origin-Opener-Policy", "same-origin");
        response.setHeader("Cross-Origin-Resource-Policy", "same-origin");
        response.setHeader("Cache-Control", "no-store");
        // the container derives the server name from Host; the header itself is read first
        String host = hostHeader(request);
        if (!allowedHosts.contains(hostName(host))) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN, "the console answers on its loopback name only");
            return;
        }
        String method = request.getMethod();
        if (method.equals("GET") || method.equals("HEAD")) {
            chain.doFilter(request, response);
            return;
        }
        if (!method.equals("POST") || !ACTIONS.matcher(request.getRequestURI()).matches()) {
            response.setHeader("Allow", "GET, HEAD");
            response.sendError(HttpServletResponse.SC_METHOD_NOT_ALLOWED,
                    "the console only reads, runs declared jobs and writes previewed decisions and generations");
            return;
        }
        if (!sameToken(request.getHeader(TOKEN_HEADER)) || !sameOrigin(request, host)) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN, "a console action comes from the console's own page");
            return;
        }
        chain.doFilter(request, response);
    }

    private static String hostHeader(HttpServletRequest request) {
        return request.getHeader("Host") != null ? request.getHeader("Host") : request.getServerName();
    }

    private boolean sameToken(String sent) {
        return sent != null && MessageDigest.isEqual(sent.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8));
    }

    /** {@code Sec-Fetch-Site} and {@code Origin}, when the browser sends them, name this console. */
    private static boolean sameOrigin(HttpServletRequest request, String host) {
        String site = request.getHeader("Sec-Fetch-Site");
        if (site != null && !site.equals("same-origin")) {
            return false;
        }
        String origin = request.getHeader("Origin");
        if (origin == null) {
            return true;
        }
        try {
            String authority = URI.create(origin).getRawAuthority();
            return authority != null && authority.equalsIgnoreCase(host.strip());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** {@code localhost:8787} → {@code localhost}; {@code [::1]:8787} → {@code [::1]}. */
    static String hostName(String host) {
        if (host == null) {
            return "";
        }
        String value = host.strip().toLowerCase(Locale.ROOT);
        if (value.startsWith("[")) {
            int end = value.indexOf(']');
            return end < 0 ? value : value.substring(0, end + 1);
        }
        int colon = value.indexOf(':');
        return colon < 0 ? value : value.substring(0, colon);
    }
}
