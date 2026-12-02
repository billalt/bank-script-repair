package local.bankscriptrepair.mockbank.v1;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Currency;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.FailureReason;
import local.bankscriptrepair.mockbank.v1.MockBankV1AccountsExtractor.Account;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MockBankV1TransactionsIT {
    private static final String PATH = "/accounts/acc-001/transactions";
    private static final String OTHER_ACCOUNT_PATH = "/accounts/acc-002/transactions";
    private static final String ROW = """
            <tr class="transaction-row">
              <td class="transaction-id">TX-001</td>
              <td class="transaction-date">2026-11-30</td>
              <td class="transaction-description">Example transfer</td>
              <td class="transaction-amount">-10.50</td>
              <td class="transaction-type">DEBIT</td>
              <td class="transaction-currency">USD</td>
            </tr>
            """;

    private final MockBankV1TransactionsExtractor extractor = new MockBankV1TransactionsExtractor();

    @Test
    void returnsAnImmutableEmptyListForAnEmptyTable() throws Exception {
        withFixture(exchange -> reply(exchange, page("10000001", "")), (session, config) -> {
            var result = extractor.extract(session, config, account(config.baseUri().resolve(PATH)));
            assertEquals(List.of(), result);
            assertThrows(UnsupportedOperationException.class, () -> result.add(null));
        });
    }

    @ParameterizedTest
    @CsvSource({
            "'<table id=transactionsTable></table>', ':scope > tbody'",
            "'<div id=transactionsTable></div>', '#transactionsTable'",
            "'<table id=transactionsTable><tbody></tbody><tbody></tbody></table>', ':scope > tbody'"
    })
    void rejectsMissingOrUnexpectedTableContainers(String html, String selector) throws Exception {
        withFixture(exchange -> reply(exchange, "<span id=accountNumber>10000001</span>" + html), (session, config) ->
                assertFailure(session, config, account(config.baseUri().resolve(PATH)),
                        FailureReason.SELECTOR_MISMATCH, selector, PATH));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsUnmarkedRowsEvenWhenOnlySomeRowsLackTheSelector(boolean includeMarkedRow) throws Exception {
        String unmarked = ROW.replace("class=\"transaction-row\"", "class=\"unexpected-row\"");
        String rows = includeMarkedRow ? ROW + unmarked : unmarked;
        withFixture(exchange -> reply(exchange, page("10000001", rows)), (session, config) ->
                assertFailure(session, config, account(config.baseUri().resolve(PATH)),
                        FailureReason.SELECTOR_MISMATCH, ".transaction-row", PATH));
    }

    @ParameterizedTest
    @CsvSource({
            "2026-11-30, 2026-11-31, .transaction-date",
            "Example transfer, '', .transaction-description",
            "-10.50, 10.50, .transaction-amount",
            "-10.50, malformed, .transaction-amount",
            "DEBIT, UNKNOWN, .transaction-type",
            "USD, INVALID, .transaction-currency"
    })
    void reportsMalformedFieldsWithTheirSelectors(String original, String replacement, String selector) throws Exception {
        String rows = ROW.replace(original, replacement);
        withFixture(exchange -> reply(exchange, page("10000001", rows)), (session, config) ->
                assertFailure(session, config, account(config.baseUri().resolve(PATH)),
                        FailureReason.INVALID_DATA, selector, PATH));
    }

    @Test
    void rejectsDuplicateIdsWithinTheAccount() throws Exception {
        withFixture(exchange -> reply(exchange, page("10000001", ROW + ROW)), (session, config) ->
                assertFailure(session, config, account(config.baseUri().resolve(PATH)),
                        FailureReason.INVALID_DATA, ".transaction-id", PATH));
    }

    @Test
    void rejectsAResponseForTheWrongAccountNumber() throws Exception {
        withFixture(exchange -> reply(exchange, page("10000002", ROW)), (session, config) ->
                assertFailure(session, config, account(config.baseUri().resolve(PATH)),
                        FailureReason.INVALID_DATA, "#accountNumber", PATH));
    }

    @Test
    void rejectsMismatchedAccountLinksBeforeNavigation() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        withFixture(exchange -> {
            requests.incrementAndGet();
            reply(exchange, page("10000002", ROW));
        }, (session, config) -> {
            assertFailure(session, config, account(config.baseUri().resolve(OTHER_ACCOUNT_PATH)),
                    FailureReason.INVALID_DATA, ".transactions-link", "/accounts");
            assertEquals(0, requests.get());
        });
    }

    @Test
    void blocksRedirectsBeforeFollowingThem() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        withFixture(exchange -> {
            if (exchange.getRequestURI().getPath().equals(PATH)) {
                redirect(exchange, OTHER_ACCOUNT_PATH);
            } else {
                requests.incrementAndGet();
                reply(exchange, page("10000002", ROW));
            }
        }, (session, config) -> {
            assertFailure(session, config, account(config.baseUri().resolve(PATH)),
                    FailureReason.NAVIGATION_FAILED, null, PATH);
            assertEquals(0, requests.get());
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"<meta http-equiv=\"refresh\" content=\"0; url=%s\">",
            "<script>window.location.assign('%s');</script>"})
    void blocksOffOriginDocumentNavigationAndClosesTheGuardedPage(String redirectMarkup) throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer otherOrigin = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            otherOrigin.createContext("/", exchange -> {
                requests.incrementAndGet();
                reply(exchange, "Other origin");
            });
            otherOrigin.start();
            String otherUrl = "http://127.0.0.1:" + otherOrigin.getAddress().getPort() + "/";
            String html = page("10000001", ROW).replace("<!doctype html>",
                    "<!doctype html><head>" + redirectMarkup.formatted(otherUrl) + "</head>");

            withFixture(exchange -> reply(exchange, html), (session, config) -> {
                assertFailure(session, config, account(config.baseUri().resolve(PATH)),
                        FailureReason.NAVIGATION_FAILED, null, PATH);
                assertEquals(List.of(session.page()), session.context().pages());
                var accounts = config.baseUri().resolve("/accounts");
                session.navigationGuard().expectGet(accounts);
                assertEquals(200, session.page().navigate(accounts.toString()).status());
                assertEquals(0, requests.get());
            });
        } finally {
            otherOrigin.stop(0);
        }
    }

    private void assertFailure(AuthenticatedSession session, BankScriptConfig config, Account account,
                               FailureReason reason, String selector, String path) {
        BankScriptException failure = assertThrows(BankScriptException.class, () -> extractor.extract(session, config, account));
        assertEquals(BankOperation.GET_TRANSACTIONS, failure.operation());
        assertEquals(reason, failure.failureReason());
        assertEquals(selector, failure.selector());
        assertEquals(path, failure.safePagePath());
        assertNull(failure.getCause());
    }

    private static Account account(URI link) {
        return new Account("acc-001", "10000001", "Checking", BigDecimal.TEN, Currency.getInstance("USD"), link);
    }

    private static String page(String accountNumber, String rows) {
        return """
                <!doctype html>
                <span id="accountNumber">%s</span>
                <table id="transactionsTable"><tbody>%s</tbody></table>
                """.formatted(accountNumber, rows);
    }

    private static void withFixture(HttpHandler transactions, FixtureTest test) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/login", exchange -> {
                if (exchange.getRequestMethod().equals("POST")) {
                    redirect(exchange, "/accounts");
                } else {
                    reply(exchange, """
                            <!doctype html>
                            <form id="loginForm" method="post" action="/login">
                              <input id="username" name="username">
                              <input id="password" name="password" type="password">
                              <button id="loginBtn" type="submit">Sign in</button>
                            </form>
                            """);
                }
            });
            server.createContext("/accounts", exchange -> reply(exchange, "Fixture accounts"));
            server.createContext(PATH, transactions);
            server.createContext(OTHER_ACCOUNT_PATH, transactions);
            server.start();

            URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            BankScriptConfig config = new BankScriptConfig(base, "fixture-user", "fixture-password",
                    Duration.ofSeconds(30), Duration.ofSeconds(5), Duration.ofSeconds(3));
            try (AuthenticatedSession session = new MockBankV1Login().login(config)) {
                test.run(session, config);
            }
        } finally {
            server.stop(0);
        }
    }

    private static void reply(HttpExchange exchange, String html) throws IOException {
        try (exchange) {
            byte[] content = html.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(200, content.length);
            exchange.getResponseBody().write(content);
        }
    }

    private static void redirect(HttpExchange exchange, String path) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Location", path);
            exchange.sendResponseHeaders(303, -1);
        }
    }

    @FunctionalInterface
    private interface FixtureTest {
        void run(AuthenticatedSession session, BankScriptConfig config) throws Exception;
    }
}
