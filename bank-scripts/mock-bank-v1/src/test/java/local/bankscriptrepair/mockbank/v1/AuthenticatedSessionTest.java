package local.bankscriptrepair.mockbank.v1;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Set;

import com.microsoft.playwright.APIResponse;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.Route;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.BankScriptException.CleanupResource;
import local.bankscriptrepair.bankscript.api.FailureReason;
import local.bankscriptrepair.mockbank.v1.MockBankV1AccountsExtractor.Account;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static local.bankscriptrepair.bankscript.api.BankScriptException.CleanupResource.BROWSER;
import static local.bankscriptrepair.bankscript.api.BankScriptException.CleanupResource.BROWSER_CONTEXT;
import static local.bankscriptrepair.bankscript.api.BankScriptException.CleanupResource.PAGE;
import static local.bankscriptrepair.bankscript.api.BankScriptException.CleanupResource.PLAYWRIGHT;
import static local.bankscriptrepair.bankscript.api.BankScriptException.CleanupResource.ROUTE_RESPONSE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AuthenticatedSessionTest {
    private static final String RAW_ERROR = "synthetic-password-marker synthetic-cookie-marker";
    private static final List<CleanupResource> SESSION_RESOURCES = List.of(BROWSER_CONTEXT, BROWSER, PLAYWRIGHT);
    private final List<CleanupResource> attempted = new ArrayList<>();

    @Test
    void closesEveryResourceOnceOnSuccess() throws BankScriptException {
        var session = session(Set.of());
        session.close();
        session.close();

        assertEquals(SESSION_RESOURCES, attempted);
    }

    @ParameterizedTest
    @EnumSource(value = CleanupResource.class, names = {"BROWSER_CONTEXT", "BROWSER", "PLAYWRIGHT"})
    void reportsAnIndividualCloseFailureAndStillClosesEveryResource(CleanupResource failing) throws BankScriptException {
        var session = session(Set.of(failing));

        assertCleanupFailure(assertThrows(BankScriptException.class, session::close), List.of(failing));
        session.close();

        assertEquals(SESSION_RESOURCES, attempted);
    }

    @Test
    void reportsMultipleCloseFailures() {
        var session = session(Set.copyOf(SESSION_RESOURCES));
        assertCleanupFailure(assertThrows(BankScriptException.class, session::close), SESSION_RESOURCES);
        assertEquals(SESSION_RESOURCES, attempted);
    }

    @Test
    void reportsFailureClosingPartiallyAcquiredResources() {
        var cleanup = new BrowserCleanup();
        var playwright = resource(Playwright.class, PLAYWRIGHT, Set.of());
        var browser = resource(Browser.class, BROWSER, Set.of(BROWSER));

        AuthenticatedSession.closeResources(playwright, browser, null, cleanup);

        assertCleanupFailure(assertThrows(BankScriptException.class, () -> cleanup.finish(null)), List.of(BROWSER));
        assertEquals(List.of(BROWSER, PLAYWRIGHT), attempted);
    }

    @Test
    void preservesOriginalFailureAndAttachesSanitizedCleanupDetails() {
        var primary = new BankScriptException("mock-bank", "v1", BankOperation.GET_ACCOUNTS,
                "#accountsList", FailureReason.SELECTOR_MISMATCH, "/accounts");
        var session = session(Set.of(BROWSER_CONTEXT, PLAYWRIGHT));

        var reported = assertThrows(BankScriptException.class, () -> {
            try {
                throw primary;
            } finally {
                session.closeAfter(primary);
            }
        });

        assertSame(primary, reported);
        assertEquals(BankOperation.GET_ACCOUNTS, reported.operation());
        assertEquals(FailureReason.SELECTOR_MISMATCH, reported.failureReason());
        assertEquals("#accountsList", reported.selector());
        assertEquals("/accounts", reported.safePagePath());
        assertEquals(List.of(BROWSER_CONTEXT, PLAYWRIGHT), reported.cleanupFailures());
        assertEquals(SESSION_RESOURCES, attempted);
        assertSanitized(reported);
    }

    @Test
    void preservesTransactionNavigationFailureWhenTemporaryPageCloseAlsoFails() {
        URI base = URI.create("http://127.0.0.1:8081");
        URI destination = base.resolve("/accounts/acc-001/transactions");
        var account = new Account("acc-001", "10000001", "Checking", BigDecimal.TEN,
                Currency.getInstance("USD"), destination);
        Duration timeout = Duration.ofSeconds(1);
        var config = new BankScriptConfig(base, "synthetic-user", "synthetic-password-marker", timeout, timeout, timeout);
        var page = proxy(Page.class, (instance, method, args) -> {
            if ("close".equals(method.getName())) {
                attempted.add(PAGE);
            }
            throw new PlaywrightException(RAW_ERROR);
        });
        var context = proxy(BrowserContext.class, (instance, method, args) -> {
            assertEquals("newPage", method.getName());
            return page;
        });
        var session = new AuthenticatedSession(null, null, context, null, null, new BrowserCleanup());

        var failure = assertThrows(BankScriptException.class,
                () -> new MockBankV1TransactionsExtractor().extract(session, config, account));

        assertEquals(BankOperation.GET_TRANSACTIONS, failure.operation());
        assertEquals(FailureReason.NAVIGATION_FAILED, failure.failureReason());
        assertEquals(destination.getRawPath(), failure.safePagePath());
        assertEquals(List.of(PAGE), attempted);
        assertEquals(List.of(PAGE), failure.cleanupFailures());
        assertSanitized(failure);
    }

    @Test
    void recordsResponseDisposalFailureWithoutOverwritingRouteFailure() {
        var cleanup = new BrowserCleanup();
        var page = proxy(Page.class, (instance, method, args) -> {
            assertEquals("route", method.getName());
            return null;
        });
        var response = proxy(APIResponse.class, (instance, method, args) -> {
            assertEquals("dispose", method.getName());
            throw new PlaywrightException(RAW_ERROR);
        });
        var route = proxy(Route.class, (instance, method, args) -> {
            assertEquals("fetch", method.getName());
            return response;
        });
        var guard = new V1NavigationGuard(page, 1000, cleanup);
        var routeFailure = new PlaywrightException("Simulated route failure");

        assertSame(routeFailure, assertThrows(PlaywrightException.class, () -> guard.fetch(route, result -> {
            throw routeFailure;
        })));
        assertCleanupFailure(assertThrows(BankScriptException.class, () -> cleanup.finish(null)), List.of(ROUTE_RESPONSE));
    }

    private AuthenticatedSession session(Set<CleanupResource> failing) {
        return new AuthenticatedSession(resource(Playwright.class, PLAYWRIGHT, failing),
                resource(Browser.class, BROWSER, failing), resource(BrowserContext.class, BROWSER_CONTEXT, failing),
                null, null, new BrowserCleanup());
    }

    private <T> T resource(Class<T> type, CleanupResource resource, Set<CleanupResource> failing) {
        return proxy(type, (instance, method, args) -> {
            assertEquals("close", method.getName());
            attempted.add(resource);
            if (failing.contains(resource)) {
                throw new PlaywrightException(RAW_ERROR);
            }
            return null;
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private static void assertCleanupFailure(BankScriptException failure, List<CleanupResource> resources) {
        assertEquals(BankOperation.CLEANUP, failure.operation());
        assertEquals(FailureReason.CLEANUP_FAILED, failure.failureReason());
        assertNull(failure.selector());
        assertNull(failure.safePagePath());
        assertEquals(resources, failure.cleanupFailures());
        assertSanitized(failure);
    }

    private static void assertSanitized(BankScriptException failure) {
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
        var trace = new StringWriter();
        failure.printStackTrace(new PrintWriter(trace));
        assertFalse(trace.toString().contains("synthetic-password-marker"));
        assertFalse(trace.toString().contains("synthetic-cookie-marker"));
    }
}
