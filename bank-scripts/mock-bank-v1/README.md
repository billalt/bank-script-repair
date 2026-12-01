# Mock Bank V1 script

`MockBankV1Login` signs in to the local Mock Bank V1 layout with headless Chromium. It returns an `AuthenticatedSession` that owns the Playwright resources. Use and close the session on the thread that opened it, preferably with try-with-resources.

`MockBankV1AccountsExtractor` uses that session to load the current accounts page and return the ordered accounts, displayed total, and validated transaction links as internal data. It reports failures as `BankOperation.GET_ACCOUNTS`. If Mock Bank switches to V2, the extractor reports `SELECTOR_MISMATCH` at `#accountsList`.

`MockBankV1TransactionsExtractor` uses the same session and a validated account link to read transactions in page order. It checks the account number shown on the page and returns an immutable list, which can be empty. It reports failures as `BankOperation.GET_TRANSACTIONS` and identifies `#transactionsTable` when the page switches to V2.

The navigation guard covers top-level navigation in the temporary transaction page. Subresource requests and separate popups are outside its scope.

## Playwright timeouts

`BankScriptConfig` bounds Chromium launch, navigation and login network waits, and selector actions. Playwright Java 1.65.1 has no configurable timeout for `Playwright.create()`, browser context or page creation, or synchronous resource shutdown. A driver stall during one of these lifecycle calls can therefore exceed the configured timeouts.

Handling Playwright lifecycle stalls remains deferred to Component 4 (NGWI Simulator), which will enforce an overall script execution deadline and provide process isolation.
