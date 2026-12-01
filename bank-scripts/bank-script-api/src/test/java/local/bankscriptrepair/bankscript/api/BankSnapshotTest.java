package local.bankscriptrepair.bankscript.api;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Currency;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BankSnapshotTest {
    private static final Currency USD = Currency.getInstance("USD");
    private static final BigDecimal BALANCE = new BigDecimal("8450.50");
    private static final BigDecimal AMOUNT = new BigDecimal("-150.50");
    private static final LocalDate DATE = LocalDate.of(2026, 11, 29);

    @Test
    void copiesAccountAndTransactionListsAndPreservesValues() {
        var transaction = new Transaction("TX-002", "acc-001", DATE, "Supermarket", AMOUNT, USD,
                TransactionType.DEBIT);
        var transactions = new ArrayList<>(List.of(transaction));
        var account = accountWith(transactions);
        var accounts = new ArrayList<>(List.of(account));
        var snapshot = new BankSnapshot(BALANCE, USD, accounts);

        transactions.clear();
        accounts.clear();

        assertEquals(List.of(account), snapshot.accounts());
        assertEquals(List.of(transaction), account.transactions());
        assertEquals("00100001", account.accountNumber());
        assertEquals(BALANCE, snapshot.totalBalance());
        assertEquals(USD, snapshot.currency());
        assertEquals(DATE, transaction.date());
        assertEquals(AMOUNT, transaction.amount());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.accounts().clear());
        assertThrows(UnsupportedOperationException.class, () -> account.transactions().clear());
    }

    @Test
    void validatesBankAndAccountFields() {
        assertAll(
                () -> assertThrows(NullPointerException.class, () -> new BankSnapshot(null, USD, List.of())),
                () -> assertThrows(NullPointerException.class, () -> new BankSnapshot(BALANCE, null, List.of())),
                () -> assertThrows(NullPointerException.class, () -> new BankSnapshot(BALANCE, USD, null)),
                () -> assertThrows(NullPointerException.class,
                        () -> new BankSnapshot(BALANCE, USD, Collections.singletonList(null))),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> new AccountSnapshot("", "00100001", "Checking", BALANCE, USD, List.of())),
                () -> assertThrows(NullPointerException.class,
                        () -> new AccountSnapshot("acc-001", null, "Checking", BALANCE, USD, List.of())),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> new AccountSnapshot("acc-001", "00100001", "  ", BALANCE, USD, List.of())),
                () -> assertThrows(NullPointerException.class, () -> accountWith(null)),
                () -> assertThrows(NullPointerException.class, () -> accountWith(Collections.singletonList(null))));
    }

    @Test
    void validatesTransactionFields() {
        assertAll(
                () -> assertThrows(IllegalArgumentException.class, () ->
                        new Transaction(" ", "acc-001", DATE, "Supermarket", AMOUNT, USD, TransactionType.DEBIT)),
                () -> assertThrows(NullPointerException.class, () ->
                        new Transaction("TX-002", null, DATE, "Supermarket", AMOUNT, USD, TransactionType.DEBIT)),
                () -> assertThrows(NullPointerException.class, () ->
                        new Transaction("TX-002", "acc-001", null, "Supermarket", AMOUNT, USD, TransactionType.DEBIT)),
                () -> assertThrows(IllegalArgumentException.class, () ->
                        new Transaction("TX-002", "acc-001", DATE, "  ", AMOUNT, USD, TransactionType.DEBIT)),
                () -> assertThrows(NullPointerException.class, () ->
                        new Transaction("TX-002", "acc-001", DATE, "Supermarket", null, USD, TransactionType.DEBIT)),
                () -> assertThrows(NullPointerException.class, () ->
                        new Transaction("TX-002", "acc-001", DATE, "Supermarket", AMOUNT, null, TransactionType.DEBIT)),
                () -> assertThrows(NullPointerException.class, () ->
                        new Transaction("TX-002", "acc-001", DATE, "Supermarket", AMOUNT, USD, null)));
    }

    private static AccountSnapshot accountWith(List<Transaction> transactions) {
        return new AccountSnapshot("acc-001", "00100001", "Checking", BALANCE, USD, transactions);
    }
}
