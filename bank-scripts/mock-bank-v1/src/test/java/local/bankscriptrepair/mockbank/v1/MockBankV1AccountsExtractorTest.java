package local.bankscriptrepair.mockbank.v1;

import java.math.BigDecimal;
import java.net.URI;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MockBankV1AccountsExtractorTest {
    private static final URI ACCOUNTS_URL = URI.create("http://localhost:8081/accounts");

    @ParameterizedTest
    @CsvSource({"'8,450.50', 8450.50", "'-24,500.00', -24500.00", "0.00, 0.00", "1000.10, 1000.10"})
    void parsesAmountsWithExactScale(String displayed, String expected) {
        assertEquals(new BigDecimal(expected), MockBankV1AccountsExtractor.parseAmount(displayed));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "1,00.00", "1,000", "1.0", "1.000", "1.00e2", "$1.00", "1.00 USD"})
    void rejectsMalformedAmounts(String value) {
        assertThrows(IllegalArgumentException.class, () -> MockBankV1AccountsExtractor.parseAmount(value));
    }

    @Test
    void parsesDisplayedTotalAndCurrency() {
        var expected = new MockBankV1AccountsExtractor.Total(new BigDecimal("32950.50"), Currency.getInstance("USD"));
        assertEquals(expected, MockBankV1AccountsExtractor.parseTotal("32,950.50 USD"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"32,950.50", "32,950.50 INVALID", "32,950.50 USD extra"})
    void rejectsMalformedTotals(String value) {
        assertThrows(IllegalArgumentException.class, () -> MockBankV1AccountsExtractor.parseTotal(value));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/accounts/acc-001/transactions", "http://localhost:8081/accounts/acc-001/transactions"})
    void extractsAccountIdAndResolvesLinksOnTheBankOrigin(String href) {
        var expected = new MockBankV1AccountsExtractor.TransactionLink(
                "acc-001", ACCOUNTS_URL.resolve("/accounts/acc-001/transactions"));
        assertEquals(expected, MockBankV1AccountsExtractor.parseTransactionLink(href, ACCOUNTS_URL));
    }

    @Test
    void acceptsEquivalentDefaultPortOnTheBankOrigin() {
        URI bank = URI.create("https://localhost/accounts");
        URI target = URI.create("https://localhost:443/accounts/acc-001/transactions");
        assertEquals(target, MockBankV1AccountsExtractor.parseTransactionLink(target.toString(), bank).uri());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "https://localhost:8081/accounts/acc-001/transactions",
            "http://localhost:8082/accounts/acc-001/transactions", "//example.invalid/accounts/acc-001/transactions",
            "http://user@localhost:8081/accounts/acc-001/transactions", "/accounts/acc-001/transactions?query=value",
            "/accounts/acc-001/transactions#fragment", "/accounts/acc%2F001/transactions", "/accounts/../transactions",
            "/accounts/[invalid]/transactions", "/accounts/acc-001", "javascript:void(0)"})
    void rejectsUnsafeOrMalformedLinks(String href) {
        assertThrows(IllegalArgumentException.class,
                () -> MockBankV1AccountsExtractor.parseTransactionLink(href, ACCOUNTS_URL));
    }

    @Test
    void accountsPageMakesADefensiveCopyOfItsAccounts() {
        Currency usd = Currency.getInstance("USD");
        var account = new MockBankV1AccountsExtractor.Account("acc-001", "10000001", "Checking",
                new BigDecimal("8450.50"), usd, ACCOUNTS_URL.resolve("/accounts/acc-001/transactions"));
        var accounts = new ArrayList<>(List.of(account));
        var page = new MockBankV1AccountsExtractor.AccountsPage(account.balance(), usd, accounts);

        accounts.clear();

        assertEquals(List.of(account), page.accounts());
        assertThrows(UnsupportedOperationException.class, page.accounts()::clear);
    }
}
