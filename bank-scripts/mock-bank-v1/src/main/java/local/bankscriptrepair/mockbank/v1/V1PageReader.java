package local.bankscriptrepair.mockbank.v1;

import java.net.URI;
import java.time.DateTimeException;
import java.util.function.Function;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.TimeoutError;
import com.microsoft.playwright.options.WaitUntilState;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.FailureReason;

final class V1PageReader {
    private final BankOperation operation;
    private final String safePath;
    private final double navigationTimeout;
    private final double selectorTimeout;

    V1PageReader(BankOperation operation, String safePath, BankScriptConfig config) {
        this.operation = operation;
        this.safePath = safePath;
        navigationTimeout = config.navigationTimeout().toMillis();
        selectorTimeout = config.selectorTimeout().toMillis();
    }

    double selectorTimeout() {
        return selectorTimeout;
    }

    void navigate(Page page, URI destination, V1NavigationGuard guard) throws BankScriptException {
        try {
            verifyNavigation(guard);
            guard.expectGet(destination);
            Response response = page.navigate(destination.toString(), new Page.NavigateOptions()
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(navigationTimeout));
            verifyNavigation(guard);
            if (response == null || response.status() != 200 || response.request().redirectedFrom() != null
                    || !BankUrls.matchesUrl(response.url(), destination) || !BankUrls.matchesUrl(page.url(), destination)) {
                throw failure(FailureReason.NAVIGATION_FAILED, null);
            }
            guard.checkForHtmlRefresh();
            verifyNavigation(guard);
        } catch (TimeoutError error) {
            verifyNavigation(guard);
            throw failure(FailureReason.TIMEOUT, null);
        } catch (PlaywrightException error) {
            throw failure(FailureReason.NAVIGATION_FAILED, null);
        }
    }

    void verifyNavigation(V1NavigationGuard guard) throws BankScriptException {
        if (guard.blocked()) {
            throw failure(FailureReason.NAVIGATION_FAILED, null);
        }
    }

    <T> T read(Locator locator, String selector, Function<Locator, T> readValue) throws BankScriptException {
        try {
            if (locator.count() != 1) {
                throw failure(FailureReason.SELECTOR_MISMATCH, selector);
            }
            return readValue.apply(locator);
        } catch (TimeoutError error) {
            throw failure(FailureReason.TIMEOUT, selector);
        } catch (PlaywrightException error) {
            throw failure(FailureReason.NAVIGATION_FAILED, selector);
        } catch (IllegalArgumentException | DateTimeException error) {
            throw failure(FailureReason.INVALID_DATA, selector);
        }
    }

    void fill(Locator locator, String selector, String value) throws BankScriptException {
        read(locator, selector, field -> {
            field.fill(value, new Locator.FillOptions().setTimeout(selectorTimeout));
            return null;
        });
    }

    String text(Locator locator) {
        String value = locator.innerText(new Locator.InnerTextOptions().setTimeout(selectorTimeout)).strip();
        if (value.isEmpty()) {
            throw new IllegalArgumentException("Missing field text");
        }
        return value;
    }

    BankScriptException failure(FailureReason reason, String selector) {
        return failure(reason, selector, null);
    }

    BankScriptException failure(FailureReason reason, String selector, String stepId) {
        return new BankScriptException("mock-bank", "v1", operation, selector, reason, safePath, stepId);
    }
}
