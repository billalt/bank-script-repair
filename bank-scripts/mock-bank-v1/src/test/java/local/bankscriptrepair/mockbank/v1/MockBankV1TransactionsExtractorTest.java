package local.bankscriptrepair.mockbank.v1;

import java.math.BigDecimal;
import java.net.URI;
import java.util.Currency;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.FailureReason;
import local.bankscriptrepair.bankscript.api.TransactionType;
import local.bankscriptrepair.mockbank.v1.MockBankV1AccountsExtractor.Account;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MockBankV1TransactionsExtractorTest {
    private static final URI BANK = URI.create("http://localhost:8081");

    @ParameterizedTest
    @CsvSource({"'-1,234.50', DEBIT, -1234.50", "'1,234.50', CREDIT, 1234.50"})
    void parsesSignedAmountsWithExactScale(String value, TransactionType type, String expected) {
        assertEquals(new BigDecimal(expected), MockBankV1TransactionsExtractor.parseAmount(value, type));
    }

    @ParameterizedTest
    @CsvSource({"1.00, DEBIT", "-1.00, CREDIT", "0.00, DEBIT", "0.00, CREDIT", "'1,00.00', CREDIT", "1e2, CREDIT"})
    void rejectsInvalidAmounts(String value, TransactionType type) {
        assertThrows(IllegalArgumentException.class, () -> MockBankV1TransactionsExtractor.parseAmount(value, type));
    }

    @Test
    void keepsValidatedDestinationForTheAccount() throws Exception {
        URI destination = BANK.resolve("/accounts/acc-001/transactions");
        assertEquals(destination, MockBankV1TransactionsExtractor.validateDestination(account(destination), BANK));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://localhost:8082/accounts/acc-001/transactions",
            "https://localhost:8081/accounts/acc-001/transactions",
            "http://other.invalid:8081/accounts/acc-001/transactions",
            "http://localhost:8081/accounts/acc-002/transactions",
            "http://localhost:8081/accounts/acc-001/transactions?secret=fixture",
            "/accounts/acc-001/transactions"})
    void rejectsInvalidDestinationsWithoutIncludingTheLinkInDiagnostics(String link) {
        BankScriptException failure = assertThrows(BankScriptException.class,
                () -> MockBankV1TransactionsExtractor.validateDestination(account(URI.create(link)), BANK));

        assertEquals(BankOperation.GET_TRANSACTIONS, failure.operation());
        assertEquals(FailureReason.INVALID_DATA, failure.failureReason());
        assertEquals(".transactions-link", failure.selector());
        assertEquals("/accounts", failure.safePagePath());
        assertNull(failure.getCause());
    }

    private static Account account(URI link) {
        return new Account("acc-001", "10000001", "Checking", BigDecimal.TEN, Currency.getInstance("USD"), link);
    }
}
