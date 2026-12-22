package local.bankscriptrepair.observability;

import java.io.IOException;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** Uses fixed route classes. Raw URLs, headers and message bodies never become attributes. */
public final class RepairTelemetryHttp implements Filter, org.springframework.core.Ordered {
    @Override public int getOrder() { return HIGHEST_PRECEDENCE; }
    @Override public void doFilter(ServletRequest input, ServletResponse output, FilterChain chain)
            throws IOException, ServletException {
        var request = (HttpServletRequest) input;
        if (RepairTelemetry.enabled() && request.getRequestURI().equals("/internal/v1/telemetry/live")
                && java.util.Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1").contains(request.getRemoteAddr())) {
            output.setContentType("text/plain");
            output.getWriter().write("repair_process_alive 1\n");
            return;
        }
        String name = RepairTelemetry.enabled() ? operation(request.getRequestURI()) : null;
        if (name == null) {
            chain.doFilter(input, output);
            return;
        }
        var response = (HttpServletResponse) output;
        try (var span = RepairTelemetry.server(name, request.getHeader("traceparent"))) {
            response.setHeader("traceparent", RepairTelemetry.header());
            try {
                chain.doFilter(input, output);
                int status = response.getStatus();
                span.outcome(status == 204 ? "empty" : status >= 500 ? "error" : status >= 400 ? "rejected" : "ok");
            } catch (IOException | ServletException | RuntimeException error) {
                span.outcome("error");
                throw error;
            }
        }
    }

    private static String operation(String uri) {
        if (uri.equals("/api/v1/runs")) return "http.execution";
        if (uri.startsWith("/internal/v1/snapshots")) return "http.evidence";
        if (uri.startsWith("/internal/v1/reports")) return "http.reporting";
        if (uri.startsWith("/internal/v1/validation")) return "http.validation";
        if (uri.contains("/publisher/") && uri.startsWith("/internal/v1/review")) return "http.publisher";
        if (uri.startsWith("/internal/v1/review")) return "http.human_review";
        if (!uri.startsWith("/internal/v1/investigation")) return null;
        if (uri.contains("/knowledge/")) return "http.knowledge";
        if (uri.endsWith("/knowledge")) return "http.retrieval";
        if (uri.endsWith("/reserve") || uri.endsWith("/record")) return "http.accounting";
        return "http.agent_queue";
    }
}
