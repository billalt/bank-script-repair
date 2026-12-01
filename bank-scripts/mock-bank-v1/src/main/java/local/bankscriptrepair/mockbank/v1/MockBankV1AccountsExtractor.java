package local.bankscriptrepair.mockbank.v1;

import java.math.BigDecimal;
import java.net.URI;
import java.util.ArrayList;
import java.util.Currency;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.TimeoutError;
import com.microsoft.playwright.options.WaitUntilState;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.FailureReason;

import static local.bankscriptrepair.mockbank.v1.BankUrls.ACCOUNTS_PATH;

final class MockBankV1AccountsExtractor {
    private static final Pattern ACCOUNT_NUMBER = Pattern.compile("[0-9]+");
    private static final Pattern AMOUNT = Pattern.compile("-?(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+)\\.[0-9]{2}");
    private static final Pattern TRANSACTIONS_PATH = Pattern.compile("/accounts/([A-Za-z0-9_-]+)/transactions");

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
        navigate(page, accountsUrl, config.navigationTimeout().toMillis());

        double timeout = config.selectorTimeout().toMillis();
        List<Locator> rows = read(page.locator(V1Selectors.ACCOUNTS_LIST), V1Selectors.ACCOUNTS_LIST,
                list -> list.locator(V1Selectors.ACCOUNT_ITEM).all());
        if (rows.isEmpty()) {
            throw failure(FailureReason.SELECTOR_MISMATCH, V1Selectors.ACCOUNT_ITEM);
        }
        List<Account> accounts = new ArrayList<>(rows.size());
        Set<String> accountIds = new HashSet<>();
        for (Locator row : rows) {
            Account account = extractAccount(row, accountsUrl, timeout);
            if (!accountIds.add(account.accountId())) {
                throw failure(FailureReason.INVALID_DATA, V1Selectors.TRANSACTIONS_LINK);
            }
            accounts.add(account);
        }
        Total total = read(page.locator(V1Selectors.TOTAL_BALANCE), V1Selectors.TOTAL_BALANCE,
                locator -> parseTotal(text(locator, timeout)));
        return new AccountsPage(total.balance(), total.currency(), accounts);
    }

    private static void navigate(Page page, URI accountsUrl, long timeout) throws BankScriptException {
        try {
            Response response = page.navigate(accountsUrl.toString(), new Page.NavigateOptions()
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(timeout));
            if (response == null || response.status() != 200 || response.request().redirectedFrom() != null
                    || !BankUrls.matchesUrl(response.url(), accountsUrl) || !BankUrls.matchesUrl(page.url(), accountsUrl)) {
                throw failure(FailureReason.NAVIGATION_FAILED, null);
            }
        } catch (TimeoutError error) {
            throw failure(FailureReason.TIMEOUT, null);
        } catch (PlaywrightException error) {
            throw failure(FailureReason.NAVIGATION_FAILED, null);
        }
    }

    private static Account extractAccount(Locator row, URI accountsUrl, double timeout) throws BankScriptException {
        String number = read(row.locator(V1Selectors.ACCOUNT_NUMBER), V1Selectors.ACCOUNT_NUMBER,
                locator -> text(locator, timeout));
        if (!ACCOUNT_NUMBER.matcher(number).matches()) {
            throw failure(FailureReason.INVALID_DATA, V1Selectors.ACCOUNT_NUMBER);
        }
        String type = read(row.locator(V1Selectors.ACCOUNT_TYPE), V1Selectors.ACCOUNT_TYPE,
                locator -> text(locator, timeout));
        BigDecimal balance = read(row.locator(V1Selectors.ACCOUNT_BALANCE), V1Selectors.ACCOUNT_BALANCE,
                locator -> parseAmount(text(locator, timeout)));
        Currency currency = read(row.locator(V1Selectors.ACCOUNT_CURRENCY), V1Selectors.ACCOUNT_CURRENCY,
                locator -> Currency.getInstance(text(locator, timeout)));
        TransactionLink link = read(row.locator(V1Selectors.TRANSACTIONS_LINK), V1Selectors.TRANSACTIONS_LINK,
                locator -> parseTransactionLink(
                        locator.getAttribute("href", new Locator.GetAttributeOptions().setTimeout(timeout)), accountsUrl));
        return new Account(link.accountId(), number, type, balance, currency, link.uri());
    }

    private static <T> T read(Locator locator, String selector, Function<Locator, T> readValue)
            throws BankScriptException {
        try {
            if (locator.count() != 1) {
                throw failure(FailureReason.SELECTOR_MISMATCH, selector);
            }
            return readValue.apply(locator);
        } catch (TimeoutError error) {
            throw failure(FailureReason.TIMEOUT, selector);
        } catch (PlaywrightException error) {
            throw failure(FailureReason.SELECTOR_MISMATCH, selector);
        } catch (IllegalArgumentException error) {
            throw failure(FailureReason.INVALID_DATA, selector);
        }
    }

    private static String text(Locator locator, double timeout) {
        String value = locator.innerText(new Locator.InnerTextOptions().setTimeout(timeout)).strip();
        if (value.isEmpty()) {
            throw new IllegalArgumentException("Missing account field");
        }
        return value;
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

    private static BankScriptException failure(FailureReason reason, String selector) {
        return new BankScriptException("mock-bank", "v1", BankOperation.GET_ACCOUNTS, selector, reason, ACCOUNTS_PATH);
    }
}
