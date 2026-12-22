package local.bankscriptrepair.snapshot;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
final class SnapshotAccessFilter extends OncePerRequestFilter {
    static final String EVIDENCE_READER = SnapshotAccessFilter.class.getName() + ".evidenceReader";
    private final byte[] token;
    private final byte[] readToken;

    SnapshotAccessFilter(SnapshotSettings settings) {
        token = settings.apiToken().getBytes(StandardCharsets.US_ASCII);
        readToken = settings.evidenceReadToken() == null ? null
                : settings.evidenceReadToken().getBytes(StandardCharsets.US_ASCII);
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        String host = request.getServerName();
        if (!("localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host)
                || "::1".equals(host)) || !InetAddress.getByName(request.getRemoteAddr()).isLoopbackAddress()) {
            reject(response, 403, "LOCAL_REQUEST_REQUIRED");
            return;
        }
        var headers = request.getHeaders(HttpHeaders.AUTHORIZATION);
        String auth = headers.hasMoreElements() ? headers.nextElement() : "";
        if (!headers.hasMoreElements() && auth.length() <= 263 && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
            byte[] provided = auth.substring(7).getBytes(StandardCharsets.UTF_8);
            if (MessageDigest.isEqual(token, provided)) {
                chain.doFilter(request, response);
                return;
            }
            if (readToken != null && MessageDigest.isEqual(readToken, provided) && evidenceRead(request)) {
                request.setAttribute(EVIDENCE_READER, true);
                chain.doFilter(request, response);
                return;
            }
        }
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        reject(response, 401, "SNAPSHOT_AUTH_REQUIRED");
    }

    private static boolean evidenceRead(HttpServletRequest request) {
        return request.getMethod().equals("GET") && request.getRequestURI().matches(
                "/internal/v1/snapshots/(?:baseline|[a-f0-9-]{36}/(?:[0-9]|1[0-5])(?:/html)?"
                        + "|runs/[a-f0-9-]{36}/evidence|execution-identities"
                        + "|runs/(?:[a-fA-F0-9-]{36}|RUN[0-9]{9,19})/identity)");
    }

    private static void reject(HttpServletResponse response, int status, String code) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getWriter().write("{\"code\":\"" + code + "\"}");
    }
}
