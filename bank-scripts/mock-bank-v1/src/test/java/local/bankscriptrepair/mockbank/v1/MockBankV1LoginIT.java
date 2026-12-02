package local.bankscriptrepair.mockbank.v1;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonParser;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Route;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankScript;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.FailureReason;
import local.bankscriptrepair.bankscript.api.Transaction;
import local.bankscriptrepair.bankscript.api.TransactionType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "MOCK_BANK_IT_BASE_URL", matches = ".+")
@Execution(ExecutionMode.SAME_THREAD)
class MockBankV1LoginIT {
    private static final String DEMO_PASSWORD = "demo_password";
    private static URI baseUri;

    private final MockBankV1Login login = new MockBankV1Login();

    @BeforeAll
    static void startWithV1() throws Exception {
        baseUri = URI.create(System.getenv("MOCK_BANK_IT_BASE_URL"));
        setLayout("v1");
    }

    @AfterAll
    static void restoreV1() throws Exception {
        setLayout("v1");
    }

    @Test
    void validLoginReturnsReusableAuthenticatedContext() throws Exception {
        setLayout("v1");
        Page authenticatedPage;
        try (AuthenticatedSession session = login.login(config(DEMO_PASSWORD))) {
            authenticatedPage = session.page();
            assertEquals(baseUri.resolve("/accounts"), URI.create(authenticatedPage.url()));
            assertSame(session.context(), authenticatedPage.context());

            Page secondPage = session.context().newPage();
            assertEquals(200, secondPage.navigate(baseUri.resolve("/accounts").toString()).status());
            assertEquals(baseUri.resolve("/accounts"), URI.create(secondPage.url()));
        }
        assertTrue(authenticatedPage.isClosed());
    }

    @Test
    void invalidCredentialsReportAuthenticationFailureWithoutSecrets() throws Exception {
        setLayout("v1");
        String rejectedPassword = "synthetic-invalid-password";

        BankScriptException failure = assertThrows(BankScriptException.class,
                () -> login.login(config(rejectedPassword)));

        assertFailure(failure, FailureReason.AUTHENTICATION_FAILED, "#loginBtn");
        assertFalse(failure.toString().contains(rejectedPassword));
        assertFalse(failure.toString().contains("demo_user"));
        assertFalse(failure.toString().contains("mock_bank_session"));
    }

    @Test
    void v2ReportsMissingV1LoginForm() throws Exception {
        setLayout("v2");

        BankScriptException failure = assertThrows(BankScriptException.class,
                () -> login.login(config(DEMO_PASSWORD)));

        assertFailure(failure, FailureReason.SELECTOR_MISMATCH, "#loginForm");
    }

    @Test
    void extractsBothAccountsInPageOrderWithExactBalancesAndLinks() throws Exception {
        setLayout("v1");
        BankScriptConfig config = config(DEMO_PASSWORD);

        try (AuthenticatedSession session = login.login(config)) {
            var result = new MockBankV1AccountsExtractor().extract(session, config);
            Currency usd = Currency.getInstance("USD");

            assertEquals(new BigDecimal("32950.50"), result.totalBalance());
            assertEquals(usd, result.currency());
            assertEquals(List.of(
                    new MockBankV1AccountsExtractor.Account("acc-001", "10000001", "Checking",
                            new BigDecimal("8450.50"), usd, baseUri.resolve("/accounts/acc-001/transactions")),
                    new MockBankV1AccountsExtractor.Account("acc-002", "10000002", "Savings",
                            new BigDecimal("24500.00"), usd, baseUri.resolve("/accounts/acc-002/transactions"))
            ), result.accounts());
        }
    }

    @Test
    void rejectsDuplicateAccountIds() throws Exception {
        setLayout("v1");
        BankScriptConfig config = config(DEMO_PASSWORD);

        try (AuthenticatedSession session = login.login(config)) {
            replaceAccountsPage(session, "20.00 USD", accountRow("acc-001", "10000001")
                    + accountRow("acc-001", "10000002"));

            assertAccountFailure(session, config, FailureReason.INVALID_DATA, ".transactions-link");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"1000X001", "1000-001"})
    void rejectsAccountNumbersWithNonDigits(String number) throws Exception {
        setLayout("v1");
        BankScriptConfig config = config(DEMO_PASSWORD);

        try (AuthenticatedSession session = login.login(config)) {
            replaceAccountsPage(session, accountRow("acc-001", number));

            assertAccountFailure(session, config, FailureReason.INVALID_DATA, ".account-number");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"account-item", "account-number"})
    void rejectsOneAccountRowWithAChangedSelector(String selector) throws Exception {
        setLayout("v1");
        BankScriptConfig config = config(DEMO_PASSWORD);

        try (AuthenticatedSession session = login.login(config)) {
            String unrecognized = accountRow("acc-002", "10000002").replace(selector, "changed-selector");
            replaceAccountsPage(session, "20.00 USD", accountRow("acc-001", "10000001") + unrecognized);

            assertAccountFailure(session, config, FailureReason.SELECTOR_MISMATCH, "." + selector);
        }
    }

    @ParameterizedTest
    @CsvSource({"20.01 USD, USD, #totalBalance", "20.00 USD, EUR, .account-currency"})
    void rejectsInconsistentAccountTotalsAndCurrencies(String total, String secondCurrency, String selector)
            throws Exception {
        setLayout("v1");
        BankScriptConfig config = config(DEMO_PASSWORD);

        try (AuthenticatedSession session = login.login(config)) {
            replaceAccountsPage(session, total, accountRow("acc-001", "10000001")
                    + accountRow("acc-002", "10000002", "10.00", secondCurrency));

            assertAccountFailure(session, config, FailureReason.INVALID_DATA, selector);
        }
    }

    @Test
    void preservesLeadingZerosAndValidatesExactSignedBalances() throws Exception {
        setLayout("v1");
        BankScriptConfig config = config(DEMO_PASSWORD);

        try (AuthenticatedSession session = login.login(config)) {
            replaceAccountsPage(session, "10.01 USD", accountRow("acc-001", "00001234", "10.10", "USD")
                    + accountRow("acc-002", "10000002", "-0.09", "USD"));

            var result = new MockBankV1AccountsExtractor().extract(session, config);
            assertEquals(new BigDecimal("10.01"), result.totalBalance());
            assertEquals(List.of("00001234", "10000002"), result.accounts().stream()
                    .map(MockBankV1AccountsExtractor.Account::accountNumber).toList());
            assertEquals(List.of(new BigDecimal("10.10"), new BigDecimal("-0.09")), result.accounts().stream()
                    .map(MockBankV1AccountsExtractor.Account::balance).toList());
        }
    }

    @Test
    void extractsAllTenTransactionsFromBothAccountsInPageOrder() throws Exception {
        setLayout("v1");
        BankScriptConfig config = config(DEMO_PASSWORD);

        try (AuthenticatedSession session = login.login(config)) {
            var accounts = new MockBankV1AccountsExtractor().extract(session, config).accounts();
            var extractor = new MockBankV1TransactionsExtractor();

            var checking = extractor.extract(session, config, accounts.getFirst());
            assertEquals(List.of(
                    transaction("TX-001", "acc-001", 30, "Salary", "5000.00", TransactionType.CREDIT),
                    transaction("TX-002", "acc-001", 29, "Supermarket", "-150.50", TransactionType.DEBIT),
                    transaction("TX-003", "acc-001", 28, "Electricity", "-120.00", TransactionType.DEBIT),
                    transaction("TX-004", "acc-001", 27, "Restaurant", "-85.00", TransactionType.DEBIT),
                    transaction("TX-005", "acc-001", 26, "Transfer received", "500.00", TransactionType.CREDIT)
            ), checking);
            assertThrows(UnsupportedOperationException.class, checking::clear);

            assertEquals(List.of(
                    transaction("TX-006", "acc-002", 30, "Monthly savings", "1000.00", TransactionType.CREDIT),
                    transaction("TX-007", "acc-002", 29, "Interest payment", "50.00", TransactionType.CREDIT),
                    transaction("TX-008", "acc-002", 28, "Transfer out", "-300.00", TransactionType.DEBIT),
                    transaction("TX-009", "acc-002", 27, "Deposit", "2000.00", TransactionType.CREDIT),
                    transaction("TX-010", "acc-002", 26, "Transfer out", "-250.00", TransactionType.DEBIT)
            ), extractor.extract(session, config, accounts.getLast()));
        }
    }

    @ParameterizedTest
    @CsvSource({"v1, pw:protocol, ''", "v1, 'pw:*', child_process", "v1, '*', http", "v2, '*', child_process"})
    void standaloneProcessKeepsOutputSafeWithInheritedDebugSettings(String layout, String debug, String nodeDebug,
                                                                      @TempDir Path directory) throws Exception {
        setLayout(layout);
        Path debugFile = directory.resolve("playwright-debug.log");
        var run = runStandalone(MockBankV1Main.class, Map.of(
                "DEBUG", debug,
                "DEBUG_FILE", debugFile.toString(),
                "PWDEBUG", "1",
                "PWDEBUGIMPL", "1",
                "NODE_DEBUG", nodeDebug,
                "NODE_DEBUG_NATIVE", "http",
                "NODE_OPTIONS", "--inspect=127.0.0.1:0"), directory);
        assertOmittedSecrets(run);
        assertFalse(Files.exists(debugFile));
        if (layout.equals("v1")) {
            assertEquals(0, run.exitCode());
            assertEquals("", run.stderr());
            var snapshot = JsonParser.parseString(run.stdout()).getAsJsonObject();
            assertEquals(new BigDecimal("32950.50"), snapshot.get("totalBalance").getAsBigDecimal());
            var accounts = snapshot.getAsJsonArray("accounts");
            assertEquals(2, accounts.size());
            assertEquals("acc-001", accounts.get(0).getAsJsonObject().get("accountId").getAsString());
            assertEquals("acc-002", accounts.get(1).getAsJsonObject().get("accountId").getAsString());
            for (var account : accounts) {
                assertEquals(5, account.getAsJsonObject().getAsJsonArray("transactions").size());
            }
        } else {
            assertEquals(1, run.exitCode());
            assertEquals("", run.stdout());
            var failure = JsonParser.parseString(run.stderr()).getAsJsonObject();
            assertEquals("LOGIN", failure.get("operation").getAsString());
            assertEquals("SELECTOR_MISMATCH", failure.get("failureReason").getAsString());
            assertEquals("#loginForm", failure.get("selector").getAsString());
        }
    }

    @ParameterizedTest
    @CsvSource({"true, pw:channel", "true, pw:api", "false, pw:channel", "false, pw:api"})
    void unsafeJavaLoggingIsRejectedBeforePlaywrightInitialization(boolean cli, String loggingMode,
                                                                    @TempDir Path directory) throws Exception {
        String debug = "private-fixture-value," + loggingMode;
        Class<?> entryPoint = cli ? MockBankV1Main.class : DirectScriptProbe.class;
        var run = runStandalone(entryPoint, Map.of("DEBUG", debug), directory, "-Xlog:class+init=info:file=class-init.log");

        assertOmittedSecrets(run);
        assertEquals(1, run.exitCode());
        assertEquals("", run.stdout());
        assertFalse(run.stderr().contains("private-fixture-value"));
        assertFalse(run.stderr().contains(loggingMode));
        String classLog = Files.readString(directory.resolve("class-init.log"));
        assertTrue(classLog.contains("MockBankV1Login"));
        assertFalse(classLog.contains("com/microsoft/playwright/impl/PlaywrightImpl"));
        assertFalse(classLog.contains("com/microsoft/playwright/impl/Connection"));
        if (cli) {
            var failure = JsonParser.parseString(run.stderr()).getAsJsonObject();
            assertEquals("mock-bank", failure.get("bankId").getAsString());
            assertEquals("v1", failure.get("scriptVersion").getAsString());
            assertEquals("START_BROWSER", failure.get("operation").getAsString());
            assertEquals("UNSAFE_DEBUG_LOGGING", failure.get("failureReason").getAsString());
            assertTrue(failure.get("selector").isJsonNull());
            assertTrue(failure.get("safePagePath").isJsonNull());
        } else {
            assertEquals("START_BROWSER failed (UNSAFE_DEBUG_LOGGING)", run.stderr().strip());
        }
    }

    private static StandaloneResult runStandalone(Class<?> entryPoint, Map<String, String> environment, Path directory,
                                                  String... vmOptions) throws Exception {
        Path stdout = directory.resolve("stdout.json");
        Path stderr = directory.resolve("stderr.json");
        var arguments = new ArrayList<String>();
        arguments.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        arguments.addAll(List.of(vmOptions));
        arguments.addAll(List.of("-classpath", System.getProperty("java.class.path"), entryPoint.getName()));
        var command = new ProcessBuilder(arguments)
                .redirectOutput(stdout.toFile()).redirectError(stderr.toFile());
        if (vmOptions.length > 0) {
            command.directory(directory.toFile());
        }
        command.environment().put("MOCK_BANK_BASE_URL", baseUri.toString());
        command.environment().put("MOCK_BANK_USERNAME", "demo_user");
        command.environment().put("MOCK_BANK_PASSWORD", DEMO_PASSWORD);
        command.environment().putAll(environment);
        Process process = command.start();
        try {
            assertTrue(process.waitFor(45, TimeUnit.SECONDS), "Standalone process timed out");
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
        return new StandaloneResult(process.exitValue(), Files.readString(stdout), Files.readString(stderr));
    }

    private static void assertOmittedSecrets(StandaloneResult run) {
        String combined = run.stdout() + run.stderr();
        assertFalse(combined.contains(DEMO_PASSWORD));
        assertFalse(combined.contains("demo_user"));
        assertFalse(combined.contains("mock_bank_session"));
    }

    private record StandaloneResult(int exitCode, String stdout, String stderr) {
    }

    public static final class DirectScriptProbe {
        public static void main(String[] args) {
            BankScript script = new MockBankV1Script();
            var config = new BankScriptConfig(URI.create(System.getenv("MOCK_BANK_BASE_URL")),
                    System.getenv("MOCK_BANK_USERNAME"), System.getenv("MOCK_BANK_PASSWORD"),
                    Duration.ofSeconds(30), Duration.ofSeconds(10), Duration.ofSeconds(3));
            var failure = assertThrows(BankScriptException.class, () -> script.run(config));
            assertEquals(BankOperation.START_BROWSER, failure.operation());
            assertEquals(FailureReason.UNSAFE_DEBUG_LOGGING, failure.failureReason());
            assertNull(failure.getCause());
            System.err.println(failure.getMessage());
            System.exit(1);
        }
    }

    private static Transaction transaction(String id, String accountId, int day, String description,
                                           String amount, TransactionType type) {
        return new Transaction(id, accountId, LocalDate.of(2026, 11, day), description,
                new BigDecimal(amount), Currency.getInstance("USD"), type);
    }

    private static void assertAccountFailure(AuthenticatedSession session, BankScriptConfig config,
                                             FailureReason reason, String selector) {
        BankScriptException failure = assertThrows(BankScriptException.class,
                () -> new MockBankV1AccountsExtractor().extract(session, config));

        assertEquals(BankOperation.GET_ACCOUNTS, failure.operation());
        assertEquals(reason, failure.failureReason());
        assertEquals(selector, failure.selector());
        assertEquals("/accounts", failure.safePagePath());
        assertNull(failure.getCause());
        assertEquals("GET_ACCOUNTS failed (" + reason + ")", failure.getMessage());
    }

    private static void replaceAccountsPage(AuthenticatedSession session, String rows) {
        replaceAccountsPage(session, "10.00 USD", rows);
    }

    private static void replaceAccountsPage(AuthenticatedSession session, String total, String rows) {
        String html = """
                <!doctype html>
                <strong id="totalBalance">%s</strong>
                <ul id="accountsList">%s</ul>
                """.formatted(total, rows);
        session.page().route(baseUri.resolve("/accounts").toString(), route -> route.fulfill(
                new Route.FulfillOptions().setStatus(200).setContentType("text/html; charset=utf-8").setBody(html)));
    }

    private static String accountRow(String id, String number) {
        return accountRow(id, number, "10.00", "USD");
    }

    private static String accountRow(String id, String number, String balance, String currency) {
        return """
                <li class="account-item">
                  <span class="account-number">%s</span>
                  <span class="account-type">Checking</span>
                  <span class="account-balance">%s</span>
                  <span class="account-currency">%s</span>
                  <a class="transactions-link" href="/accounts/%s/transactions">View transactions</a>
                </li>
                """.formatted(number, balance, currency, id);
    }

    private static BankScriptConfig config(String password) {
        return new BankScriptConfig(baseUri, "demo_user", password,
                Duration.ofSeconds(30), Duration.ofSeconds(10), Duration.ofSeconds(3));
    }

    private static void setLayout(String version) throws Exception {
        MockBankTestLayout.set(baseUri, version);
    }

    private static void assertFailure(BankScriptException failure, FailureReason reason, String selector) {
        assertEquals("mock-bank", failure.bankId());
        assertEquals("v1", failure.scriptVersion());
        assertEquals(BankOperation.LOGIN, failure.operation());
        assertEquals(reason, failure.failureReason());
        assertEquals(selector, failure.selector());
        assertEquals("/login", failure.safePagePath());
        assertNull(failure.getCause());
    }
}
