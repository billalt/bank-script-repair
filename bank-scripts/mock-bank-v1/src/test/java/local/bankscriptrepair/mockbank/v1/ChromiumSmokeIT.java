package local.bankscriptrepair.mockbank.v1;

import java.net.URI;
import java.time.Duration;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.FailureReason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reportsClosedPageOrDisconnectedBrowserAsNavigationFailure(boolean disconnectBrowser) {
        Duration timeout = Duration.ofSeconds(1);
        var config = new BankScriptConfig(URI.create("http://127.0.0.1:8081"), "synthetic-fixture-user",
                "synthetic-fixture-password", timeout, timeout, timeout);
        var reader = new V1PageReader(BankOperation.GET_ACCOUNTS, "/accounts", config, PlaywrightSnapshotCapture.DISABLED, null, null);

        try (Playwright playwright = Playwright.create(); Browser browser = playwright.chromium().launch(
                new BrowserType.LaunchOptions().setHeadless(true).setTimeout(30_000))) {
            Page page = browser.newPage();
            page.setContent("<ul id='accountsList'></ul>");
            var accounts = page.locator(V1Selectors.ACCOUNTS_LIST);
            assertEquals(1, accounts.count());
            if (disconnectBrowser) {
                browser.close();
            } else {
                page.close();
            }

            var failure = assertThrows(BankScriptException.class,
                    () -> reader.read(accounts, V1Selectors.ACCOUNTS_LIST, reader::text));

            assertEquals(BankOperation.GET_ACCOUNTS, failure.operation());
            assertEquals(FailureReason.NAVIGATION_FAILED, failure.failureReason());
            assertEquals("#accountsList", failure.selector());
            assertEquals("/accounts", failure.safePagePath());
            assertEquals("GET_ACCOUNTS failed (NAVIGATION_FAILED)", failure.getMessage());
            assertNull(failure.getCause());
        }
    }
}
