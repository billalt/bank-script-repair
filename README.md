# Bank Script Repair

A local development platform for simulating bank-script failures and evaluating future AI-assisted repairs against a mock bank and synthetic fixtures. The simulator targets Java 21. The AI platform targets Python 3.12 and will use LangGraph.

Components 1–6 are complete. The NGWI Simulator runs the versioned Java bank script in an isolated Docker worker against the synthetic Mock Bank. HintSDK can collect sanitized HTML evidence, and simulators can coordinate success sampling through Redis. See the [architecture](docs/architecture.md) and [project progress](docs/progress.md).

## Local prerequisites

- JDK 21 for the bank script, simulator, and Hint SDK. Use the Maven Wrapper to run the pinned Maven version.
- Python 3.12 and uv for the AI platform and mock bank. uv can select an existing Python 3.12 installation even when it is absent from `PATH`.
- Git for version control.
- A local Docker engine with Linux ARM64 support on a Unix socket for NGWI workers. Docker Compose runs the optional local Redis service.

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

### Mock Bank limitations

- Mock Bank serves one synthetic user and fixed, read-only account and transaction fixtures.
- The active layout is shared within a single worker. Run switching scenarios sequentially or use separate Mock Bank processes on different loopback ports. Restarting the server resets the layout to V1.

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

Use `MockBankV1Script` through the `BankScript` interface. NGWI uses this same execution contract.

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

### Standalone CLI limitations

- Playwright startup and synchronous cleanup can outlast the standalone timeouts. An abrupt driver pipe failure can write a raw trace to stderr.
- The standalone CLI uses Playwright's default Chromium sandbox setting. NGWI enables and tests Chromium's renderer sandbox in its Docker worker.
- The navigation guard protects top-level navigation on the script's login, accounts, and transaction pages. Subresources and separate popups are outside its scope. Use the standalone script with a trusted, dedicated Mock Bank instance.

## Component 4 · NGWI Simulator

`ngwi-simulator` owns the REST API, script catalog, admission, and Docker lifecycle. `ngwi-worker` verifies and loads the selected artifact and executes it using the shared `bank-script-api`. Each admitted run gets its own non-root container with private PID and IPC namespaces and sandboxed Chromium. The simulator supplies credentials through the private worker exchange and returns a snapshot or structured failure after cleanup handling.

### Start NGWI locally

1. Start a dedicated Mock Bank over HTTPS on an address reachable from the worker network. The certificate must match the hostname used by the container. On Docker Desktop, that hostname can be `host.docker.internal`. With a development CA, use a test-only worker image that trusts the public CA certificate. Keep the server key on the host. See the [Docker worker guide](infrastructure/ngwi-worker/README.md).

   ```sh
   cd mock-bank
   export MOCK_BANK_SESSION_SECRET="$(uv run --locked --no-dev python -c 'import secrets; print(secrets.token_urlsafe(32))')"
   uv run --locked --no-dev uvicorn app.main:app --host 127.0.0.1 --port 8081 \
     --workers 1 --no-proxy-headers \
     --ssl-certfile /absolute/path/to/server.crt --ssl-keyfile /absolute/path/to/server.key
   ```

   The loopback bind shown is for Docker Desktop. On a native Linux host, choose a test address reachable from the dedicated bridge. Keep `/admin/layout` on the loopback interface and out of reverse proxy routes.

2. Build the pinned worker image and create the Docker bridge using the [worker build commands](infrastructure/ngwi-worker/README.md#docker-worker). From the repository root, publish the Mock Bank script bundle and copy the example catalog on a first run.

   ```sh
   bundle="$PWD/.local/artifacts/mock-bank/v1/example-1"
   mkdir -p "$bundle/lib"
   ./mvnw -pl bank-scripts/mock-bank-v1 -am -DskipTests install
   ./mvnw -pl bank-scripts/mock-bank-v1 \
     org.apache.maven.plugins:maven-dependency-plugin:3.10.0:copy-dependencies \
     -DincludeScope=runtime -DexcludeArtifactIds=bank-script-api -DoutputDirectory="$bundle/lib"
   cp bank-scripts/mock-bank-v1/target/mock-bank-v1-0.1.0-SNAPSHOT.jar "$bundle/"
   (cd "$bundle" && shasum -a 256 mock-bank-v1-0.1.0-SNAPSHOT.jar lib/*.jar > bundle.sha256)
   shasum -a 256 "$bundle/bundle.sha256"
   cp ngwi-simulator/config/bank-scripts.example.json .local/catalog.json
   ```

   On Linux, `sha256sum` can replace `shasum -a 256`. Set `artifactDigest` in `.local/catalog.json` to the hash printed for `bundle.sha256`. Publish subsequent revisions to new directories.

3. Copy the [Spring settings example](infrastructure/ngwi-worker/README.md#configure-the-simulator-http-api) into `.local/ngwi.properties` and set the absolute paths, image ID, and worker-reachable bank URL. Point the catalog and artifact root at `.local/catalog.json` and `.local/artifacts`. Supply `NGWI_BANK_USERNAME` and `NGWI_BANK_PASSWORD` in the simulator's environment using the synthetic demo account. Start the simulator from the repository root.

   ```sh
   ./mvnw -pl ngwi-simulator -am -DskipTests package
   java -jar ngwi-simulator/target/ngwi-simulator-0.1.0-SNAPSHOT.jar \
     --spring.config.additional-location="file:$PWD/.local/ngwi.properties"
   ```

### Call the API

```sh
curl -fsS http://127.0.0.1:8080/actuator/health
curl -fsS http://127.0.0.1:8080/api/v1/scripts
curl -i -H 'Content-Type: application/json' \
  -d '{"bankId":"mock-bank","scriptVersion":"v1"}' http://127.0.0.1:8080/api/v1/runs
```

Omit `scriptVersion` to use the catalog default. Runs are synchronous and HTTP `200` can contain either `SUCCESS` or `SCRIPT_FAILURE`. Read the outcome's `status`. See the [full status mapping](docs/architecture.md#ngwi-rest-api).

### Limits and validation

- Admission defaults to two concurrent runs. Excess requests get HTTP `503` immediately. Each worker defaults to 1536 MiB of memory with no extra swap, two CPUs, 256 PIDs, and 128 MiB of shared memory. The default execution deadline is 45 seconds and the bounded cleanup budget is eight seconds. The [worker guide](infrastructure/ngwi-worker/README.md#configure-the-simulator-http-api) lists the overrides.
- The API is local-only and assumes trusted local users, scripts, and a managed Docker engine. An unresolved container record holds an admission slot until ownership and cleanup can be verified. Docker daemon restart and host power-loss recovery remain unverified.
- Component 4 passed **515 tests** with no failures or skips. See the [Docker acceptance setup](infrastructure/ngwi-worker/README.md#docker-acceptance-tests) and [Component 4 checkpoint](docs/progress.md#completed-checkpoint--step-412).

To repeat the full regression, configure `MOCK_BANK_IT_BASE_URL` for a dedicated local HTTP Mock Bank and the `NGWI_DOCKER_IT_*` settings for a separate HTTPS instance. Both profiles switch layouts.

```sh
./mvnw -Pmock-bank-it,docker-it clean verify
(cd mock-bank && uv run --locked pytest -W error)
```

## Component 5 · HintSDK

HintSDK captures HTML evidence at login, accounts, and transaction operation hooks before the relevant page closes. It captures the login form before navigation to accounts. An isolated Playwright selector strips text, values, URLs, and active content in Chromium. It preserves reviewed selector literals and uses keyed aliases for other eligible tokens. Java validates the sanitized structure and computes its SHA-256 hash.

Evidence is **disabled by default**. Before enabling it, rebuild the worker image and publish the script bundle from the same release as the simulator using the [local setup](#start-ngwi-locally). Update the pinned image ID and catalog digest. Put the following settings in the ignored `.local/ngwi.properties` file. Supply `NGWI_EVIDENCE_ALIAS_KEY` separately as a stable, private 32-byte hex key.

```properties
ngwi.runtime.evidence.enabled=true
ngwi.runtime.evidence.alias-key=${NGWI_EVIDENCE_ALIAS_KEY}
ngwi.runtime.evidence.trusted-selectors=loginForm,sign-in-form,accountsList,transactionsTable
ngwi.runtime.evidence.capture-timeout=100ms
ngwi.runtime.evidence.success-interval=1h
```

Success sampling is independent per bank, script version, artifact digest, and operation. Failures bypass sampling and take priority within the run budget. The worker returns sanitized projections through authenticated IPC. NGWI validates them, verifies container cleanup, and puts accepted snapshots in a bounded in-memory handoff for `RunSupervisor.drainSnapshots()`. REST responses retain their banking payloads.

Capture is best effort. A stalled Playwright driver can consume time the scrape needs, and a crash before result delivery can lose evidence. In-memory sampling and undrained evidence reset on simulator restart. A full handoff can drop a batch. See the [HintSDK architecture](docs/architecture.md#hintsdk-html-evidence).

The final regression passed **532 tests** with no failures or skips, including nine Docker acceptance tests. See the [Component 5 checkpoint](docs/progress.md#completed-checkpoint--component-5).

## Component 6 · Redis distributed snapshot sampling

The in-memory sampler remains the default. To share success sampling across simulator instances, enable [HintSDK evidence](#component-5--hintsdk), start the local Redis service, and add these settings to the ignored `.local/ngwi.properties` file.

```sh
docker compose -f infrastructure/compose.yaml up -d --wait redis
```

```properties
ngwi.runtime.evidence.sampler=redis
ngwi.runtime.evidence.redis.host=127.0.0.1
ngwi.runtime.evidence.redis.port=6380
ngwi.runtime.evidence.redis.namespace=local
ngwi.runtime.evidence.redis.connect-timeout=100ms
ngwi.runtime.evidence.redis.command-timeout=75ms
```

Simulators coordinate when they use the same Redis instance and namespace. Only the simulator connects to Redis. The one-hour default cooldown starts at handoff acceptance in memory mode and at verified storage acknowledgment in storage mode. Redis outages can suppress new success captures. Failure capture remains eligible, and Redis waits share a 150 ms cap within the run deadline.

The pinned standalone service binds to loopback for trusted local use. It uses a persistent AOF volume with `everysec` flushing and a 64 MiB memory ceiling with `noeviction`. Graceful recreation preserves live sampling records. Abrupt power loss, Redis state loss, and failover can allow duplicates. Snapshot delivery and the Redis cooldown update are separate, so a simulator crash can also lose queued evidence while a cooldown survives. See the [Redis architecture](docs/architecture.md#redis-distributed-success-sampling) and [acceptance test setup](infrastructure/README.md#redis-sampling).

The final regression passed **549 tests** with zero failures or skips, including eight real Redis tests and ten Docker acceptance tests. See the [Component 6 checkpoint](docs/progress.md#completed-checkpoint--component-6).

## Component 7 · Snapshot storage

The private snapshot service stores sanitized HTML by content hash in MinIO and observation metadata in PostgreSQL. NGWI can publish through an opt-in, bounded local spool without adding storage I/O to the banking request. The default delivery mode remains in memory. See the [storage setup and simulator configuration](snapshot-service/README.md).

Step 7.4 passed **573 tests** with zero failures or skips, including the real Docker worker, Redis, MinIO, and PostgreSQL suites. For equivalent coverage, enable the storage tests and worker-to-storage case using the settings in the [snapshot service test guide](snapshot-service/README.md#focused-acceptance) and supply the [Redis acceptance settings](infrastructure/README.md#redis-sampling) to the Maven run.

Step 7.5 local end-to-end validation is pending. Physical power-loss recovery remains unverified. The pinned MinIO Community image is for isolated synthetic testing. See the [Component 7 review](docs/progress.md#checkpoint--step-74).

## Component 8 · Kafka delivery plan

Kafka is the approved primary distributed snapshot transport for a 15,000-bank design. Asynchronous producers and idempotent consumers will preserve observation IDs, and consumer offsets will advance after durable storage. The design will cover partitioning, retention, backpressure, retries, and a dead-letter queue. It will preserve Redis token-checked cooldowns, publish failure events reliably after storage, and evaluate the existing spool as a bounded fallback during Kafka outages. See the [approved design direction](docs/architecture.md#component-8--kafka-delivery-plan).
