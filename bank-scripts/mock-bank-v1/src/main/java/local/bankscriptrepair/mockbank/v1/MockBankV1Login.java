package local.bankscriptrepair.mockbank.v1;

import java.net.URI;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.TimeoutError;
import com.microsoft.playwright.options.ServiceWorkerPolicy;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.EvidenceKind;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Pending;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.FailureReason;

import static local.bankscriptrepair.mockbank.v1.BankUrls.ACCOUNTS_PATH;
import static local.bankscriptrepair.mockbank.v1.BankUrls.matchesUrl;

/** Signs in to Mock Bank V1 and transfers browser ownership to the returned session. */
final class MockBankV1Login {
    private static final String LOGIN_PATH = "/login";
    private static final Map<String, String> DRIVER_ENV = Map.of(
            "PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1",
            "DEBUG", "",
            "DEBUG_FILE", "",
            "PWDEBUG", "0",
            "PWDEBUGIMPL", "",
            "NODE_DEBUG", "",
            "NODE_DEBUG_NATIVE", "",
            "NODE_OPTIONS", "",
            "SSLKEYLOGFILE", "");

    private final PlaywrightSnapshotCapture capture;

    MockBankV1Login() {
        this(PlaywrightSnapshotCapture.DISABLED);
    }

    MockBankV1Login(PlaywrightSnapshotCapture capture) {
        this.capture = capture;
    }

    AuthenticatedSession login(BankScriptConfig config) throws BankScriptException {
        Objects.requireNonNull(config, "config");
        // Playwright's Java client reads JVM DEBUG independently of the child driver's environment.
        String debug = System.getenv("DEBUG");
        if (debug != null && (debug.contains("pw:channel") || debug.contains("pw:api"))) {
            throw new BankScriptException("mock-bank", "v1", BankOperation.START_BROWSER,
                    null, FailureReason.UNSAFE_DEBUG_LOGGING, null);
        }
        Playwright playwright = null;
        Browser browser = null;
        BrowserContext context = null;
        var cleanup = new BrowserCleanup();
        try {
            Page page;
            try {
                // Keep protocol, child-process, and runtime debugging off while handling credentials.
                var launch = new BrowserType.LaunchOptions()
                        .setHeadless(true).setTimeout(config.launchTimeout().toMillis());
                Map<String, String> driverEnvironment = DRIVER_ENV;
                String launcher = System.getProperty("ngwi.worker.chromium.launcher");
                if (launcher != null) {
                    launch.setChromiumSandbox(true).setExecutablePath(Path.of(launcher));
                    driverEnvironment = new HashMap<>(DRIVER_ENV);
                    driverEnvironment.put("TMPDIR",
                            Objects.requireNonNull(System.getProperty("playwright.driver.tmpdir")));
                    driverEnvironment.put("NGWI_CHROMIUM_EXECUTABLE",
                            Objects.requireNonNull(System.getProperty("ngwi.worker.chromium.executable")));
                    driverEnvironment.put("NGWI_CHROMIUM_REGISTRATION",
                            Objects.requireNonNull(System.getProperty("ngwi.worker.chromium.registration")));
                }
                playwright = Playwright.create(new Playwright.CreateOptions().setEnv(driverEnvironment));
                capture.register(playwright);
                browser = playwright.chromium().launch(launch);
                context = browser.newContext(new Browser.NewContextOptions()
                        .setServiceWorkers(ServiceWorkerPolicy.BLOCK));
                page = context.newPage();
                capture.track(page);
                context.setDefaultTimeout(config.selectorTimeout().toMillis());
                context.setDefaultNavigationTimeout(config.navigationTimeout().toMillis());
            } catch (TimeoutError error) {
                throw new BankScriptException("mock-bank", "v1", BankOperation.START_BROWSER,
                        null, FailureReason.TIMEOUT, null);
            } catch (RuntimeException error) {
                throw new BankScriptException("mock-bank", "v1", BankOperation.START_BROWSER,
                        null, FailureReason.BROWSER_START_FAILED, null);
            }

            var guard = signIn(page, config, cleanup);
            return new AuthenticatedSession(playwright, browser, context, page, guard, cleanup);
        } catch (BankScriptException | RuntimeException | Error failure) {
            AuthenticatedSession.closeResources(playwright, browser, context, cleanup);
            cleanup.finish(failure);
            throw failure;
        }
    }

    private V1NavigationGuard signIn(Page page, BankScriptConfig config, BrowserCleanup cleanup)
            throws BankScriptException {
        URI loginUrl = config.baseUri().resolve(LOGIN_PATH);
        URI accountsUrl = config.baseUri().resolve(ACCOUNTS_PATH);
        long previousGeneration = capture.generation(page);
        Pending evidence = null;
        try {
            var guard = new V1NavigationGuard(page, config.navigationTimeout().toMillis(), cleanup);
            var reader = new V1PageReader(BankOperation.LOGIN, LOGIN_PATH, config, capture, page, PageRole.LOGIN_FORM);
            reader.navigate(page, loginUrl, guard);

            Locator form = reader.read(page.locator(V1Selectors.LOGIN_FORM), V1Selectors.LOGIN_FORM, Function.identity());
            if (!"post".equalsIgnoreCase(form.getAttribute("method"))
                    || !matchesTarget(form.getAttribute("action"), loginUrl, loginUrl)) {
                throw failure(FailureReason.SELECTOR_MISMATCH, V1Selectors.LOGIN_FORM, LOGIN_PATH);
            }
            Locator submit = reader.read(form.locator(V1Selectors.LOGIN_BUTTON), V1Selectors.LOGIN_BUTTON,
                    Function.identity());
            reader.fill(form.locator(V1Selectors.USERNAME), V1Selectors.USERNAME, config.username());
            reader.fill(form.locator(V1Selectors.PASSWORD), V1Selectors.PASSWORD, config.password());

            Response loginResponse = submit(page, submit, loginUrl, accountsUrl, config, guard, reader);
            if (loginResponse.status() == 401) {
                throw new BankScriptException("mock-bank", "v1", BankOperation.LOGIN, V1Selectors.LOGIN_BUTTON,
                        FailureReason.AUTHENTICATION_FAILED, LOGIN_PATH, "login.check-authentication");
            }
            if (loginResponse.status() != 204 || guard.blocked()) {
                throw failure(FailureReason.NAVIGATION_FAILED, V1Selectors.LOGIN_BUTTON, LOGIN_PATH);
            }

            evidence = capture.stage(page, previousGeneration, loginUrl, BankOperation.LOGIN, PageRole.LOGIN_FORM);
            new V1PageReader(BankOperation.LOGIN, ACCOUNTS_PATH, config, capture, page, PageRole.ACCOUNTS).navigate(page, accountsUrl, guard);
            PlaywrightSnapshotCapture.complete(evidence, Outcome.SUCCESS);
            return guard;
        } catch (TimeoutError error) {
            recordLoginFailure(page, previousGeneration, loginUrl, evidence);
            throw failure(FailureReason.TIMEOUT, null, LOGIN_PATH);
        } catch (PlaywrightException error) {
            recordLoginFailure(page, previousGeneration, loginUrl, evidence);
            throw failure(FailureReason.NAVIGATION_FAILED, null, LOGIN_PATH);
        } catch (BankScriptException | RuntimeException error) {
            recordLoginFailure(page, previousGeneration, loginUrl, evidence);
            throw error;
        }
    }

    private void recordLoginFailure(Page page, long previousGeneration, URI loginUrl, Pending evidence) {
        PlaywrightSnapshotCapture.complete(evidence == null || evidence == Pending.NONE
                ? capture.stage(page, previousGeneration, loginUrl, BankOperation.LOGIN, PageRole.LOGIN_FORM,
                    Outcome.FAILURE) : evidence,
                Outcome.FAILURE);
    }

    private static Response submit(Page page, Locator button, URI loginUrl, URI accountsUrl, BankScriptConfig config,
                                   V1NavigationGuard guard, V1PageReader reader) throws BankScriptException {
        long timeout = config.navigationTimeout().toMillis();
        try {
            guard.expectPost(loginUrl, route -> handleLoginPost(route, loginUrl, accountsUrl, guard));
            reader.observe(EvidenceKind.WAIT_STARTED);
            Response response = page.waitForResponse(
                    candidate -> "POST".equals(candidate.request().method()) && matchesUrl(candidate.url(), loginUrl),
                    new Page.WaitForResponseOptions().setTimeout(timeout),
                    button::click);
            reader.observe(EvidenceKind.WAIT_OK);
            return response;
        } catch (TimeoutError error) {
            reader.observe(EvidenceKind.WAIT_TIMEOUT);
            throw failure(guard.blocked() ? FailureReason.NAVIGATION_FAILED : FailureReason.TIMEOUT,
                    V1Selectors.LOGIN_BUTTON, LOGIN_PATH);
        } catch (PlaywrightException error) {
            reader.observe(EvidenceKind.WAIT_FAILED);
            throw failure(FailureReason.NAVIGATION_FAILED, V1Selectors.LOGIN_BUTTON, LOGIN_PATH);
        }
    }

    private static void handleLoginPost(Route route, URI loginUrl, URI accountsUrl, V1NavigationGuard guard) {
        guard.fetch(route, response -> {
            // The fetch updates the context's cookies. Signal a valid login to the page without forwarding its redirect.
            int status = response.status() == 401 ? 401 : 502;
            if (response.status() == 303 && matchesTarget(response.headers().get("location"), loginUrl, accountsUrl)) {
                status = 204;
            }
            route.fulfill(new Route.FulfillOptions().setStatus(status));
        });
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

    private static BankScriptException failure(FailureReason reason, String selector, String path) {
        return new BankScriptException("mock-bank", "v1", BankOperation.LOGIN, selector, reason, path);
    }
}
