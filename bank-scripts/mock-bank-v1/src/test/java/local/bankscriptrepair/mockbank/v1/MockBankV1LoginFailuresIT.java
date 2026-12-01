package local.bankscriptrepair.mockbank.v1;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.FailureReason;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MockBankV1LoginFailuresIT {
    private static final String PASSWORD = "synthetic-fixture-password";
    private static final String FORM = """
            <!doctype html>
            <form id="loginForm" method="post" action="/login">
              <input id="username" name="username" %s>
              <input id="password" name="password" type="password">
              <button id="loginBtn" type="submit">Sign in</button>
            </form>
            """;

    @Test
    void unavailableBankReportsNavigationFailure() throws IOException {
        int port;
        try (var socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            port = socket.getLocalPort();
        }

        assertFailure(port, FailureReason.NAVIGATION_FAILED, null);
    }

    @Test
    void loginServiceUnavailableReportsFailedSubmit() throws IOException {
        HttpServer bank = fixture();
        try {
            bank.createContext("/login", exchange -> {
                if (exchange.getRequestMethod().equals("POST")) {
                    reply(exchange, 503, "Service unavailable");
                } else {
                    reply(exchange, 200, FORM.formatted(""));
                }
            });
            bank.start();

            assertFailure(bank.getAddress().getPort(), FailureReason.NAVIGATION_FAILED, "#loginBtn");
        } finally {
            bank.stop(0);
        }
    }

    @Test
    void disabledUsernameReportsSelectorTimeout() throws IOException {
        HttpServer bank = fixture();
        try {
            bank.createContext("/login", exchange -> reply(exchange, 200, FORM.formatted("disabled")));
            bank.start();

            assertFailure(bank.getAddress().getPort(), FailureReason.TIMEOUT, "#username");
        } finally {
            bank.stop(0);
        }
    }

    @Test
    void rejectsAnOffOriginLoginRedirectBeforeFollowingIt() throws IOException {
        AtomicInteger received = new AtomicInteger();
        HttpServer bank = fixture();
        try {
            HttpServer otherOrigin = fixture();
            try {
                otherOrigin.createContext("/accounts", exchange -> {
                    received.incrementAndGet();
                    reply(exchange, 200, "Fixture response");
                });
                bank.createContext("/login", exchange -> {
                    if (exchange.getRequestMethod().equals("POST")) {
                        exchange.getResponseHeaders().set("Location", bankUri(otherOrigin.getAddress().getPort()) + "/accounts");
                        reply(exchange, 307, "Unexpected redirect");
                    } else {
                        reply(exchange, 200, FORM.formatted(""));
                    }
                });
                otherOrigin.start();
                bank.start();

                assertFailure(bank.getAddress().getPort(), FailureReason.NAVIGATION_FAILED, "#loginBtn");
                assertEquals(0, received.get());
            } finally {
                otherOrigin.stop(0);
            }
        } finally {
            bank.stop(0);
        }
    }

    private static HttpServer fixture() throws IOException {
        return HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    }

    private static URI bankUri(int port) {
        return URI.create("http://127.0.0.1:" + port);
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            byte[] content = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, content.length);
            exchange.getResponseBody().write(content);
        }
    }

    private static void assertFailure(int port, FailureReason reason, String selector) {
        var config = new BankScriptConfig(bankUri(port), "synthetic-fixture-user", PASSWORD,
                Duration.ofSeconds(30), Duration.ofSeconds(5), Duration.ofMillis(250));
        var failure = assertThrows(BankScriptException.class, () -> new MockBankV1Login().login(config));

        assertEquals(BankOperation.LOGIN, failure.operation());
        assertEquals(reason, failure.failureReason());
        assertEquals(selector, failure.selector());
        assertEquals("/login", failure.safePagePath());
        assertNull(failure.getCause());
        assertFalse(failure.toString().contains(PASSWORD));
        assertFalse(failure.toString().contains("net::"));
    }
}
