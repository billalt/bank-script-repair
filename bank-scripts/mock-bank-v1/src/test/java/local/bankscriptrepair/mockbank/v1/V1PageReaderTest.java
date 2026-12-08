package local.bankscriptrepair.mockbank.v1;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.time.Duration;
import java.util.function.Function;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.TimeoutError;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.FailureReason;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class V1PageReaderTest {
    private static final String RAW_ERROR = "raw browser error with synthetic password and session cookie markers";
    private static final String SELECTOR = "#username";

    @ParameterizedTest
    @ValueSource(ints = {0, 2})
    void reportsSelectorMismatchOnlyWhenMatchCountIsWrong(int matches) {
        var failure = assertThrows(BankScriptException.class,
                () -> reader().fill(locator(matches, null, null), SELECTOR, "synthetic-fixture-password"));

        assertFailure(failure, FailureReason.SELECTOR_MISMATCH);
    }

    @ParameterizedTest
    @CsvSource({"true, TIMEOUT", "false, TIMEOUT", "true, NAVIGATION_FAILED", "false, NAVIGATION_FAILED"})
    void classifiesBrowserFailuresAndTimeoutsDuringSelectorOperations(boolean fill, FailureReason reason) {
        PlaywrightException raw = reason == FailureReason.TIMEOUT
                ? new TimeoutError(RAW_ERROR) : new PlaywrightException(RAW_ERROR);
        var reader = reader();
        Locator locator = fill ? locator(1, null, raw) : locator(1, raw, null);

        var failure = assertThrows(BankScriptException.class, () -> {
            if (fill) {
                reader.fill(locator, SELECTOR, "synthetic-fixture-password");
            } else {
                reader.read(locator, SELECTOR, Function.identity());
            }
        });

        assertFailure(failure, reason);
    }

    private static Locator locator(int matches, PlaywrightException countFailure, PlaywrightException fillFailure) {
        return Locator.class.cast(Proxy.newProxyInstance(Locator.class.getClassLoader(), new Class<?>[]{Locator.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("count")) {
                        if (countFailure != null) {
                            throw countFailure;
                        }
                        return matches;
                    }
                    if (method.getName().equals("fill") && fillFailure != null) {
                        throw fillFailure;
                    }
                    throw new AssertionError("Unexpected locator operation");
                }));
    }

    private static V1PageReader reader() {
        Duration timeout = Duration.ofSeconds(1);
        var config = new BankScriptConfig(URI.create("http://127.0.0.1:8081"), "synthetic-fixture-user",
                "synthetic-fixture-password", timeout, timeout, timeout);
        return new V1PageReader(BankOperation.LOGIN, "/login", config, PlaywrightSnapshotCapture.DISABLED, null, null);
    }

    private static void assertFailure(BankScriptException failure, FailureReason reason) {
        assertEquals(BankOperation.LOGIN, failure.operation());
        assertEquals(reason, failure.failureReason());
        assertEquals(SELECTOR, failure.selector());
        assertEquals("/login", failure.safePagePath());
        assertEquals("LOGIN failed (" + reason + ")", failure.getMessage());
        assertNull(failure.getCause());
    }
}
