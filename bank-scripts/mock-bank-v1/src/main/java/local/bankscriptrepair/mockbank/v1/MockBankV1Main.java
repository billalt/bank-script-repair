package local.bankscriptrepair.mockbank.v1;

import java.io.PrintStream;
import java.net.URI;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Currency;
import java.util.Map;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonSerializer;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankScript;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.FailureReason;

public final class MockBankV1Main {
    private static final Gson JSON = new GsonBuilder()
            .serializeNulls()
            .registerTypeAdapter(LocalDate.class, (JsonSerializer<LocalDate>)
                    (date, type, context) -> new JsonPrimitive(date.toString()))
            .registerTypeAdapter(Currency.class, (JsonSerializer<Currency>)
                    (currency, type, context) -> new JsonPrimitive(currency.getCurrencyCode()))
            .create();

    private MockBankV1Main() {
    }

    public static void main(String[] args) {
        int status = run(System.getenv(), new MockBankV1Script(), System.out, System.err);
        if (status != 0) {
            System.exit(status);
        }
    }

    static int run(Map<String, String> environment, BankScript script, PrintStream output, PrintStream errors) {
        BankScriptConfig config;
        try {
            config = new BankScriptConfig(
                    URI.create(required(environment, "MOCK_BANK_BASE_URL")),
                    required(environment, "MOCK_BANK_USERNAME"),
                    required(environment, "MOCK_BANK_PASSWORD"),
                    timeout(environment, "MOCK_BANK_LAUNCH_TIMEOUT_MS", 30_000),
                    timeout(environment, "MOCK_BANK_NAVIGATION_TIMEOUT_MS", 10_000),
                    timeout(environment, "MOCK_BANK_SELECTOR_TIMEOUT_MS", 3_000));
        } catch (IllegalArgumentException error) {
            errors.println(JSON.toJson(new RunnerError("INVALID_CONFIGURATION",
                    "Set MOCK_BANK_BASE_URL, MOCK_BANK_USERNAME and MOCK_BANK_PASSWORD. "
                    + "Timeouts must be whole milliseconds between 1 and 120000.")));
            return 2;
        }

        try {
            output.println(JSON.toJson(script.run(config)));
            return 0;
        } catch (BankScriptException error) {
            var diagnostic = JSON.toJsonTree(new ScriptError(error.bankId(), error.scriptVersion(), error.operation(),
                    error.selector(), error.failureReason(), error.safePagePath())).getAsJsonObject();
            var cleanupFailures = error.cleanupFailures();
            if (!cleanupFailures.isEmpty()) {
                diagnostic.add("cleanupFailures", JSON.toJsonTree(cleanupFailures));
            }
            errors.println(JSON.toJson(diagnostic));
        } catch (RuntimeException error) {
            errors.println(JSON.toJson(new RunnerError("UNEXPECTED_ERROR", "Mock Bank script execution failed.")));
        }
        return 1;
    }

    private static String required(Map<String, String> environment, String name) {
        String value = environment.get(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException();
        }
        return value;
    }

    private static Duration timeout(Map<String, String> environment, String name, long defaultMillis) {
        String value = environment.get(name);
        return Duration.ofMillis(value == null ? defaultMillis : Long.parseLong(value));
    }

    private record ScriptError(String bankId, String scriptVersion, BankOperation operation, String selector,
                               FailureReason failureReason, String safePagePath) {
    }

    private record RunnerError(String error, String message) {
    }
}
