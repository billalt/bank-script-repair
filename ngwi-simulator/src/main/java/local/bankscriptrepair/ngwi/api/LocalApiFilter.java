package local.bankscriptrepair.ngwi.api;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.web.filter.OncePerRequestFilter;

/** Protects the credential-backed API and prevents caching its results. */
final class LocalApiFilter extends OncePerRequestFilter {
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        if (!isLocal(request)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType("application/json");
            response.getWriter().write("{\"code\":\"LOCAL_REQUEST_REQUIRED\"}");
            return;
        }
        chain.doFilter(request, response);
    }

    private static boolean isLocal(HttpServletRequest request) {
        String host = request.getServerName();
        if (!"localhost".equalsIgnoreCase(host) && !"127.0.0.1".equals(host)
                && !"[::1]".equals(host) && !"::1".equals(host)) {
            return false;
        }
        try {
            return InetAddress.getByName(request.getRemoteAddr()).isLoopbackAddress();
        } catch (UnknownHostException error) {
            return false;
        }
    }
}
