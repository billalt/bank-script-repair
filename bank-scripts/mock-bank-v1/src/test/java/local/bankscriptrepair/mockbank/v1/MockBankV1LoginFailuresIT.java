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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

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

    @ParameterizedTest
    @CsvSource({"1, HTTP, 127.0.0.1", "1, REFRESH, 127.0.0.1", "1, HTML, 127.0.0.1", "1, SCRIPT, 127.0.0.1",
            "2, HTTP, 127.0.0.1", "2, REFRESH, 127.0.0.1", "2, HTML, 127.0.0.1", "2, SCRIPT, 127.0.0.1",
            "1, HTTP, localhost", "2, SCRIPT, localhost"})
    void protectedNavigationIsBlockedBeforeReachingAnotherOrigin(int redirectAt, String kind, String host)
            throws IOException {
        AtomicInteger received = new AtomicInteger();
        AtomicInteger authenticatedGets = new AtomicInteger();
        HttpServer bank = fixture();
        try {
            HttpServer otherOrigin = fixture();
            try {
                otherOrigin.createContext("/", exchange -> {
                    received.incrementAndGet();
                    reply(exchange, 200, "Unexpected destination");
                });
                otherOrigin.start();
                URI otherUrl = URI.create("http://" + host + ":" + otherOrigin.getAddress().getPort() + "/unexpected");
                bank.createContext("/login", exchange -> {
                    if (exchange.getRequestMethod().equals("POST")) {
                        exchange.getResponseHeaders().set("Location", "/accounts");
                        exchange.getResponseHeaders().set("Set-Cookie", "mock_bank_session=synthetic-session; Path=/");
                        reply(exchange, 303, "");
                    } else {
                        reply(exchange, 200, FORM.formatted(""));
                    }
                });
                bank.createContext("/accounts", exchange -> {
                    String cookie = exchange.getRequestHeaders().getFirst("Cookie");
                    if (cookie == null || !cookie.contains("mock_bank_session=synthetic-session")) {
                        reply(exchange, 401, "Missing test session");
                    } else if (authenticatedGets.incrementAndGet() == redirectAt) {
                        redirectResponse(exchange, otherUrl, kind);
                    } else {
                        reply(exchange, 200, "<title>Fixture accounts</title>");
                    }
                });
                bank.start();

                var config = new BankScriptConfig(bankUri(bank.getAddress().getPort()), "synthetic-fixture-user", PASSWORD,
                        Duration.ofSeconds(30), Duration.ofSeconds(5), Duration.ofSeconds(1));
                var failure = assertThrows(BankScriptException.class, () -> new MockBankV1Script().run(config));

                assertEquals(redirectAt == 1 ? BankOperation.LOGIN : BankOperation.GET_ACCOUNTS, failure.operation());
                assertEquals(FailureReason.NAVIGATION_FAILED, failure.failureReason());
                assertEquals("/accounts", failure.safePagePath());
                assertNull(failure.selector());
                assertNull(failure.getCause());
                assertFalse(failure.toString().contains(PASSWORD));
                assertFalse(failure.toString().contains("synthetic-session"));
                assertEquals(redirectAt, authenticatedGets.get());
                assertEquals(0, received.get());
            } finally {
                otherOrigin.stop(0);
            }
        } finally {
            bank.stop(0);
        }
    }

    private static void redirectResponse(HttpExchange exchange, URI destination, String kind) throws IOException {
        switch (kind) {
            case "HTTP" -> {
                exchange.getResponseHeaders().set("Location", destination.toString());
                reply(exchange, 302, "");
            }
            case "REFRESH" -> {
                exchange.getResponseHeaders().set("Refresh", "0; url=" + destination);
                reply(exchange, 200, "<title>Fixture accounts</title>");
            }
            case "HTML" -> reply(exchange, 200,
                    "<meta http-equiv=\"refresh\" content=\"60; url=" + destination + "\">");
            case "SCRIPT" -> reply(exchange, 200, "<script>window.location.assign('" + destination + "');</script>");
            default -> throw new AssertionError("Unknown redirect fixture");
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
