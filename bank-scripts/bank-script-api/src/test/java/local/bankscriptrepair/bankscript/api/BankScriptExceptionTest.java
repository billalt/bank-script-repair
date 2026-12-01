package local.bankscriptrepair.bankscript.api;

import java.io.PrintWriter;
import java.io.StringWriter;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BankScriptExceptionTest {
    @Test
    void exposesStructuredFailureDetails() {
        var error = new BankScriptException("mock-bank", "v1", BankOperation.EXTRACT_TRANSACTIONS,
                "#transactionsTable", FailureReason.SELECTOR_MISMATCH, "/accounts/acc-001/transactions");

        assertEquals("mock-bank", error.bankId());
        assertEquals("v1", error.scriptVersion());
        assertEquals(BankOperation.EXTRACT_TRANSACTIONS, error.operation());
        assertEquals("#transactionsTable", error.selector());
        assertEquals(FailureReason.SELECTOR_MISMATCH, error.failureReason());
        assertEquals("/accounts/acc-001/transactions", error.safePagePath());
        assertEquals("EXTRACT_TRANSACTIONS failed (SELECTOR_MISMATCH)", error.getMessage());
    }

    @Test
    void allowsMissingContextAndOmitsRawFailureDetails() {
        var error = new BankScriptException("mock-bank", "v1", BankOperation.START_BROWSER,
                null, FailureReason.BROWSER_START_FAILED, null);
        var unsafe = new IllegalStateException("synthetic-password-marker");
        error.addSuppressed(unsafe);

        assertNull(error.selector());
        assertNull(error.safePagePath());
        assertNull(error.getCause());
        assertThrows(IllegalStateException.class, () -> error.initCause(unsafe));
        var output = new StringWriter();
        error.printStackTrace(new PrintWriter(output));
        assertFalse(output.toString().contains("synthetic-password-marker"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "login", "/login?password=synthetic", "/login#synthetic", "/login%3Fpassword=synthetic",
        "https://demo:synthetic@example.test/login", "//example.test/login", "/accounts/../login",
        "/../login", "/accounts//transactions", "/login\nsynthetic"
    })
    void rejectsUnsafePathsWithoutEchoingThem(String unsafePath) {
        var error = assertThrows(IllegalArgumentException.class,
                () -> new BankScriptException("mock-bank", "v1", BankOperation.LOGIN, null,
                        FailureReason.NAVIGATION_FAILED, unsafePath));
        assertFalse(error.toString().contains(unsafePath));
    }

    @Test
    void requiresBankIdVersionOperationAndReason() {
        assertThrows(IllegalArgumentException.class,
                () -> new BankScriptException(" ", "v1", BankOperation.LOGIN, null, FailureReason.TIMEOUT, "/login"));
        assertThrows(IllegalArgumentException.class,
                () -> new BankScriptException("mock-bank", " ", BankOperation.LOGIN, null, FailureReason.TIMEOUT, "/login"));
        assertThrows(NullPointerException.class,
                () -> new BankScriptException("mock-bank", "v1", null, null, FailureReason.TIMEOUT, "/login"));
        assertThrows(NullPointerException.class,
                () -> new BankScriptException("mock-bank", "v1", BankOperation.LOGIN, null, null, "/login"));
    }
}
