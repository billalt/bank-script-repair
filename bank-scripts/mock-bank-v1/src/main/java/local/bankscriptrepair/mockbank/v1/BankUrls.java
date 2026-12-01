package local.bankscriptrepair.mockbank.v1;

import java.net.URI;

final class BankUrls {
    static final String ACCOUNTS_PATH = "/accounts";

    private BankUrls() {
    }

    static boolean matchesUrl(String url, URI expected) {
        try {
            URI actual = URI.create(url);
            return isBankUrl(actual, expected) && expected.getRawPath().equals(actual.getRawPath());
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    static boolean isBankUrl(URI actual, URI bank) {
        return bank.getScheme().equalsIgnoreCase(actual.getScheme())
                && bank.getHost().equalsIgnoreCase(actual.getHost())
                && effectivePort(bank) == effectivePort(actual)
                && actual.getRawUserInfo() == null && actual.getRawQuery() == null && actual.getRawFragment() == null;
    }

    private static int effectivePort(URI url) {
        if (url.getPort() != -1) {
            return url.getPort();
        }
        return "https".equalsIgnoreCase(url.getScheme()) ? 443 : 80;
    }
}
