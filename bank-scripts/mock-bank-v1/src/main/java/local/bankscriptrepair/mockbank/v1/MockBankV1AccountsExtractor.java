package local.bankscriptrepair.mockbank.v1;

import java.math.BigDecimal;
import java.net.URI;
import java.util.ArrayList;
import java.util.Currency;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.FailureReason;

import static local.bankscriptrepair.mockbank.v1.BankUrls.ACCOUNTS_PATH;

final class MockBankV1AccountsExtractor {
    private static final Pattern ACCOUNT_NUMBER = Pattern.compile("[0-9]+");
    private static final Pattern AMOUNT = Pattern.compile("-?(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+)\\.[0-9]{2}");
    private static final Pattern TRANSACTIONS_PATH = Pattern.compile("/accounts/([A-Za-z0-9_-]+)/transactions");
    private final PlaywrightSnapshotCapture capture;

    MockBankV1AccountsExtractor() {
        this(PlaywrightSnapshotCapture.DISABLED);
    }

    MockBankV1AccountsExtractor(PlaywrightSnapshotCapture capture) {
        this.capture = capture;
    }

    record AccountsPage(BigDecimal totalBalance, Currency currency, List<Account> accounts) {
        AccountsPage {
            accounts = List.copyOf(accounts);
        }
    }

    record Account(String accountId, String accountNumber, String accountType, BigDecimal balance,
                   Currency currency, URI transactionsUri) {
    }

    record TransactionLink(String accountId, URI uri) {
    }

    record Total(BigDecimal balance, Currency currency) {
    }

    AccountsPage extract(AuthenticatedSession session, BankScriptConfig config) throws BankScriptException {
        URI accountsUrl = config.baseUri().resolve(ACCOUNTS_PATH);
        Page page = session.page();
        var reader = new V1PageReader(BankOperation.GET_ACCOUNTS, ACCOUNTS_PATH, config, capture, page, PageRole.ACCOUNTS);
        var guard = session.navigationGuard();
        long previousGeneration = capture.generation(page);
        try {
            reader.navigate(page, accountsUrl, guard);
            AccountsPage result;
            try {
                result = readAccounts(page, accountsUrl, reader);
            } finally {
                reader.verifyNavigation(guard);
            }
            observe(page, previousGeneration, accountsUrl, Outcome.SUCCESS);
            return result;
        } catch (BankScriptException | RuntimeException failure) {
            observe(page, previousGeneration, accountsUrl, Outcome.FAILURE);
            throw failure;
        }
    }

    private void observe(Page page, long previousGeneration, URI accountsUrl, Outcome outcome) {
        PlaywrightSnapshotCapture.complete(capture.stage(page, previousGeneration, accountsUrl, BankOperation.GET_ACCOUNTS,
                PageRole.ACCOUNTS, outcome), outcome);
    }

    private static AccountsPage readAccounts(Page page, URI accountsUrl, V1PageReader reader)
            throws BankScriptException {
        Locator accountList = page.locator(V1Selectors.ACCOUNTS_LIST);
        List<Locator> rows = reader.read(accountList, V1Selectors.ACCOUNTS_LIST,
                list -> list.locator(V1Selectors.ACCOUNT_LIST_ROW).all());
        int rowCount = reader.read(accountList, V1Selectors.ACCOUNTS_LIST,
                list -> list.locator(V1Selectors.ACCOUNTS_LIST_CHILD).count());
        if (rows.size() != rowCount || (rows.isEmpty() && !reader.read(accountList, V1Selectors.ACCOUNTS_LIST,
                list -> "true".equals(list.getAttribute("data-empty-portfolio",
                        new Locator.GetAttributeOptions().setTimeout(reader.selectorTimeout())))))) {
            throw reader.failure(FailureReason.SELECTOR_MISMATCH, V1Selectors.ACCOUNT_ITEM);
        }
        List<Account> accounts = new ArrayList<>(rows.size());
        Set<String> accountIds = new HashSet<>();
        BigDecimal balanceSum = BigDecimal.ZERO;
        for (Locator row : rows) {
            Account account = extractAccount(reader, row, accountsUrl);
            if (!accountIds.add(account.accountId())) {
                throw reader.failure(FailureReason.INVALID_DATA, V1Selectors.TRANSACTIONS_LINK);
            }
            accounts.add(account);
            balanceSum = balanceSum.add(account.balance());
        }
        Total total = reader.read(page.locator(V1Selectors.TOTAL_BALANCE), V1Selectors.TOTAL_BALANCE,
                locator -> parseTotal(reader.text(locator)));
        if (accounts.stream().anyMatch(account -> !account.currency().equals(total.currency()))) {
            throw reader.failure(FailureReason.INVALID_DATA, V1Selectors.ACCOUNT_CURRENCY);
        }
        if (total.balance().compareTo(balanceSum) != 0) {
            throw reader.failure(FailureReason.INVALID_DATA, V1Selectors.TOTAL_BALANCE);
        }
        return new AccountsPage(total.balance(), total.currency(), accounts);
    }

    private static Account extractAccount(V1PageReader reader, Locator row, URI accountsUrl)
            throws BankScriptException {
        String number = reader.read(row.locator(V1Selectors.ACCOUNT_NUMBER), V1Selectors.ACCOUNT_NUMBER,
                locator -> reader.text(locator));
        if (!ACCOUNT_NUMBER.matcher(number).matches()) {
            throw reader.failure(FailureReason.INVALID_DATA, V1Selectors.ACCOUNT_NUMBER);
        }
        String type = reader.read(row.locator(V1Selectors.ACCOUNT_TYPE), V1Selectors.ACCOUNT_TYPE,
                locator -> reader.text(locator));
        BigDecimal balance = reader.read(row.locator(V1Selectors.ACCOUNT_BALANCE), V1Selectors.ACCOUNT_BALANCE,
                locator -> parseAmount(reader.text(locator)));
        Currency currency = reader.read(row.locator(V1Selectors.ACCOUNT_CURRENCY), V1Selectors.ACCOUNT_CURRENCY,
                locator -> Currency.getInstance(reader.text(locator)));
        TransactionLink link = reader.read(row.locator(V1Selectors.TRANSACTIONS_LINK), V1Selectors.TRANSACTIONS_LINK,
                locator -> parseTransactionLink(
                        locator.getAttribute("href", new Locator.GetAttributeOptions().setTimeout(reader.selectorTimeout())), accountsUrl));
        return new Account(link.accountId(), number, type, balance, currency, link.uri());
    }

    static BigDecimal parseAmount(String value) {
        if (!AMOUNT.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid account amount");
        }
        return new BigDecimal(value.replace(",", ""));
    }

    static Total parseTotal(String value) {
        String[] fields = value.split("\\s+");
        if (fields.length != 2) {
            throw new IllegalArgumentException("Invalid total balance");
        }
        return new Total(parseAmount(fields[0]), Currency.getInstance(fields[1]));
    }

    static TransactionLink parseTransactionLink(String href, URI accountsUrl) {
        if (href == null || href.isBlank()) {
            throw new IllegalArgumentException("Missing transactions link");
        }
        URI target;
        try {
            target = accountsUrl.resolve(href);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Invalid transactions link");
        }
        if (!BankUrls.isBankUrl(target, accountsUrl)) {
            throw new IllegalArgumentException("Invalid transactions link origin");
        }
        var path = TRANSACTIONS_PATH.matcher(target.getRawPath());
        if (!path.matches()) {
            throw new IllegalArgumentException("Invalid transactions link path");
        }
        return new TransactionLink(path.group(1), target);
    }

}
