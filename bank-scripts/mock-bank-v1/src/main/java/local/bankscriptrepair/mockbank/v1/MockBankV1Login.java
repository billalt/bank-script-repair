package local.bankscriptrepair.mockbank.v1;

import java.net.URI;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

import com.microsoft.playwright.APIResponse;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.TimeoutError;
import com.microsoft.playwright.options.ServiceWorkerPolicy;
import com.microsoft.playwright.options.WaitUntilState;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.FailureReason;

/** Signs in to Mock Bank V1 and transfers browser ownership to the returned session. */
public final class MockBankV1Login {
    private static final String LOGIN_PATH = "/login";
    private static final String ACCOUNTS_PATH = "/accounts";

    public AuthenticatedSession login(BankScriptConfig config) throws BankScriptException {
        Objects.requireNonNull(config, "config");
        Playwright playwright = null;
        Browser browser = null;
        BrowserContext context = null;
        boolean authenticated = false;
        try {
            Page page;
            try {
                // Browser provisioning is explicit so login never triggers a browser download.
                playwright = Playwright.create(new Playwright.CreateOptions()
                        .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
                browser = playwright.chromium().launch(new BrowserType.LaunchOptions()
                        .setHeadless(true).setTimeout(config.launchTimeout().toMillis()));
                context = browser.newContext(new Browser.NewContextOptions()
                        .setServiceWorkers(ServiceWorkerPolicy.BLOCK));
                page = context.newPage();
                context.setDefaultTimeout(config.selectorTimeout().toMillis());
                context.setDefaultNavigationTimeout(config.navigationTimeout().toMillis());
            } catch (TimeoutError error) {
                throw new BankScriptException("mock-bank", "v1", BankOperation.START_BROWSER,
                        null, FailureReason.TIMEOUT, null);
            } catch (RuntimeException error) {
                throw new BankScriptException("mock-bank", "v1", BankOperation.START_BROWSER,
                        null, FailureReason.BROWSER_START_FAILED, null);
            }

            signIn(page, config);
            var session = new AuthenticatedSession(playwright, browser, context, page);
            authenticated = true;
            return session;
        } finally {
            if (!authenticated) {
                AuthenticatedSession.closeResources(playwright, browser, context);
            }
        }
    }

    private static void signIn(Page page, BankScriptConfig config) throws BankScriptException {
        URI loginUrl = config.baseUri().resolve(LOGIN_PATH);
        URI accountsUrl = config.baseUri().resolve(ACCOUNTS_PATH);
        try {
            Response loginPage = page.navigate(loginUrl.toString(),
                    new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            if (loginPage == null || loginPage.status() != 200 || loginPage.request().redirectedFrom() != null
                    || !matchesUrl(loginPage.url(), loginUrl) || !matchesUrl(page.url(), loginUrl)) {
                throw failure(FailureReason.NAVIGATION_FAILED, null, LOGIN_PATH);
            }

            Locator form = requireOne(page.locator(V1Selectors.LOGIN_FORM), V1Selectors.LOGIN_FORM);
            if (!"post".equalsIgnoreCase(form.getAttribute("method"))
                    || !matchesTarget(form.getAttribute("action"), loginUrl, loginUrl)) {
                throw failure(FailureReason.SELECTOR_MISMATCH, V1Selectors.LOGIN_FORM, LOGIN_PATH);
            }
            Locator username = requireOne(form.locator(V1Selectors.USERNAME), V1Selectors.USERNAME);
            Locator password = requireOne(form.locator(V1Selectors.PASSWORD), V1Selectors.PASSWORD);
            Locator submit = requireOne(form.locator(V1Selectors.LOGIN_BUTTON), V1Selectors.LOGIN_BUTTON);
            fill(username, V1Selectors.USERNAME, config.username());
            fill(password, V1Selectors.PASSWORD, config.password());

            Response loginResponse = submit(page, submit, loginUrl, accountsUrl, config);
            if (loginResponse.status() == 401) {
                throw failure(FailureReason.AUTHENTICATION_FAILED, V1Selectors.LOGIN_BUTTON, LOGIN_PATH);
            }
            if (loginResponse.status() != 303
                    || !matchesTarget(loginResponse.headerValue("location"), loginUrl, accountsUrl)) {
                throw failure(FailureReason.NAVIGATION_FAILED, V1Selectors.LOGIN_BUTTON, LOGIN_PATH);
            }
            awaitAccounts(page, loginResponse, accountsUrl);
        } catch (TimeoutError error) {
            throw failure(FailureReason.TIMEOUT, null, LOGIN_PATH);
        } catch (PlaywrightException error) {
            throw failure(FailureReason.NAVIGATION_FAILED, null, LOGIN_PATH);
        }
    }

    private static Locator requireOne(Locator locator, String selector) throws BankScriptException {
        if (locator.count() != 1) {
            throw failure(FailureReason.SELECTOR_MISMATCH, selector, LOGIN_PATH);
        }
        return locator;
    }

    private static void fill(Locator field, String selector, String value) throws BankScriptException {
        try {
            field.fill(value);
        } catch (TimeoutError error) {
            throw failure(FailureReason.TIMEOUT, selector, LOGIN_PATH);
        } catch (PlaywrightException error) {
            throw failure(FailureReason.SELECTOR_MISMATCH, selector, LOGIN_PATH);
        }
    }

    private static Response submit(Page page, Locator button, URI loginUrl, URI accountsUrl, BankScriptConfig config)
            throws BankScriptException {
        long timeout = config.navigationTimeout().toMillis();
        Consumer<Route> guard = route -> guardLoginPost(route, loginUrl, accountsUrl, timeout);
        try {
            page.route("**/*", guard);
            Response response = page.waitForResponse(
                    candidate -> "POST".equals(candidate.request().method()) && matchesUrl(candidate.url(), loginUrl),
                    new Page.WaitForResponseOptions().setTimeout(timeout),
                    button::click);
            page.unroute("**/*", guard);
            return response;
        } catch (TimeoutError error) {
            throw failure(FailureReason.TIMEOUT, V1Selectors.LOGIN_BUTTON, LOGIN_PATH);
        } catch (PlaywrightException error) {
            throw failure(FailureReason.NAVIGATION_FAILED, V1Selectors.LOGIN_BUTTON, LOGIN_PATH);
        }
    }

    private static void guardLoginPost(Route route, URI loginUrl, URI accountsUrl, long timeout) {
        Request request = route.request();
        if (!"POST".equals(request.method())) {
            route.resume();
            return;
        }
        if (!request.isNavigationRequest() || !matchesUrl(request.url(), loginUrl)) {
            route.abort();
            return;
        }

        APIResponse response = route.fetch(new Route.FetchOptions().setMaxRedirects(0).setTimeout(timeout));
        try {
            boolean redirect = response.status() >= 300 && response.status() < 400;
            if (redirect && (response.status() != 303
                    || !matchesTarget(response.headers().get("location"), loginUrl, accountsUrl))) {
                route.fulfill(new Route.FulfillOptions().setStatus(502).setBody("Unexpected login redirect"));
            } else {
                route.fulfill(new Route.FulfillOptions().setResponse(response));
            }
        } finally {
            response.dispose();
        }
    }

    private static void awaitAccounts(Page page, Response loginResponse, URI accountsUrl)
            throws BankScriptException {
        try {
            page.waitForURL(url -> matchesUrl(url, accountsUrl),
                    new Page.WaitForURLOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            Request redirect = loginResponse.request().redirectedTo();
            Response accountsResponse = redirect == null ? null : redirect.existingResponse();
            if (accountsResponse == null || !"GET".equals(redirect.method()) || redirect.redirectedTo() != null
                    || accountsResponse.status() != 200
                    || !matchesUrl(accountsResponse.url(), accountsUrl)) {
                throw failure(FailureReason.NAVIGATION_FAILED, null, ACCOUNTS_PATH);
            }
        } catch (TimeoutError error) {
            throw failure(FailureReason.TIMEOUT, null, ACCOUNTS_PATH);
        } catch (PlaywrightException error) {
            throw failure(FailureReason.NAVIGATION_FAILED, null, ACCOUNTS_PATH);
        }
    }

    private static boolean matchesTarget(String target, URI base, URI expected) {
        if (target == null || target.isBlank()) {
            return false;
        }
        try {
            return matchesUrl(base.resolve(target).toString(), expected);
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    private static boolean matchesUrl(String url, URI expected) {
        try {
            URI actual = URI.create(url);
            return expected.getScheme().equalsIgnoreCase(actual.getScheme())
                    && expected.getHost().equalsIgnoreCase(actual.getHost())
                    && effectivePort(expected) == effectivePort(actual)
                    && expected.getRawPath().equals(actual.getRawPath())
                    && actual.getRawUserInfo() == null && actual.getRawQuery() == null && actual.getRawFragment() == null;
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    private static int effectivePort(URI url) {
        if (url.getPort() != -1) {
            return url.getPort();
        }
        return "https".equalsIgnoreCase(url.getScheme()) ? 443 : 80;
    }

    private static BankScriptException failure(FailureReason reason, String selector, String path) {
        return new BankScriptException("mock-bank", "v1", BankOperation.LOGIN, selector, reason, path);
    }
}
