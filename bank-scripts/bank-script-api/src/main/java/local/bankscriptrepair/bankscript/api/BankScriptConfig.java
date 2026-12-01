package local.bankscriptrepair.bankscript.api;

import java.net.URI;
import java.time.Duration;
import java.util.Objects;

/** Configuration for one run. Each timeout must be between 1 ms and 2 minutes, inclusive. */
public record BankScriptConfig(
        URI baseUri,
        String username,
        String password,
        Duration launchTimeout,
        Duration navigationTimeout,
        Duration selectorTimeout) {

    private static final Duration MIN_TIMEOUT = Duration.ofMillis(1);
    private static final Duration MAX_TIMEOUT = Duration.ofMinutes(2);

    public BankScriptConfig {
        Objects.requireNonNull(baseUri, "baseUri");
        String scheme = baseUri.getScheme();
        int port = baseUri.getPort();
        if ((!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                || baseUri.getHost() == null
                || baseUri.getRawUserInfo() != null
                || baseUri.getRawQuery() != null
                || baseUri.getRawFragment() != null
                || baseUri.getRawAuthority().endsWith(":")
                || port == 0 || port > 65535) {
            throw new IllegalArgumentException("baseUri must be an HTTP(S) URL with a valid host and port"
                    + " and without user information, a query, or a fragment");
        }
        Validation.requireText(username, "username");
        Validation.requireText(password, "password");
        validateTimeout(launchTimeout, "launchTimeout");
        validateTimeout(navigationTimeout, "navigationTimeout");
        validateTimeout(selectorTimeout, "selectorTimeout");
    }

    private static void validateTimeout(Duration timeout, String field) {
        Objects.requireNonNull(timeout, field);
        if (timeout.compareTo(MIN_TIMEOUT) < 0 || timeout.compareTo(MAX_TIMEOUT) > 0) {
            throw new IllegalArgumentException(field + " must be between 1 ms and 2 minutes");
        }
    }

    @Override
    public String toString() {
        return "BankScriptConfig[launchTimeout=" + launchTimeout + ", navigationTimeout=" + navigationTimeout
                + ", selectorTimeout=" + selectorTimeout + "]";
    }
}
