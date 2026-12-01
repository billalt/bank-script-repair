package local.bankscriptrepair.mockbank.v1;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;

/** Owns one authenticated browser session. Use and close it on the thread that opened it. */
public final class AuthenticatedSession implements AutoCloseable {
    private final Playwright playwright;
    private final Browser browser;
    private final BrowserContext context;
    private final Page page;
    private boolean closed;

    AuthenticatedSession(Playwright playwright, Browser browser, BrowserContext context, Page page) {
        this.playwright = playwright;
        this.browser = browser;
        this.context = context;
        this.page = page;
    }

    public Page page() {
        return page;
    }

    public BrowserContext context() {
        return context;
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            closeResources(playwright, browser, context);
        }
    }

    static void closeResources(Playwright playwright, Browser browser, BrowserContext context) {
        if (context != null) {
            closeQuietly(context::close);
        }
        if (browser != null) {
            closeQuietly(browser::close);
        }
        if (playwright != null) {
            closeQuietly(playwright::close);
        }
    }

    private static void closeQuietly(Runnable close) {
        try {
            close.run();
        } catch (RuntimeException ignored) {
            // Continue closing the remaining resources without exposing driver diagnostics.
        }
    }
}
