package local.bankscriptrepair.mockbank.v1;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class ChromiumSmokeIT {
    @Test
    void launchesAndClosesHeadlessChromium() {
        try (Playwright playwright = Playwright.create()) {
            Browser browser = playwright.chromium().launch(
                    new BrowserType.LaunchOptions().setHeadless(true).setTimeout(30_000));
            try (browser; BrowserContext context = browser.newContext()) {
                Page page = context.newPage();
                page.setContent("<!doctype html><title>Chromium smoke test</title>");
                assertEquals("Chromium smoke test", page.title());
            }
            assertFalse(browser.isConnected());
        }
    }
}
