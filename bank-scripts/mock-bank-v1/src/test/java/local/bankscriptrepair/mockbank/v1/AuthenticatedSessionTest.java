package local.bankscriptrepair.mockbank.v1;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Playwright;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AuthenticatedSessionTest {
    @Test
    void closesEachResourceOnceEvenWhenCleanupThrows() {
        var closed = new ArrayList<String>();
        var playwright = resource(Playwright.class, () -> closed.add("driver"));
        var browser = resource(Browser.class, () -> {
            closed.add("browser");
            throw new IllegalStateException("Simulated browser close failure");
        });
        var context = resource(BrowserContext.class, () -> {
            closed.add("context");
            throw new IllegalStateException("Simulated context close failure");
        });
        var session = new AuthenticatedSession(playwright, browser, context, null);

        session.close();
        session.close();

        assertEquals(List.of("context", "browser", "driver"), closed);
    }

    @Test
    void closesAcquiredResourcesWhenInitializationIsIncomplete() {
        var closed = new ArrayList<String>();
        var playwright = resource(Playwright.class, () -> closed.add("driver"));
        var browser = resource(Browser.class, () -> closed.add("browser"));

        AuthenticatedSession.closeResources(playwright, browser, null);

        assertEquals(List.of("browser", "driver"), closed);
    }

    private static <T> T resource(Class<T> type, Runnable close) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            if (method.getName().equals("close") && method.getParameterCount() == 0) {
                close.run();
                return null;
            }
            throw new AssertionError("Unexpected resource operation");
        }));
    }
}
