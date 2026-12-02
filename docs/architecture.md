# Architecture

Bank Script Repair is a local monorepo. The current Java 21 bank script runs standalone against Mock Bank. The planned NGWI Simulator will provide a reproducible runtime for synthetic bank-script failures. A future Python 3.12 repair workflow will use LangGraph to analyze simulator diagnostics and captured snapshots.

## Module responsibilities

- `ngwi-simulator` is a Java 21 Spring Boot application bound to `127.0.0.1:8080`. Its HTTP surface currently consists of the status-only `GET /actuator/health` endpoint. Script execution and process isolation are planned.
- `hintsdk` is the scaffold for future Java hint and diagnostic contracts.
- `bank-scripts/bank-script-api` defines the `BankScript` interface, validated configuration, immutable banking snapshots, and structured failures. It has no production dependencies.
- `bank-scripts/mock-bank-v1` implements the supported NGWI execution contract, `BankScript.run(BankScriptConfig)`, using Playwright and headless Chromium. Each run owns one authenticated session, extracts accounts and transactions using V1 selectors, and returns a complete snapshot or a structured failure. Login and session classes were intentionally made package-private. Extraction, navigation authorization, and cleanup stay inside the implementation. The standalone CLI writes snapshot JSON to stdout or failure JSON to stderr.
- `mock-bank` is a Python 3.12 uv project for the local bank endpoints and synthetic responses used by the simulator and integration tests.
- `ai-platform` owns future LangGraph workflows for analyzing run evidence and proposing script repairs. It consumes evidence through data contracts.
- `snapshot-service` owns the capture, storage, and retrieval of synthetic run snapshots.
- `dashboard` presents run outcomes, evidence, and proposed repairs through local service interfaces.
- `infrastructure` owns local startup and service configuration.
- `integration-tests` verifies behavior across module boundaries using synthetic fixtures.
- `docs` records architecture and development conventions.

## Bank script diagnostics

`GET_ACCOUNTS` and `GET_TRANSACTIONS` are the canonical `BankOperation` values for extraction. The shared enum retains `EXTRACT_ACCOUNTS` and `EXTRACT_TRANSACTIONS` as deprecated values for compatibility. Mock Bank V1 emits the canonical names.

A run that finishes extraction but encounters a cleanup failure returns `CLEANUP` with reason `CLEANUP_FAILED` and produces no snapshot. If a structured script failure already exists, it retains its operation, reason, selector, and safe page path. The Java exception and CLI JSON can carry `cleanupFailures` in either case. It contains resource labels only, such as `PAGE` or `BROWSER_CONTEXT`. The CLI omits this field when no cleanup failure was recorded.

## Component 4 scope

The approved design uses one fresh Java 21 worker JVM per accepted run and an overall monotonic deadline that starts at admission. A bounded concurrency limit rejects excess work. The worker will call `BankScript.run(BankScriptConfig)` and return validated structured results over a private per-run Unix-domain socket. Raw dependency stdout and stderr will be discarded by default. NGWI will log execution status, duration, failure reason, and cleanup outcome without including credentials, cookies, or raw exceptions.

The standalone script bounds Chromium launch, navigation, and selector operations. Driver creation, browser context and page creation, and synchronous shutdown can outlast those timeouts. Playwright can also write directly to stderr if its driver pipe closes unexpectedly. The worker boundary places both the lifecycle deadline and dependency output handling under NGWI's control.

The macOS proof of concept used a temporary Python launcher to register the JVM and Playwright driver group, plus Chromium's separate process group before browser execution. Targeted termination removed the groups after a stuck JVM and after crashes, including a live, detached Chromium with a reparented driver. A separate test browser stayed responsive throughout. No compiled native helper was required.

The proof of concept enabled Chromium sandboxing with the pinned Playwright and Chromium builds on the Apple Silicon test host. The renderer's Seatbelt policy denied a write that the main browser process was allowed to perform. The standalone bank script still uses Playwright's default launch settings. NGWI worker runs must explicitly enable sandboxing and verify it with the production launch path.

The remaining acceptance checks cover the full bank script through the worker, a deadline measured from request admission, cleanup or recovery if the supervisor itself is killed, and process isolation between concurrent runs. Result transport and structured logs must preserve safe diagnostics and exclude credentials and session cookies. The Spring Boot scaffold does not run workers or expose a script execution endpoint.

The current navigation guard covers top-level navigation on the login, accounts, and temporary transaction pages. Subresource requests and separate popups are outside its scope. See the [Mock Bank V1 module README](../bank-scripts/mock-bank-v1/README.md) for startup and runtime details.

## Intended run flow

1. The simulator loads a fixture from `bank-scripts` and executes it against `mock-bank`.
2. It emits diagnostics using `hintsdk` contracts. The snapshot service records the run evidence needed to reproduce the failure.
3. The AI platform consumes run evidence and proposes a change to a synthetic script. The simulator reruns the fixture against the mock bank to assess the proposal.
4. The dashboard displays the original run, proposed repair, and verification outcome.

The root Maven reactor builds `hintsdk`, `ngwi-simulator`, `bank-script-api`, and `mock-bank-v1`. The Maven Wrapper pins Maven, the parent POM pins the build plugins, and Maven Enforcer requires Java 21. The mock bank and AI platform are independent Python 3.12 projects managed with uv. The simulator will reach the mock bank through its local service interface.

The snapshot service, dashboard, and infrastructure can choose their build and runtime tooling when they gain an implementation. Store snapshots and other generated local data under `.local/` when those components are added.
