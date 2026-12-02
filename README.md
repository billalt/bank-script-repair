# Bank Script Repair

A local development platform for simulating bank-script failures and evaluating future AI-assisted repairs against a mock bank and synthetic fixtures. The simulator targets Java 21. The AI platform targets Python 3.12 and will use LangGraph.

Component 2 (Mock Bank) and Component 3 (Java Bank Script) are complete. The NGWI Simulator is the next component. See [Architecture](docs/architecture.md) for module boundaries and the intended run flow.

## Local prerequisites

- JDK 21 for the bank script, simulator, and Hint SDK. Use the Maven Wrapper to run the pinned Maven version.
- Python 3.12 and uv for the AI platform and mock bank. uv can select an existing Python 3.12 installation even when it is absent from `PATH`.
- Git for version control.
- Docker with Compose and Node.js for future local services and dashboard development.

## Component 2 · Mock Bank

Mock Bank is a standalone FastAPI service managed with uv on Python 3.12. It provides a local website for exercising login, account extraction, transaction extraction, and selector changes against synthetic data. The service uses Jinja2 for both layouts and signed, one-hour cookies for authenticated routes. Frozen account and transaction fixtures use `Decimal` for USD amounts. The standalone Java bank script uses the service over HTTP. Mock Bank owns the website, session validation, and synthetic data.

### Start Mock Bank

From the repository root, run:

```sh
cd mock-bank
export MOCK_BANK_SESSION_SECRET="$(uv run --locked --no-dev python -c 'import secrets; print(secrets.token_urlsafe(32))')"
uv run --locked --no-dev uvicorn app.main:app --host 127.0.0.1 --port 8081 --workers 1 --no-proxy-headers
```

Open `http://127.0.0.1:8081/login`. The synthetic demo username is `demo_user` and the password is `demo_password`. The session signing secret comes from the environment. Keep it out of Git.

### Endpoints

- `GET /health` returns `{"status":"UP","service":"mock-bank"}`.
- `GET /login` renders the active login page.
- `POST /login` accepts the `username` and `password` form fields. Successful login sets the signed cookie and returns HTTP 303 to `/accounts`. Invalid or missing credentials return 401. Valid credentials with no signing secret return 503.
- `GET /accounts` shows the two synthetic accounts and their total balance. `GET /accounts/{account_id}/transactions` shows the selected account and its five newest-first transactions. Both routes redirect unauthenticated requests to `/login` with HTTP 303. An authenticated request for an unknown account's transactions returns 404.
- `GET /admin/layout` returns the active version. `PUT /admin/layout` accepts `{"version":"v1"}` or `{"version":"v2"}` and returns the active version. Invalid input returns 422 and leaves the state intact. A disallowed client address or Host header returns 403.

### Switch layouts at runtime

V1 is the default and uses the green layout with a transactions table. V2 uses the blue layout with account cards, an activity list, and different HTML selectors. Switching affects subsequent page requests and preserves existing sessions, URLs, and banking data.

```sh
curl --fail --silent --show-error http://127.0.0.1:8081/admin/layout
curl --fail --silent --show-error -X PUT -H 'Content-Type: application/json' \
  -d '{"version":"v2"}' http://127.0.0.1:8081/admin/layout
curl --fail --silent --show-error -X PUT -H 'Content-Type: application/json' \
  -d '{"version":"v1"}' http://127.0.0.1:8081/admin/layout
```

Admin requests require a loopback client and a Host of `localhost`, `127.0.0.1`, or `[::1]`, optionally with a valid port. Reverse proxies must exclude `/admin/layout`. See the [Mock Bank README](mock-bank/README.md#layout-v1-to-v2-selectors) for the full selector mapping.

### Validation

From the repository root, verify the Maven reactor with Java 21 and check the AI platform scaffold:

```sh
./mvnw clean verify
uv sync --dry-run --no-python-downloads --project ai-platform
```

Run the Mock Bank checks from its module directory:

```sh
cd mock-bank
uv lock --check
uv run --locked pytest -W error
```

Component 2 completion validation on Python 3.12.12 passed with **71 tests and zero warnings**. The suite covers authentication, session continuity, both layouts, synthetic data, admin validation, and concurrent layout access.

### Known simulator limitations

- Mock Bank serves one synthetic user and fixed, read-only account and transaction fixtures.
- The active layout is shared within a single worker. Run switching scenarios sequentially or use separate Mock Bank processes on different loopback ports. Restarting the server resets the layout to V1.
- The standalone Java bank script has cross-language integration tests against Mock Bank. The NGWI Simulator remains a Maven scaffold.

## Component 3 · Java Bank Script

Component 3 is complete. The Java 21 modules are built as separate JARs in the root Maven reactor.

- `bank-scripts/bank-script-api` defines the execution interface, configuration, immutable banking snapshots, and structured failures. It has no production dependencies.
- `bank-scripts/mock-bank-v1` implements the interface with Playwright and headless Chromium. Each run owns a fresh browser context and one authenticated session for login, account extraction, and transaction extraction. The CLI uses the same runner. Browser lifecycle, credentials, cookies, and navigation authorization are handled inside the implementation.

### Build and run

Start [Mock Bank](#start-mock-bank) in a separate terminal. With JDK 21 selected, run these commands from the repository root. The Chromium installation matches the pinned Playwright version and is needed once per installation.

```sh
./mvnw -q -pl bank-scripts/mock-bank-v1 -am install
./mvnw -q -pl bank-scripts/mock-bank-v1 exec:java \
  -Dexec.mainClass=com.microsoft.playwright.CLI -Dexec.args="install chromium"
```

Set `MOCK_BANK_BASE_URL`, `MOCK_BANK_USERNAME`, and `MOCK_BANK_PASSWORD` for the CLI. The optional `MOCK_BANK_LAUNCH_TIMEOUT_MS`, `MOCK_BANK_NAVIGATION_TIMEOUT_MS`, and `MOCK_BANK_SELECTOR_TIMEOUT_MS` default to 30000, 10000, and 3000 milliseconds. Each accepts an integer from 1 through 120000.

```sh
export MOCK_BANK_BASE_URL=http://127.0.0.1:8081
export MOCK_BANK_USERNAME=demo_user
export MOCK_BANK_PASSWORD=demo_password
./mvnw -q -Dstyle.color=never -pl bank-scripts/mock-bank-v1 exec:exec@mock-bank-script
```

The Java CLI returns exit code 0 and writes one complete snapshot as JSON to stdout. It writes a diagnostic to stderr and exits 1 on execution failure or 2 on invalid configuration. Maven may add its own failure output and exit status. The CLI and direct Java execution reject unsafe Playwright logging settings described in the [module README](bank-scripts/mock-bank-v1/README.md#playwright-debug-logging).

### Supported Java API

Use `MockBankV1Script` through the `BankScript` interface. NGWI will use this execution contract.

```java
BankSnapshot run(BankScriptConfig config) throws BankScriptException;
```

`BankScriptConfig` takes the base URI, username, password, and launch, navigation, and selector timeouts. A successful run returns a complete, immutable `BankSnapshot` with ordered accounts and transactions. Monetary values use `BigDecimal`, dates use `LocalDate`, and currencies use `Currency`. The runner returns either a complete snapshot or a failure.

### Structured failures

Execution diagnostics carry `bankId`, `scriptVersion`, `operation`, `selector`, `failureReason`, and `safePagePath`. The selector and path may be null. The path is root-relative and excludes query strings and fragments. Extraction uses `GET_ACCOUNTS` and `GET_TRANSACTIONS` as the canonical operation names.

Starting a new run in V2 produces this login diagnostic.

```json
{"bankId":"mock-bank","scriptVersion":"v1","operation":"LOGIN","selector":"#loginForm","failureReason":"SELECTOR_MISMATCH","safePagePath":"/login"}
```

If the layout changes at the accounts or transactions stage, the V1 extractors can report `SELECTOR_MISMATCH` at `#accountsList` or `#transactionsTable`, respectively. Browser failures are reported as startup or navigation failures, and timeout diagnostics use `TIMEOUT`. If cleanup alone fails, the operation is `CLEANUP` and the reason is `CLEANUP_FAILED`. If execution already failed, the primary diagnostic retains its operation and reason. The optional `cleanupFailures` field lists affected resource types only.

### Test V1 success, V2 failure, and V1 recovery

Run the following sequentially against the same dedicated Mock Bank instance. Each CLI invocation starts a fresh browser session. The V2 invocation is expected to fail. Run the final V1 switch even if a check fails.

```sh
set_layout() {
  curl --fail --silent --show-error -X PUT -H 'Content-Type: application/json' \
    -d "{\"version\":\"$1\"}" "$MOCK_BANK_BASE_URL/admin/layout"
}
run_script() {
  ./mvnw -q -Dstyle.color=never -pl bank-scripts/mock-bank-v1 exec:exec@mock-bank-script
}

set_layout v1
run_script
set_layout v2
run_script
set_layout v1
run_script
```

Both V1 runs should return two accounts, ten transactions in total, and a total balance of `32950.50 USD`. The V2 run should return a nonzero exit status with the `LOGIN / SELECTOR_MISMATCH` diagnostic shown above.

The automated suite also checks layout changes during extraction, session isolation, and browser cleanup. With the dedicated Mock Bank running and the matching Chromium installed, run the full reactor from the repository root.

```sh
MOCK_BANK_IT_BASE_URL=http://127.0.0.1:8081 ./mvnw -Pmock-bank-it clean verify
```

On macOS, an unset or empty `PLAYWRIGHT_BROWSERS_PATH` uses Playwright's default cache at `~/Library/Caches/ms-playwright`. To use a custom cache, set the same absolute `PLAYWRIGHT_BROWSERS_PATH` for installation and testing. The pinned driver resolves relative paths against `INIT_CWD` when set, and otherwise against the current working directory. Maven commands can run in different module directories, so an absolute path is easier to share.

The special value `PLAYWRIGHT_BROWSERS_PATH=0` uses `package/.local-browsers` inside the driver's installation. The cache must persist across JVMs. The worker fixture passes its absolute location to the driver loaded from the verified bundle. With the pinned Playwright CLI, run `install-driver` into a directory you own, set `PLAYWRIGHT_DRIVER_DIR` to its absolute path, then run the Chromium installation command and the tests with both variables set. The worker tests report the expected path and pinned revision if the headless shell is missing.

Component 3 validation passed with **110 Java unit tests, 63 Java integration tests, and 71 Mock Bank Python tests**. The Python suite above ran with warnings treated as errors.

### Limitations deferred to Component 4

- Playwright driver creation, browser context and page creation, and synchronous cleanup can outlast the configured timeouts. The NGWI Simulator will enforce an overall deadline and run scripts in isolated worker processes.
- An abrupt driver pipe failure can write a raw I/O stack trace directly to stderr. Isolated workers will manage stdout and stderr separately from structured results.
- Chromium inherits Playwright's default of disabled sandboxing. Sandbox support still needs verification on the NGWI deployment platform.
- The navigation guard protects top-level navigation on the script's login, accounts, and transaction pages. Subresources and separate popups are outside its scope. Use the standalone script with a trusted, dedicated Mock Bank instance.
