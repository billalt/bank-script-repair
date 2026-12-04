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
    private final byte[] token;

    SnapshotAccessFilter(SnapshotSettings settings) {
        token = settings.apiToken().getBytes(StandardCharsets.US_ASCII);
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
        if (headers.hasMoreElements() || auth.length() > 263 || !auth.regionMatches(true, 0, "Bearer ", 0, 7)
                || !MessageDigest.isEqual(token, auth.substring(7).getBytes(StandardCharsets.UTF_8))) {
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            reject(response, 401, "SNAPSHOT_AUTH_REQUIRED");
            return;
        }
        chain.doFilter(request, response);
    }

    private static void reject(HttpServletResponse response, int status, String code) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getWriter().write("{\"code\":\"" + code + "\"}");
    }
}
