package local.bankscriptrepair.mockbank.v1;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.BankScriptException.CleanupResource;

/** Owns one authenticated browser session. Use and close it on the thread that opened it. */
final class AuthenticatedSession implements AutoCloseable {
    private final Playwright playwright;
    private final Browser browser;
    private final BrowserContext context;
    private final Page page;
    private final V1NavigationGuard navigationGuard;
    private final BrowserCleanup cleanup;
    private boolean closed;

    AuthenticatedSession(Playwright playwright, Browser browser, BrowserContext context, Page page,
                         V1NavigationGuard navigationGuard, BrowserCleanup cleanup) {
        this.playwright = playwright;
        this.browser = browser;
        this.context = context;
        this.page = page;
        this.navigationGuard = navigationGuard;
        this.cleanup = cleanup;
    }

    public Page page() {
        return page;
    }

    public BrowserContext context() {
        return context;
    }

    V1NavigationGuard navigationGuard() {
        return navigationGuard;
    }

    @Override
    public void close() throws BankScriptException {
        closeAfter(null);
    }

    void closeAfter(Throwable primary) throws BankScriptException {
        if (!closed) {
            closed = true;
            closeResources(playwright, browser, context, cleanup);
            cleanup.finish(primary);
        }
    }

    static void closeResources(Playwright playwright, Browser browser, BrowserContext context,
                               BrowserCleanup cleanup) {
        if (context != null) {
            // The context owns the login page and any other pages still open.
            cleanup.attempt(CleanupResource.BROWSER_CONTEXT, context::close);
        }
        if (browser != null) {
            cleanup.attempt(CleanupResource.BROWSER, browser::close);
        }
        if (playwright != null) {
            cleanup.attempt(CleanupResource.PLAYWRIGHT, playwright::close);
        }
    }
}
