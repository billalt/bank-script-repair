package local.bankscriptrepair.bankscript.api;

import java.net.URI;
import java.time.Duration;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BankScriptConfigTest {
    private static final URI BASE_URI = URI.create("http://127.0.0.1:8081");
    private static final String USERNAME = "synthetic-user-marker";
    private static final String PASSWORD = "synthetic-password-marker";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Test
    void acceptsLocalAndHttpsUrlsAndTimeoutBoundaries() {
        var config = new BankScriptConfig(BASE_URI, USERNAME, PASSWORD,
                Duration.ofMinutes(2), TIMEOUT, Duration.ofMillis(1));
        assertEquals(BASE_URI, config.baseUri());
        assertEquals(Duration.ofMinutes(2), config.launchTimeout());
        assertEquals(Duration.ofMillis(1), config.selectorTimeout());
        assertEquals("https", configAt(URI.create("https://example.test/mock-bank")).baseUri().getScheme());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "/login", "ftp://example.test", "https:/login", "http://localhost:",
        "http://localhost:0", "http://localhost:65536", "http://demo:synthetic@localhost",
        "http://localhost/?password=synthetic", "http://localhost/#synthetic"
    })
    void rejectsInvalidOrSensitiveUrls(String uri) {
        var error = assertThrows(IllegalArgumentException.class, () -> configAt(URI.create(uri)));
        assertFalse(error.toString().contains(uri));
    }

    @Test
    void requiresUrlAndCredentials() {
        assertAll(
                () -> assertThrows(NullPointerException.class, () -> configAt(null)),
                () -> assertThrows(NullPointerException.class, () -> credentials(null, PASSWORD)),
                () -> assertThrows(NullPointerException.class, () -> credentials(USERNAME, null)),
                () -> assertThrows(IllegalArgumentException.class, () -> credentials(" ", PASSWORD)),
                () -> assertThrows(IllegalArgumentException.class, () -> credentials(USERNAME, "\t")));
    }

    @ParameterizedTest
    @MethodSource("outOfRangeTimeouts")
    void boundsEveryTimeout(Duration timeout) {
        assertAll(
                () -> assertThrows(IllegalArgumentException.class,
                        () -> new BankScriptConfig(BASE_URI, USERNAME, PASSWORD, timeout, TIMEOUT, TIMEOUT)),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> new BankScriptConfig(BASE_URI, USERNAME, PASSWORD, TIMEOUT, timeout, TIMEOUT)),
                () -> assertThrows(IllegalArgumentException.class,
                        () -> new BankScriptConfig(BASE_URI, USERNAME, PASSWORD, TIMEOUT, TIMEOUT, timeout)));
    }

    @Test
    void requiresEveryTimeout() {
        assertAll(
                () -> assertThrows(NullPointerException.class,
                        () -> new BankScriptConfig(BASE_URI, USERNAME, PASSWORD, null, TIMEOUT, TIMEOUT)),
                () -> assertThrows(NullPointerException.class,
                        () -> new BankScriptConfig(BASE_URI, USERNAME, PASSWORD, TIMEOUT, null, TIMEOUT)),
                () -> assertThrows(NullPointerException.class,
                        () -> new BankScriptConfig(BASE_URI, USERNAME, PASSWORD, TIMEOUT, TIMEOUT, null)));
    }

    @Test
    void excludesCredentialsAndUrlFromToString() {
        var config = configAt(URI.create("http://localhost/" + PASSWORD));
        assertEquals(USERNAME, config.username());
        assertEquals(PASSWORD, config.password());
        assertFalse(config.toString().contains(USERNAME));
        assertFalse(config.toString().contains(PASSWORD));
        assertFalse(config.toString().contains("localhost"));
    }

    private static Stream<Duration> outOfRangeTimeouts() {
        return Stream.of(Duration.ofMillis(-1), Duration.ZERO, Duration.ofNanos(999_999),
                Duration.ofMinutes(2).plusNanos(1));
    }

    private static BankScriptConfig configAt(URI uri) {
        return new BankScriptConfig(uri, USERNAME, PASSWORD, TIMEOUT, TIMEOUT, TIMEOUT);
    }

    private static BankScriptConfig credentials(String username, String password) {
        return new BankScriptConfig(BASE_URI, username, password, TIMEOUT, TIMEOUT, TIMEOUT);
    }
}
