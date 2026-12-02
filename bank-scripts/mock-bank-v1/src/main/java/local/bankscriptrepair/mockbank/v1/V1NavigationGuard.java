package local.bankscriptrepair.mockbank.v1;

import java.net.URI;
import java.util.function.Consumer;

import com.microsoft.playwright.APIResponse;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Route;
import local.bankscriptrepair.bankscript.api.BankScriptException.CleanupResource;

final class V1NavigationGuard {
    private final Page page;
    private final long timeout;
    private final BrowserCleanup cleanup;
    private URI destination;
    private String method;
    private Consumer<Route> forward;
    private boolean blocked;

    V1NavigationGuard(Page page, long timeout, BrowserCleanup cleanup) {
        this.page = page;
        this.timeout = timeout;
        this.cleanup = cleanup;
        page.route("**/*", this::intercept);
    }

    void expectGet(URI destination) {
        expect(destination, "GET", this::fetchDocument);
    }

    void expectPost(URI destination, Consumer<Route> handler) {
        expect(destination, "POST", handler);
    }

    private void expect(URI destination, String method, Consumer<Route> handler) {
        this.destination = destination;
        this.method = method;
        forward = handler;
    }

    boolean blocked() {
        return blocked;
    }

    void checkForHtmlRefresh() {
        if (!blocked && page.locator(V1Selectors.HTML_REFRESH).count() > 0) {
            blocked = true;
        }
    }

    private void intercept(Route route) {
        Request request = route.request();
        boolean topLevel = request.isNavigationRequest() && page.mainFrame().equals(request.frame());
        if (!blocked && topLevel && forward != null && method.equals(request.method())
                && BankUrls.matchesUrl(request.url(), destination)) {
            Consumer<Route> handler = forward;
            forward = null;
            handler.accept(route);
        } else if (topLevel || ("POST".equals(method) && "POST".equals(request.method()))) {
            blocked = true;
            route.abort();
        } else {
            route.resume();
        }
    }

    private void fetchDocument(Route route) {
        fetch(route, response -> {
            if ((response.status() >= 300 && response.status() < 400) || response.headers().containsKey("refresh")) {
                blocked = true;
                route.fulfill(new Route.FulfillOptions().setStatus(502).setBody("Unexpected navigation"));
            } else {
                route.fulfill(new Route.FulfillOptions().setResponse(response));
            }
        });
    }

    void fetch(Route route, Consumer<APIResponse> handleResponse) {
        APIResponse response = route.fetch(new Route.FetchOptions().setMaxRedirects(0).setTimeout(timeout));
        try {
            handleResponse.accept(response);
        } finally {
            cleanup.attempt(CleanupResource.ROUTE_RESPONSE, response::dispose);
        }
    }
}
