package local.bankscriptrepair.mockbank.v1;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Currency;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.microsoft.playwright.PlaywrightException;
import local.bankscriptrepair.bankscript.api.AccountSnapshot;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.BankScriptException.CleanupResource;
import local.bankscriptrepair.bankscript.api.BankSnapshot;
import local.bankscriptrepair.bankscript.api.FailureReason;
import local.bankscriptrepair.bankscript.api.Transaction;
import local.bankscriptrepair.bankscript.api.TransactionType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class MockBankV1MainTest {
    private static final Map<String, String> ENV = Map.of(
            "MOCK_BANK_BASE_URL", "http://127.0.0.1:8081",
            "MOCK_BANK_USERNAME", "fixture-user",
            "MOCK_BANK_PASSWORD", "fixture-password");

    private final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errors = new ByteArrayOutputStream();
    private final PrintStream stdout = new PrintStream(output, true, StandardCharsets.UTF_8);
    private final PrintStream stderr = new PrintStream(errors, true, StandardCharsets.UTF_8);

    @Test
    void writesTypedJsonSnapshotAndUsesDefaultTimeouts() {
        Currency usd = Currency.getInstance("USD");
        String description = "Example \"description\"\nSecond line";
        var transaction = new Transaction("T1", "A1", LocalDate.of(2026, 11, 30),
                description, new BigDecimal("-2.50"), usd, TransactionType.DEBIT);
        var account = new AccountSnapshot("A1", "000001", "Checking", new BigDecimal("10.00"), usd,
                List.of(transaction));
        var snapshot = new BankSnapshot(new BigDecimal("10.00"), usd, List.of(account));

        int status = MockBankV1Main.run(ENV, config -> {
            assertEquals(URI.create(ENV.get("MOCK_BANK_BASE_URL")), config.baseUri());
            assertEquals(ENV.get("MOCK_BANK_USERNAME"), config.username());
            assertEquals(ENV.get("MOCK_BANK_PASSWORD"), config.password());
            assertEquals(Duration.ofSeconds(30), config.launchTimeout());
            assertEquals(Duration.ofSeconds(10), config.navigationTimeout());
            assertEquals(Duration.ofSeconds(3), config.selectorTimeout());
            return snapshot;
        }, stdout, stderr);

        assertEquals(0, status);
        assertEquals("", stderr());
        JsonObject json = json(stdout());
        assertEquals(new BigDecimal("10.00"), json.get("totalBalance").getAsBigDecimal());
        assertEquals("USD", json.get("currency").getAsString());
        var resultAccount = json.getAsJsonArray("accounts").get(0).getAsJsonObject();
        assertEquals("000001", resultAccount.get("accountNumber").getAsString());
        var resultTransaction = resultAccount.getAsJsonArray("transactions").get(0).getAsJsonObject();
        assertEquals(new BigDecimal("-2.50"), resultTransaction.get("amount").getAsBigDecimal());
        assertEquals("2026-11-30", resultTransaction.get("date").getAsString());
        assertEquals(description, resultTransaction.get("description").getAsString());
        assertEquals("DEBIT", resultTransaction.get("type").getAsString());
        assertFalse(stdout().contains(ENV.get("MOCK_BANK_USERNAME")));
        assertFalse(stdout().contains(ENV.get("MOCK_BANK_PASSWORD")));
    }

    @Test
    void readsTimeoutOverrides() {
        var environment = new HashMap<>(ENV);
        environment.put("MOCK_BANK_LAUNCH_TIMEOUT_MS", "1");
        environment.put("MOCK_BANK_NAVIGATION_TIMEOUT_MS", "120000");
        environment.put("MOCK_BANK_SELECTOR_TIMEOUT_MS", "250");

        assertEquals(0, MockBankV1Main.run(environment, config -> {
            assertEquals(Duration.ofMillis(1), config.launchTimeout());
            assertEquals(Duration.ofMinutes(2), config.navigationTimeout());
            assertEquals(Duration.ofMillis(250), config.selectorTimeout());
            return new BankSnapshot(BigDecimal.ZERO, Currency.getInstance("USD"), List.of());
        }, stdout, stderr));
    }

    @ParameterizedTest
    @ValueSource(strings = {"MOCK_BANK_BASE_URL", "MOCK_BANK_USERNAME", "MOCK_BANK_PASSWORD"})
    void rejectsMissingRequiredSettings(String name) {
        var environment = new HashMap<>(ENV);
        environment.remove(name);

        assertInvalidConfig(environment);
    }

    @ParameterizedTest
    @CsvSource({
            "MOCK_BANK_BASE_URL, 'http://hidden:fixture-password@localhost:8081'",
            "MOCK_BANK_LAUNCH_TIMEOUT_MS, 0",
            "MOCK_BANK_NAVIGATION_TIMEOUT_MS, 120001",
            "MOCK_BANK_SELECTOR_TIMEOUT_MS, fixture-password"
    })
    void rejectsInvalidSettingsWithoutPrintingValues(String name, String value) {
        var environment = new HashMap<>(ENV);
        environment.put(name, value);

        assertInvalidConfig(environment);
        assertFalse(stderr().contains("fixture-password"));
    }

    @Test
    void writesOnlyStructuredFieldsOnScriptFailure() {
        var failure = new BankScriptException("mock-bank", "v1", BankOperation.GET_TRANSACTIONS,
                null, FailureReason.NAVIGATION_FAILED, "/accounts/acc-001/transactions");

        int status = MockBankV1Main.run(ENV, config -> {
            throw failure;
        }, stdout, stderr);

        assertEquals(1, status);
        assertEquals("", stdout());
        JsonObject json = json(stderr());
        assertEquals("mock-bank", json.get("bankId").getAsString());
        assertEquals("v1", json.get("scriptVersion").getAsString());
        assertEquals("GET_TRANSACTIONS", json.get("operation").getAsString());
        assertEquals("NAVIGATION_FAILED", json.get("failureReason").getAsString());
        assertEquals("/accounts/acc-001/transactions", json.get("safePagePath").getAsString());
        assertTrue(json.get("selector").isJsonNull());
        assertFalse(json.has("cleanupFailures"));
    }

    @ParameterizedTest
    @CsvSource({"CLEANUP, CLEANUP_FAILED", "GET_ACCOUNTS, SELECTOR_MISMATCH"})
    void reportsOnlySafeCleanupDetails(BankOperation operation, FailureReason reason) {
        int status = MockBankV1Main.run(ENV, config -> {
            var cleanup = new BrowserCleanup();
            cleanup.attempt(CleanupResource.BROWSER, () -> {
                throw new PlaywrightException("raw-driver-output " + config.password() + " mock_bank_session");
            });
            if (operation == BankOperation.CLEANUP) {
                cleanup.finish(null);
                fail("Cleanup failure must prevent a successful snapshot");
            }
            var primary = new BankScriptException("mock-bank", "v1", operation, "#accountsList", reason, "/accounts");
            cleanup.finish(primary);
            throw primary;
        }, stdout, stderr);

        assertEquals(1, status);
        assertEquals("", stdout());
        var json = json(stderr());
        assertEquals(operation.name(), json.get("operation").getAsString());
        assertEquals(reason.name(), json.get("failureReason").getAsString());
        assertEquals("[\"BROWSER\"]", json.getAsJsonArray("cleanupFailures").toString());
        assertFalse(stderr().contains("raw-driver-output"));
        assertFalse(stderr().contains(ENV.get("MOCK_BANK_PASSWORD")));
        assertFalse(stderr().contains("mock_bank_session"));
    }

    @Test
    void omitsRawPlaywrightErrorsAndTheirValues() {
        int status = MockBankV1Main.run(ENV, config -> {
            throw new PlaywrightException("raw-driver-output fixture-password mock_bank_session");
        }, stdout, stderr);

        assertEquals(1, status);
        assertEquals("", stdout());
        assertEquals("UNEXPECTED_ERROR", json(stderr()).get("error").getAsString());
        assertFalse(stderr().contains("raw-driver-output"));
        assertFalse(stderr().contains("fixture-password"));
        assertFalse(stderr().contains("mock_bank_session"));
    }

    private void assertInvalidConfig(Map<String, String> environment) {
        int status = MockBankV1Main.run(environment, config -> fail("Invalid configuration ran the script"),
                stdout, stderr);
        assertEquals(2, status);
        assertEquals("", stdout());
        assertEquals("INVALID_CONFIGURATION", json(stderr()).get("error").getAsString());
    }

    private static JsonObject json(String text) {
        return JsonParser.parseString(text).getAsJsonObject();
    }

    private String stdout() {
        return output.toString(StandardCharsets.UTF_8);
    }

    private String stderr() {
        return errors.toString(StandardCharsets.UTF_8);
    }
}
