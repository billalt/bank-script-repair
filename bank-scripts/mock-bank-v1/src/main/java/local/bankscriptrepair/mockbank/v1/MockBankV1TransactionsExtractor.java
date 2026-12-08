package local.bankscriptrepair.mockbank.v1;

import java.math.BigDecimal;
import java.net.URI;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Currency;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.TimeoutError;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.BankScriptException.CleanupResource;
import local.bankscriptrepair.bankscript.api.FailureReason;
import local.bankscriptrepair.bankscript.api.Transaction;
import local.bankscriptrepair.bankscript.api.TransactionType;
import local.bankscriptrepair.mockbank.v1.MockBankV1AccountsExtractor.Account;

import static local.bankscriptrepair.mockbank.v1.BankUrls.ACCOUNTS_PATH;

final class MockBankV1TransactionsExtractor {
    private final PlaywrightSnapshotCapture capture;

    MockBankV1TransactionsExtractor() {
        this(PlaywrightSnapshotCapture.DISABLED);
    }

    MockBankV1TransactionsExtractor(PlaywrightSnapshotCapture capture) {
        this.capture = capture;
    }

    List<Transaction> extract(AuthenticatedSession session, BankScriptConfig config, Account account)
            throws BankScriptException {
        URI destination = validateDestination(account, config.baseUri());
        Page page = openPage(session, destination);
        var reader = new V1PageReader(BankOperation.GET_TRANSACTIONS, destination.getRawPath(), config,
                capture, page, PageRole.TRANSACTIONS);
        capture.track(page);
        var cleanup = new BrowserCleanup();
        Throwable primary = null;
        try {
            var result = extract(page, config, account, destination, reader, cleanup);
            observe(page, destination, Outcome.SUCCESS);
            return result;
        } catch (BankScriptException | RuntimeException | Error failure) {
            primary = failure;
            if (!(failure instanceof Error)) observe(page, destination, Outcome.FAILURE);
            throw failure;
        } finally {
            capture.forget(page);
            // The session still owns the page if this close fails.
            cleanup.attempt(CleanupResource.PAGE, page::close);
            cleanup.finish(primary);
        }
    }

    private void observe(Page page, URI destination, Outcome outcome) {
        PlaywrightSnapshotCapture.complete(capture.stage(page, 0, destination, BankOperation.GET_TRANSACTIONS,
                PageRole.TRANSACTIONS, outcome), outcome);
    }

    private static Page openPage(AuthenticatedSession session, URI destination) throws BankScriptException {
        try {
            return session.context().newPage();
        } catch (TimeoutError error) {
            throw new BankScriptException("mock-bank", "v1", BankOperation.GET_TRANSACTIONS, null,
                    FailureReason.TIMEOUT, destination.getRawPath());
        } catch (PlaywrightException error) {
            throw new BankScriptException("mock-bank", "v1", BankOperation.GET_TRANSACTIONS, null,
                    FailureReason.NAVIGATION_FAILED, destination.getRawPath());
        }
    }

    private static List<Transaction> extract(Page page, BankScriptConfig config, Account account, URI destination,
                                             V1PageReader reader, BrowserCleanup cleanup) throws BankScriptException {
        try {
            var guard = new V1NavigationGuard(page, config.navigationTimeout().toMillis(), cleanup);
            try {
                reader.navigate(page, destination, guard);
                List<Transaction> transactions = readTransactions(page, reader, account);
                if (guard.blocked() || !BankUrls.matchesUrl(page.url(), destination)) {
                    throw reader.failure(FailureReason.NAVIGATION_FAILED, null);
                }
                return transactions;
            } catch (BankScriptException error) {
                if (guard.blocked()) {
                    throw reader.failure(FailureReason.NAVIGATION_FAILED, null);
                }
                throw error;
            }
        } catch (TimeoutError error) {
            throw reader.failure(FailureReason.TIMEOUT, null);
        } catch (PlaywrightException error) {
            throw reader.failure(FailureReason.NAVIGATION_FAILED, null);
        }
    }

    private static List<Transaction> readTransactions(Page page, V1PageReader reader, Account account)
            throws BankScriptException {
        // Check the V1 table first so layout V2 fails at #transactionsTable.
        Locator table = reader.read(page.locator(V1Selectors.TRANSACTIONS_TABLE_ELEMENT),
                V1Selectors.TRANSACTIONS_TABLE, locator -> locator);
        Locator body = table.locator(V1Selectors.TRANSACTIONS_BODY);
        List<Locator> rows = reader.read(body, V1Selectors.TRANSACTIONS_BODY,
                locator -> locator.locator(V1Selectors.TRANSACTION_BODY_ROW).all());
        int bodyChildren = reader.read(body, V1Selectors.TRANSACTIONS_BODY,
                locator -> locator.locator(V1Selectors.TRANSACTIONS_BODY_CHILD).count());
        int markedRows = reader.read(table, V1Selectors.TRANSACTIONS_TABLE,
                locator -> locator.locator(V1Selectors.TRANSACTION_ROW).count());
        boolean rowMismatch = rows.size() != bodyChildren || rows.size() != markedRows;
        String accountNumber;
        try {
            accountNumber = reader.read(page.locator(V1Selectors.TRANSACTIONS_ACCOUNT_NUMBER),
                    V1Selectors.TRANSACTIONS_ACCOUNT_NUMBER, reader::text);
        } catch (BankScriptException failure) {
            if (rowMismatch) throw reader.failure(FailureReason.SELECTOR_MISMATCH, V1Selectors.TRANSACTION_ROW);
            throw failure;
        }
        boolean expectedAccount = account.accountNumber().equals(accountNumber);
        if (rowMismatch) {
            throw reader.failure(FailureReason.SELECTOR_MISMATCH, V1Selectors.TRANSACTION_ROW,
                    expectedAccount ? "transactions.require-marked-rows" : null);
        }
        if (!expectedAccount) {
            throw reader.failure(FailureReason.INVALID_DATA, V1Selectors.TRANSACTIONS_ACCOUNT_NUMBER);
        }

        List<Transaction> transactions = new ArrayList<>(rows.size());
        Set<String> transactionIds = new HashSet<>();
        for (Locator row : rows) {
            Transaction transaction = extractTransaction(reader, row, account.accountId());
            if (!transactionIds.add(transaction.transactionId())) {
                throw reader.failure(FailureReason.INVALID_DATA, V1Selectors.TRANSACTION_ID);
            }
            transactions.add(transaction);
        }
        return List.copyOf(transactions);
    }

    static URI validateDestination(Account account, URI bank) throws BankScriptException {
        try {
            URI supplied = account.transactionsUri();
            var link = MockBankV1AccountsExtractor.parseTransactionLink(
                    supplied == null ? null : supplied.toString(), bank.resolve(ACCOUNTS_PATH));
            if (!link.uri().equals(supplied) || !link.accountId().equals(account.accountId())) {
                throw new IllegalArgumentException("Transactions link does not match account");
            }
            return link.uri();
        } catch (IllegalArgumentException error) {
            throw new BankScriptException("mock-bank", "v1", BankOperation.GET_TRANSACTIONS,
                    V1Selectors.TRANSACTIONS_LINK, FailureReason.INVALID_DATA, ACCOUNTS_PATH);
        }
    }

    private static Transaction extractTransaction(V1PageReader reader, Locator row, String accountId)
            throws BankScriptException {
        String id = reader.read(row.locator(V1Selectors.TRANSACTION_ID), V1Selectors.TRANSACTION_ID, reader::text);
        LocalDate date = reader.read(row.locator(V1Selectors.TRANSACTION_DATE), V1Selectors.TRANSACTION_DATE,
                cell -> LocalDate.parse(reader.text(cell)));
        String description = reader.read(row.locator(V1Selectors.TRANSACTION_DESCRIPTION),
                V1Selectors.TRANSACTION_DESCRIPTION, reader::text);
        TransactionType type = reader.read(row.locator(V1Selectors.TRANSACTION_TYPE), V1Selectors.TRANSACTION_TYPE,
                cell -> TransactionType.valueOf(reader.text(cell)));
        BigDecimal amount = reader.read(row.locator(V1Selectors.TRANSACTION_AMOUNT), V1Selectors.TRANSACTION_AMOUNT,
                cell -> parseAmount(reader.text(cell), type));
        Currency currency = reader.read(row.locator(V1Selectors.TRANSACTION_CURRENCY), V1Selectors.TRANSACTION_CURRENCY,
                cell -> Currency.getInstance(reader.text(cell)));
        return new Transaction(id, accountId, date, description, amount, currency, type);
    }

    static BigDecimal parseAmount(String value, TransactionType type) {
        BigDecimal amount = MockBankV1AccountsExtractor.parseAmount(value);
        if (type == TransactionType.DEBIT ? amount.signum() >= 0 : amount.signum() <= 0) {
            throw new IllegalArgumentException("Transaction amount sign does not match type");
        }
        return amount;
    }
}
