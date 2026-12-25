# Mock Bank V1 script

`BankScript.run(BankScriptConfig)` is the supported Java execution contract. `MockBankV1Script` implements it and owns one authenticated Playwright session per run, from login through cleanup. `MockBankV1Login` and `AuthenticatedSession` were intentionally made package-private. Direct callers of those classes must use the runner. The standalone CLI uses the same runner.

`MockBankV1AccountsExtractor` uses that session to load the current accounts page and return the ordered accounts, displayed total, and validated transaction links as internal data. It reports failures as `BankOperation.GET_ACCOUNTS`. If Mock Bank switches to V2, the extractor reports `SELECTOR_MISMATCH` at `#accountsList`.

`MockBankV1TransactionsExtractor` uses the same session and a validated account link to read transactions in page order. It checks the account number shown on the page and returns an immutable list, which can be empty. It reports failures as `BankOperation.GET_TRANSACTIONS` and identifies `#transactionsTable` when the page switches to V2.

The navigation guard covers top-level navigation in the script's login, accounts, and temporary transaction pages. The script checks the login response and opens `/accounts` through the guard. Subresource requests and separate popups are outside its scope.

## Run the standalone script

Start [Mock Bank](../../mock-bank/README.md#start-the-service) on port 8081 with layout V1 and use JDK 21 for Maven. From the repository root, build and install the Java modules in your local Maven repository. Install the matching Chromium binary once if it is missing.

```sh
./mvnw -q -pl bank-scripts/mock-bank-v1 -am install
./mvnw -q -pl bank-scripts/mock-bank-v1 exec:java \
  -Dexec.mainClass=com.microsoft.playwright.CLI -Dexec.args="install chromium"
```

Use the synthetic demo credentials from the Mock Bank startup guide when setting these environment variables.

```sh
export MOCK_BANK_BASE_URL=http://127.0.0.1:8081
export MOCK_BANK_USERNAME='<demo username>'
export MOCK_BANK_PASSWORD='<demo password>'
./mvnw -q -Dstyle.color=never -pl bank-scripts/mock-bank-v1 exec:exec@mock-bank-script
```

The optional environment variables `MOCK_BANK_LAUNCH_TIMEOUT_MS`, `MOCK_BANK_NAVIGATION_TIMEOUT_MS`, and `MOCK_BANK_SELECTOR_TIMEOUT_MS` default to `30000`, `10000`, and `3000`, respectively. Each accepts an integer from 1 through 120000.

The Java entry point writes one complete JSON snapshot to stdout on exit code 0. Monetary values are JSON numbers, currencies are ISO codes, and dates use ISO format. On failure it writes a JSON diagnostic to stderr and leaves stdout empty. The Java process exits with code 1 on execution failure or 2 on invalid configuration. Maven can add a build failure message and reports its own nonzero exit code.

A cleanup failure after successful execution produces a `CLEANUP` / `CLEANUP_FAILED` diagnostic
and no snapshot. If execution already failed, its operation and reason are preserved. In
both cases the Java exception and CLI diagnostic provide `cleanupFailures` with resource
labels only, such as `PAGE` or `BROWSER_CONTEXT`.

## Playwright debug logging

The CLI and direct `BankScript.run()` calls reject a JVM environment where `DEBUG` contains `pw:channel` or `pw:api`. These Java-side modes can expose login data. Clear `DEBUG` or remove those entries before starting the JVM. Rejected runs report `START_BROWSER` / `UNSAFE_DEBUG_LOGGING` before initializing Playwright.

The child driver runs with `DEBUG`, `DEBUG_FILE`, `PWDEBUG`, `PWDEBUGIMPL`, `NODE_DEBUG`, and `NODE_DEBUG_NATIVE` disabled. In particular, Node's `child_process` logging can dump the environment when launching Chromium. The driver also ignores inherited `NODE_OPTIONS` and `SSLKEYLOGFILE` to prevent inspector, preload, and TLS key logging options from carrying over.

## Playwright timeouts

`BankScriptConfig` bounds Chromium launch, navigation and login network waits, and selector actions. Playwright Java 1.65.1 has no configurable timeout for `Playwright.create()`, browser context or page creation, or synchronous resource shutdown. A driver stall during one of these lifecycle calls can therefore exceed the configured timeouts.

Handling Playwright lifecycle stalls remains deferred to Component 4 (Bank Connectivity Runtime), which will enforce an overall script execution deadline and provide process isolation.
