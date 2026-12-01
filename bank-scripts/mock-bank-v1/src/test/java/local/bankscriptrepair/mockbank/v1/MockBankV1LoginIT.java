package local.bankscriptrepair.mockbank.v1;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import com.microsoft.playwright.Page;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.FailureReason;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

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
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(5);
    private static URI baseUri;
    private static String originalLayout;

    private final MockBankV1Login login = new MockBankV1Login();

    @BeforeAll
    static void rememberLayout() throws Exception {
        baseUri = URI.create(System.getenv("MOCK_BANK_IT_BASE_URL"));
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(HTTP_TIMEOUT).build()) {
            var request = HttpRequest.newBuilder(baseUri.resolve("/admin/layout")).timeout(HTTP_TIMEOUT).build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            originalLayout = switch (response.body()) {
                case "{\"version\":\"v1\"}" -> "v1";
                case "{\"version\":\"v2\"}" -> "v2";
                default -> throw new AssertionError("Unexpected layout response");
            };
        }
    }

    @AfterAll
    static void restoreLayout() throws Exception {
        if (originalLayout != null) {
            setLayout(originalLayout);
        }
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

    private static BankScriptConfig config(String password) {
        return new BankScriptConfig(baseUri, "demo_user", password,
                Duration.ofSeconds(30), Duration.ofSeconds(10), Duration.ofSeconds(3));
    }

    private static void setLayout(String version) throws Exception {
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(HTTP_TIMEOUT).build()) {
            String body = "{\"version\":\"" + version + "\"}";
            var request = HttpRequest.newBuilder(baseUri.resolve("/admin/layout"))
                    .timeout(HTTP_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertEquals(body, response.body());
        }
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
