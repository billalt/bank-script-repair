# Bank Script Repair

A local proof of concept for learning and demonstrating how an AI agent investigates bank-script failures and produces Java repairs against a mock bank. The simulator uses Java 21. The AI platform uses Python 3.12 and LangGraph. The stack runs locally on synthetic data, with an explicitly enabled model provider for real-model experiments. Production deployment is outside the project scope.

The NGWI Simulator runs the versioned Java bank script in an isolated Docker worker. HintSDK collects sanitized evidence, and the investigation worker begins from a durable, verified evidence packet; the first structured assessment can submit grounded findings or abstain without spending turns fetching evidence already collected. Incident Manager prepares a verified, source-pinned coding package with accepted findings, Java excerpts, repair and test requirements, and authorized editable files. The coding worker makes one model call and returns either a cited patch or a concrete abstention. Incident Manager constructs the diff from pinned originals and routes abstention requirements back to the accepted investigation. Operators may explicitly retry eligible terminal coding attempts without rerunning accepted investigation findings. C11.3 functional POC scenarios include single-selector, multi-file, pagination repairs, and appropriate abstention. C12 validates candidate diffs with Java 21, Maven, and independent Mock Bank checks. C13 supports human review, approval, revalidation, and opt-in GitHub pull requests. [Architecture](docs/architecture.md#c117--coding-task-handoff-and-recovery) · [Project roadmap](docs/progress.md)

The Coding Agent edits pinned application Java only. The package records evidence-backed resolution of typed investigation requirements before coding can reserve a model call. The selector validation profile supplies a reviewed test companion which is checked against the original test digest and shown as part of the review bundle. Validation verifies fresh test reports for the selector-only and native-login environments. Run `./run.sh validation test` for the worker tests or `./run.sh validation reference <pinned-manifest> <java-image>` for the application-only reference proof.

## Local prerequisites

- JDK 21 for the bank script, simulator, and Hint SDK. Use the Maven Wrapper to run the pinned Maven version.
- Python 3.12 and uv for the AI platform and mock bank. uv can select an existing Python 3.12 installation even when it is absent from `PATH`.
- Git for version control.
- Node.js and npm for the dashboard. Install the dashboard test dependencies with `npm ci --prefix dashboard`.
- A local Docker engine with Linux ARM64 support on a Unix socket for NGWI workers. The managed Docker Compose stack runs Redis, PostgreSQL, MinIO, and Kafka on loopback.

## Run the POC

```sh
./run.sh help
./run.sh up
./run.sh status
./run.sh logs incident
./run.sh restart
./run.sh test
./run.sh down
./run.sh demo
./run.sh dashboard up
./run.sh dashboard credentials
./run.sh report <incident-uuid>
./run.sh report <incident-uuid> --markdown
./run.sh reporting test
./run.sh investigation test
./run.sh investigation transport-test
```

The lifecycle and smoke-test commands use `dev.sh`. The demo owns a separate synthetic stack and can run without starting the managed stack. Run it from local `main` with the bank script, SDK, and Maven inputs matching that revision. The demo checks the original extraction, reproduces a selector failure, follows Kafka evidence through incident creation, runs both LangGraph agents, validates and revalidates the saved patch, and approves only its synthetic candidate before publishing it to a disposable local Git remote. C15 indexes that approved repair and verifies that both agents see it as advisory context for a second incident while citing their own evidence. Each demo saves a JSON report under `.local/ngwi-test-*/demo-report.json`, restores the demo bank layout, and stops its services. Docker volumes and historical reports are retained.

The default demo uses deterministic model responses and makes zero paid calls. It exercises C16 by obtaining JSON, timeline, usage, and Markdown from the running Incident Manager using persisted workflow rows, then verifies C17 in a real Playwright browser against the same records. It reviews and approves the synthetic candidate, verifies simulated publication, and downloads the actual incident report. JSON, Markdown and browser screenshots are stored in each ignored `.local/ngwi-test-*/` directory. To opt in to the configured OpenAI models, supply `OPENAI_API_KEY` privately and set `DEMO_AI_BUDGET_MICRO` to a cap in USD millionths, up to `1120000` ($1.12), then run `./run.sh demo --live-ai`. The demo prints the cap before starting. `AI_INVESTIGATION_MODEL` and `AI_JAVA_REPAIR_MODEL` default to GPT-6.2 Sol with low reasoning effort. Investigation allows up to ten calls per job. Coding allows one. GitHub publication is simulated in both modes.

### React dashboard

`./run.sh dashboard up` starts the managed applications and the loopback dashboard gateway, then prints its URL. Retrieve local sign-in passwords explicitly with `./run.sh dashboard credentials`; the backend tokens remain private to the gateway. `./run.sh dashboard test` runs focused frontend/gateway checks and a production build. The full `./run.sh demo` includes actual browser verification of persisted incidents and review actions. The polished incident detail uses tabs, structured findings, grouped historical retrieval, and unified/side-by-side Java diffs. See the [dashboard runbook](dashboard/README.md) for pages, role permissions, security boundaries, and local screenshots.

### Incident and repair reports

Reporting is an authenticated, read-only projection in Incident Manager. The managed local stack enables it and generates a distinct operator token in the mode-0600 `.local/dev/environment.json`; `./run.sh report <incident-uuid>` reads that token securely and retrieves JSON. Add `--markdown` to export a deterministic Markdown report. For a separately configured Incident Manager, enable `INCIDENT_REPORTING_ENABLED=true` and set the existing `INCIDENT_INVESTIGATION_OPERATOR_TOKEN`. Use `./run.sh reporting test` for focused API and managed PostgreSQL checks. See [reporting API and semantics](incident-manager/README.md#incident-and-repair-reporting).

### Historical repair knowledge

```sh
./run.sh knowledge prepare  # Download the pinned local model and optional CPU dependencies
./run.sh knowledge smoke    # Run the full synthetic demo with local embeddings and fake LLMs
./run.sh knowledge test     # Run focused integration checks on an isolated pgvector database
```

Default `./run.sh demo` uses deterministic embeddings and needs no model download. The local model runs offline after preparation. The `--live-ai` demonstration retains its original investigation and coding budget. C15 is exercised by the default demo and `knowledge smoke`. For an explicitly configured C11.2/C11.3 worker and Incident Manager, the one-shot `./run.sh knowledge index` reconciles committed approvals without using an LLM. See the [Incident Manager runbook](incident-manager/README.md#historical-repair-knowledge) for configuration.

In incident details, **Historical Knowledge** shows retrieval scores and embedding provenance separately from per-turn prompt inclusion. It reports the measured input, context cap, and exclusion reasons. Repairs shown as included were supplied as advisory context. Earlier turns may have retrieval records with no prompt allocation record. The offline demo checks both agents' serialized requests and the persisted audit.

`./run.sh accounts test` runs the accounts-only layout switch, evidence-to-package handoff, and independent account record checks in an isolated offline stack. The Mock Bank **Accounts** layout uses the baseline login and transaction templates. It is available in the dashboard to an operator. Use `DEV_MANUAL_WORKFLOW=true ./run.sh up --live-ai` for a controlled live test that admits each AI stage through the operator API. The normal automatic workflow remains the default.

Accounts readiness compares verified captures and checks a managed proof from the reviewed synthetic fixture. The proof keeps account values and link targets out of the model input. Missing or incompatible parser evidence blocks coding before model dispatch.

The Mock Bank **Transactions** layout changes only the transaction table ID. `./run.sh transactions test` exercises the original script failure, prepared investigation, one-call coding, independent validation, simulated publication, MiniLM indexing and retrieval, and C19 telemetry in a disposable offline stack. It uses the prepared local MiniLM model and deterministic LLM responses. [Transaction repair runbook](docs/local-interactive-runbook.md#transaction-page-repair)

The transaction regression includes a verified citation spanning the original table selector and its Java alias. `./run.sh investigation replay-package` reconstructs a package from a private saved investigation and its pinned evidence for offline verification. [Coding task handoff](docs/architecture.md#c117--coding-task-handoff-and-recovery)

For an isolated interactive live OpenAI run, use the exact model-directory and private key setup in the [dashboard runbook](dashboard/README.md#isolated-interactive-openai-test). `INCIDENT_EMBEDDING_DIR` must point directly to the pinned model revision directory; the default offline mode continues to use deterministic fake embeddings.

`./run.sh investigation test` runs focused investigation and coding contract tests, the production Responses API request over a mock HTTP transport, single-dispatch coding, investigation corrections, fenced recovery, durable abstention handoff, dashboard retry controls, managed source discovery and shared budget checks, and isolated PostgreSQL/Kafka retry integration. Incident Manager prepares and verifies an immutable coding task package before reserving a model turn. Each candidate binds to the package digest. The offline demo checks that the prepared package supports a first-turn patch and carries the result through validation, reviewer approval, simulated publication, and indexing. Both agents retain the 16,000-unit context cap. Coding allows one reservation per attempt. The combined rolling AI reservation ceiling is checked transactionally against both persisted agent ledgers. These tests do not contact a model provider. Docker-backed tests require the local daemon; failures are reported rather than treated as passed.

`./run.sh investigation transport-test` reclaims a coding job with a committed legacy receipt larger than 8,192 bytes. The worker reads the durable history without executing the legacy action or making another reservation.

The default `./run.sh demo` requires a ready package with form-flow source, helper declarations, affected tests, and the verified validation-fixture scope. It checks that coding submits a patch in one call and carries the candidate through independent Java validation, reviewer approval, simulated publication, indexing, and reporting.

Investigation now persists a deterministic, citation-grade evidence packet before the first model dispatch. It collects bounded runtime signals, pinned source ranges, sanitized failure/baseline snapshots and provenance. The agent can request additional read-only resolution of Java symbols within the pinned authorized source tree. See [evidence collection and resolution](docs/architecture.md#c113-deterministic-evidence-collection-and-source-resolution).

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

On an ARM64 Mac with Docker Desktop running, Java 21 on PATH, Python 3.9 or later, uv, and OpenSSL 3, run this from the checkout:

```sh
./dev.sh up
./dev.sh status
./dev.sh logs ngwi
./dev.sh test
./dev.sh down
```

`up` starts Redis, PostgreSQL, MinIO, and Kafka, provisions a private bucket and restricted storage credentials, publishes the Mock Bank V1 bundle, and starts Mock Bank over verified HTTPS, Snapshot Service, NGWI, and Incident Manager. It enables Redis sampling and asynchronous HTTP delivery in NGWI, plus Kafka ingestion and outbox publishing in Snapshot Service. `up --rebuild` forces Java and worker image builds. `restart` stops and starts the owned services. `logs` shows recent host logs by default and accepts `setup`, `bank`, `snapshot`, `ngwi`, `redis`, `postgres`, `minio`, `kafka`, or `incident`.

The build cache tracks Snapshot Service, NGWI, Incident Manager, the worker Docker context, and the bank script bundle separately. Maven may rebuild shared modules in the selected reactor. Only the affected outputs are promoted, and local cache hits verify the service JARs, Docker context and image IDs, and published script revision. Publishing a new script revision takes effect on the next run without restarting NGWI. MinIO startup validates the private bucket and restricted credentials and initializes resources only when confirmed missing. An unchanged Python environment passes uv's locked check without a synchronization run. The base and TLS worker image tags are scoped to the Compose project, so a smoke build leaves the managed stack's image pins intact.

The default Compose project is `ngwi-dev` and private state lives under `.local/dev`. Default loopback ports are 18080 for NGWI, 18081 for HTTPS Mock Bank, 18082 for Snapshot Service, 16380 for Redis, 15433 for PostgreSQL, 29000/29001 for MinIO S3/console, 19092 for Kafka, and 18083 for Incident Manager. Set `DEV_NGWI_PORT`, `DEV_BANK_PORT`, `DEV_SNAPSHOT_PORT`, `DEV_REDIS_PORT`, `SNAPSHOT_DB_PORT`, `SNAPSHOT_MINIO_PORT`, `SNAPSHOT_MINIO_CONSOLE_PORT`, `SNAPSHOT_KAFKA_PORT`, or `DEV_INCIDENT_PORT` before first startup. The selected ports are persisted. To use a separate stack, choose both a unique `DEV_PROJECT` and an ignored state directory with `DEV_STATE_DIR`. Keep ports distinct. Compose recreates owned service containers when their configuration changes. Before recreation, the orchestrator checks ownership, persisted credentials, named volume mappings, and loopback bindings. It stops if those checks fail. Keep the state directory with its Docker volumes. If a step fails, inspect `./dev.sh logs setup` and the named service log, then rerun `./dev.sh up`. If a host service survives loss of its ownership helper, the orchestrator refuses to stop it or reuse its occupied port.

The public development CA is at `.local/dev/tls/ca.crt`. Private keys and credentials stay in the private state directory. The worker image includes only the public CA. For direct Mock Bank requests use `curl --cacert .local/dev/tls/ca.crt https://127.0.0.1:18081/admin/layout`. The orchestrator does not install Keychain trust.

`test` starts a separate project with ephemeral port assignments and a fresh Redis namespace, database, and bucket. It checks V1 results and stored evidence, exercises the V2 selector failure, downloads failure evidence, restores V1, and verifies storage of a synthetic Kafka observation before shutdown. Teardown stops the isolated services and releases their Docker networks while retaining the test state and named volumes for inspection. If Docker exhausts its default network address pools, the smoke test can reclaim idle, ownership-verified worker networks from earlier smoke runs and retry startup once. The smoke test allows a bounded retry for success evidence because the first Redis reservation can time out during connection setup. Normal `up` does not switch layouts or submit banking runs.

### Publish to the managed local stack

Use `./dev.sh up` to build and publish the script from this checkout. To publish only Mock Bank V1 to an initialized stack, run these commands from the checkout root after any running `dev.sh up` or `dev.sh test` build finishes. Use the same `DEV_STATE_DIR` as the target stack.

```sh
state_dir="${DEV_STATE_DIR:-.local/dev}"
test -f "$state_dir/ngwi.properties" && test -f "$state_dir/catalog.json" &&
./mvnw -pl bank-scripts/mock-bank-v1 -am -Partifact-bundle -Dmaven.test.skip=true \
  -Dproject.build.outputTimestamp=2020-01-01T00:00:00Z clean package &&
python3 -B infrastructure/local/artifact.py publish \
  bank-scripts/mock-bank-v1/target/artifact-bundle "$state_dir/artifacts" "$state_dir/catalog.json"
```

The publisher verifies the bundle, creates an immutable digest-named revision, and atomically updates the managed catalog. Build the bundle against the same shared API and worker release used by the running stack. NGWI resolves the updated catalog on its next request. The next `./dev.sh up` reconciles the catalog with the checkout's bundle. For manual service configuration, see the [worker guide](infrastructure/ngwi-worker/README.md) and [Snapshot Service guide](snapshot-service/README.md).

### Call the API

```sh
curl -fsS http://127.0.0.1:18080/actuator/health
curl -fsS http://127.0.0.1:18080/api/v1/scripts
curl -i -H 'Content-Type: application/json' \
  -d '{"bankId":"mock-bank","scriptVersion":"v1"}' http://127.0.0.1:18080/api/v1/runs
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

Component 7 is complete. [`./dev.sh up`](#start-ngwi-locally) prepares the managed local stack, and `./dev.sh test` exercises it in a separate Compose project. The final Step 7.5 gate passed **20 focused automation tests**, **573 full-regression tests** with zero failures or skips, and the live smoke test. Manual verification confirmed artifact hot reload without an NGWI restart, worker image reuse after a smoke run, and preservation of existing evidence through a controlled restart. See the [completed checkpoint](docs/progress.md#completed-checkpoint--step-75).

The developer workflow targets ARM64 Docker Desktop. Each project builds its initial worker images and then reuses verified image IDs while inputs remain unchanged. Keep the private state directory with its named volumes. Smoke tests remove their bridges but retain state and named volumes for inspection. The pinned MinIO Community image is for isolated synthetic testing. Persistence was verified through a controlled restart. Physical power-loss recovery and Redis failover remain unverified.

For full regression coverage, enable the storage tests and worker-to-storage case using the [snapshot service test guide](snapshot-service/README.md#focused-acceptance) and supply the [Redis acceptance settings](infrastructure/README.md#redis-sampling) to Maven.

## Interactive local workflow

`./run.sh up` starts the complete local stack and returns once its services and durable workers are ready. It enables Kafka-backed ordered evidence, reuses the synthetic `mock-bank/v1` artifact authorized by the Activation Ledger, and continuously runs the existing investigation, Java repair, C12 validation, C15 knowledge reconciliation, and simulated C13 publisher workers. Platform rebuilds store a new immutable artifact candidate without selecting or activating it. Startup does not run the script, change Mock Bank layout, execute the automated demo, approve a candidate, or activate a bank script.

The default is deterministic **offline** mode with zero paid LLM or embedding calls and no durable inference reservations for fake dispatches. The dashboard operator can run the registered script against V1, switch the synthetic layout to V2, and run it again. Persisted failure evidence then flows through incident creation and the workers until a validated candidate appears for an explicit reviewer decision. The offline model fixture supports the documented login-selector scenario, including the verified form children, and reports bounded unsupported outcomes for other conditions instead of fabricating patches.

An operator can explicitly retry the latest eligible investigation attempt from the incident's **Investigation** tab. Eligible attempts include `EXPIRED`, `ABSTAINED`, specific recoverable blocked reasons such as `CONTEXT_LIMIT`, and bounded legacy `WORKER_LIMIT` records. Each retry is a single successor in a linear history; Incident Manager preserves prior results, rechecks incident evidence, source provenance and activation, and queues a new idempotent attempt through the existing budgeted workers. Validated candidates remain in the reviewer queue and are never approved automatically.

```sh
./run.sh up
./run.sh dashboard credentials
./run.sh status
./run.sh logs knowledge
./run.sh down
```

Changing the active bank artifact is a separate operator action. Inspect the candidate digest in the managed artifact store, then run `./run.sh script activate --revision <full-sha256-digest>`. The command verifies the artifact, its source attestation and current activation epoch before staging and confirming the ledger transition. Normal startup and restart never perform that transition.

Open the dashboard URL printed by startup (default `http://127.0.0.1:18084`). For a paid, explicit OpenAI mode, privately configure `OPENAI_API_KEY` and a bounded `LOCAL_AI_BUDGET_MICRO`, then run `LOCAL_AI_BUDGET_MICRO=1120000 ./run.sh up --live-ai`. Live mode preserves the existing provider, default GPT-6.2 Sol low-reasoning configuration, and durable spend controls; it never falls back to fake mode. Git publication remains local and simulated in both modes. See the [interactive runbook](docs/local-interactive-runbook.md) for layout switching, review, operation and limitations.

## Component 8 · Kafka delivery

NGWI supports opt-in Kafka delivery with a bounded, failure-first disk spool. Snapshot Service advances input offsets after durable storage or an acknowledged dead-letter event. Its transactional outbox publishes stored receipts and metadata-only failure events. NGWI uses matching storage receipts to finalize Redis cooldowns. The operator redrive command replays validated observations whose original records remain in Kafka retention. [Kafka setup and operations](snapshot-service/README.md#kafka-intake-and-outbox)

Gate 4 exercised the 15,000-bank workload and passed 621 regression tests plus the managed smoke test. The local benchmark used one broker. Multi-broker resilience, Redis failover, and physical power-loss recovery remain unverified. [Benchmark and production estimates](docs/architecture.md#gate-4-measurements)

## Component 9 · Incident management

Component 9 adds durable incident intake, operator-controlled artifact activation, and read-only diagnosis. Gate 4 verified the 15,000-bank intake workload, 644 regression tests, and the managed banking and diagnosis smoke test. Sustained diagnosis capacity, multi-broker failover, and coordinated restores still need production verification. [Incident Manager setup and recovery](incident-manager/README.md) · [Measured results](docs/architecture.md#gate-4-measured-results)

### Operational identifiers

The dashboard displays permanent IDs such as `INC000000001`, `REP000000001`,
and `RUN000000001`. Search Incidents by any complete operational ID or UUID to
find the related incident. Incident reports can also be exported with
`./run.sh report INC000000001 --markdown`. The dashboard retains UUIDs in
technical details and tooltips, and existing UUID API clients continue to work.

Run `./run.sh operational-ids test` for the isolated PostgreSQL migration,
concurrency, and restart checks. The default paid-call-free demo checks all seven
ID types and dashboard navigation as part of its existing stages.

### Local observability

Use `./run.sh up --observability` to start the optional Collector, Prometheus,
Grafana, and Jaeger services. `./run.sh demo --observability` verifies the
telemetry with the offline fixture workflow. The local guide lists endpoints,
lifecycle commands, and measured container usage. [Local observability](docs/observability.md)

Transaction coding requests carry the reviewed operation, failure reason and exact diagnostic selector for each transaction failure scenario. Verify the serialized request and independent validation together with `./run.sh transactions test`.

### GitHub repair publication

Managed stacks default to `SIMULATED` publication. Set `DEV_PUBLICATION_MODE=GITHUB`, `DEV_GITHUB_REPOSITORY=OWNER/REPO` and `DEV_GITHUB_TOKEN_FILE` when starting an authorized GitHub publisher. The reviewer must confirm the repository and exact validated candidate in the dashboard. The pull request uses a dedicated branch at the pinned revision. Run `./run.sh publication test` and `./run.sh publication integration-test` to verify the publisher offline. [Configuration and REP000000005 review steps](docs/local-interactive-runbook.md#publish-rep000000005-after-authorization)

### Failure triage and repair eligibility

The incident dashboard shows the verified classification, repair eligibility, the blocking reason, the investigation outcome and an operator action. The workflow admits only reviewed selector mismatches with verified changed structure, consistent evidence pins and prepared source. The existing agents verify operation-specific captures and source before reserving model work. Authentication and worker infrastructure failures stay in operational triage. Generic navigation errors and timeouts stay unknown when their cause is unverified.

Run `./run.sh classification test` for focused checks and `./run.sh classification integration-test` for the full offline, observable demo with negative controls. `./run.sh accounts test` and `./run.sh transactions test` exercise the other supported selector repairs.
