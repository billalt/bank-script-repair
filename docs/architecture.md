# Architecture

Bank Script Repair is a local monorepo. The current Java 21 bank script runs standalone against Mock Bank. The planned NGWI Simulator will provide a reproducible runtime for synthetic bank-script failures. A future Python 3.12 repair workflow will use LangGraph to analyze simulator diagnostics and captured snapshots.

## Module responsibilities

- `ngwi-simulator` is a Java 21 Spring Boot application bound to `127.0.0.1:8080`. Its HTTP surface currently consists of the status-only `GET /actuator/health` endpoint. It includes a local script registry library. Script execution and process isolation are planned.
- `ngwi-worker` is a standalone Java 21 module that depends on the shared bank script API. It receives one private request, verifies and loads the pinned script bundle, runs the script, and sends a structured result after closing worker-owned resources. Process supervision remains pending.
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

## NGWI execution models

A `RunRequest` carries a bank ID and optional script version. Omitting the version selects the catalog default. A `RunOutcome` identifies the run and the resolved bank, version, artifact revision, and digest. It includes a non-negative elapsed duration, serialized as an ISO-8601 duration.

- `SUCCESS` carries one complete shared `BankSnapshot`. Monetary fields stay as `BigDecimal` and serialize as JSON numbers. Consumers that need exact amounts must parse them as decimals.
- `SCRIPT_FAILURE` carries the selected script's operation, failure reason, optional selector and safe page path, and cleanup resource labels. A script-reported `TIMEOUT` reason remains a script failure.
- `TIMEOUT` represents the overall simulator deadline and carries no result payload.
- `INFRASTRUCTURE_FAILURE` carries a simulator failure code for artifact verification or worker launch, exit, result validation, or cleanup.

Construct outcomes from the registration selected at admission. All four factories copy its artifact identity, which stays pinned if the catalog changes during a run. The future runner must return success only after the script returns a complete snapshot. Failed outcomes carry no snapshot.

Use `ExecutionJson` to decode execution requests and outcomes. It rejects wrong JSON types, duplicate or unknown fields, trailing content, and absent or null required values. An omitted or null request version selects the catalog default. Optional payload fields are omitted when serialized.

Diagnostics copy typed fields and unique cleanup labels. Exception objects, messages, causes, and traces are excluded. The log representations omit snapshots, account details, selectors, and page paths. Selector and path checks validate syntax only and cannot guarantee that a string is free of sensitive values. Publish only trusted diagnostic values. Selectors can use ID and class forms, including tag-qualified forms, and V1 scoped child forms.

## Component 4 scope

The approved design uses one fresh Java 21 worker JVM per accepted run and an overall monotonic deadline that starts at admission. A bounded concurrency limit rejects excess work. The worker will call `BankScript.run(BankScriptConfig)` and return validated structured results over a private per-run Unix-domain socket. Raw dependency stdout and stderr will be discarded by default. NGWI will log execution status, duration, failure reason, and cleanup outcome without including credentials, cookies, or raw exceptions.

The standalone script bounds Chromium launch, navigation, and selector operations. Driver creation, browser context and page creation, and synchronous shutdown can outlast those timeouts. Playwright can also write directly to stderr if its driver pipe closes unexpectedly. The worker boundary places both the lifecycle deadline and dependency output handling under NGWI's control.

The macOS proof of concept used a temporary Python launcher to register the JVM and Playwright driver group, plus Chromium's separate process group before browser execution. Targeted termination removed the groups after a stuck JVM and after crashes, including a live, detached Chromium with a reparented driver. A separate test browser stayed responsive throughout. No compiled native helper was required.

The proof of concept enabled Chromium sandboxing with the pinned Playwright and Chromium builds on the Apple Silicon test host. The renderer's Seatbelt policy denied a write that the main browser process was allowed to perform. The standalone bank script still uses Playwright's default launch settings. Mock Bank V1 worker runs explicitly enable sandboxing. The macOS integration test checks the real worker renderer's Seatbelt policy.

The remaining acceptance checks cover a deadline measured from request admission, cleanup or recovery if the supervisor itself is killed, and process isolation between concurrent runs. Result transport and structured logs must preserve safe diagnostics and exclude credentials and session cookies. The Spring Boot application currently exposes health only.

The current navigation guard covers top-level navigation on the login, accounts, and temporary transaction pages. Subresource requests and separate popups are outside its scope. See the [Mock Bank V1 module README](../bank-scripts/mock-bank-v1/README.md) for startup and runtime details.

## Bank script catalog

The [sample catalog](../ngwi-simulator/config/bank-scripts.example.json) contains one Mock Bank V1 registration. A catalog lists banks, each with a unique `bankId`, one `defaultVersion`, and one or more scripts. Script versions are unique within a bank. Each script entry records its `scriptVersion`, fully qualified Java `implementationClass`, `artifactRevision`, `bundleLocation`, and lowercase SHA-256 `artifactDigest`. The schema contains artifact metadata only.

Construct `BankScriptRegistry` with the catalog path and an existing artifact root. Bundle locations are relative to that root and reference existing directories. The registry rejects absolute paths, traversal segments, and symlink directories beneath the root. For an actual deployment, create the versioned bundle directory, replace the sample's placeholder digest, and keep the local catalog and artifacts under an operator-controlled location such as ignored `.local/`.

The registry validates the whole JSON file on each resolution. Publish a new bundle in its own immutable revision directory, then atomically rename a complete replacement catalog over the old catalog on the same filesystem. New resolutions use the replacement and previously resolved registrations retain their original bundle path, revision, and digest. Keep old bundles available for active runs. An invalid replacement fails subsequent lookups without changing registrations already returned.

### Bundle manifest and verification

`artifactDigest` is the lowercase SHA-256 of the exact bytes of `bundle.sha256` in the bundle root. The manifest is UTF-8 without a BOM. Each line contains a lowercase 64-character SHA-256 digest of one JAR's bytes, two ASCII spaces, and its slash-separated path relative to the bundle root. Every line ends with LF, including the last line. Blank lines and comments are invalid. For example, these lines show the format with placeholder digests.

```text
aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa  mock-bank-v1.jar
bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb  lib/playwright.jar
```

List every script and dependency JAR in the bundle exactly once. Manifest order is classpath order for bundle entries. Worker-owned dependencies such as the shared `bank-script-api` belong to the worker runtime. Bundle classpath entries are limited to the verified JARs in the manifest. Wildcards, duplicate paths, and JAR manifest `Class-Path` entries that could add extra files are disallowed.

Publish each artifact revision to a new directory. Keep the manifest and JARs immutable after publication, with the bundle root under trusted local operator control. An active run pins its revision, path, and digest from the selected registration. Retain that directory until the run can no longer use it.

The worker's `ArtifactVerifier` checks the exact `bundle.sha256` bytes against the pinned digest. It limits the manifest to 256 KiB and accepts relative JAR paths with portable ASCII path segments. It checks the bundle inventory for missing or unlisted JARs, duplicate entries, and symlinks. The verifier streams each JAR into a private per-run staging directory while computing its SHA-256, then checks the staged JAR for a forbidden manifest `Class-Path`. Verification errors expose fixed codes.

Staging is limited to 256 MiB per JAR and 384 MiB across all runtime JARs in one bundle. Both ceilings are inclusive and apply to the on-disk JAR bytes read during copying. The current Mock Bank bundle is about 222.5 MiB, with about 218.3 MiB in the Playwright 1.65.1 driver bundle. These limits leave room for dependency growth while capping staged JAR storage per run. The verifier checks the byte count while streaming and returns ARTIFACT_TOO_LARGE if either limit is exceeded. Rejection removes the partial copy and any JARs already staged for that run.

The verifier returns an immutable ordered classpath of staged, read-only JARs. The loader uses those staged files only and retains the verified bundle for the class loader's lifetime. Changes to the published bundle after verification do not affect the staged bytes. The supervisor will own the staging parent for cleanup if the worker is terminated. This relies on trusted local operators and worker code. File permissions do not isolate code running as the same macOS user.

The registry checks only the catalog digest format and bundle path. The worker verifies the pinned bundle before execution. The registry and worker are not yet wired into Spring Boot.

### Dynamic script loading

`BankScriptLoader` takes ownership of a verified bundle, finds the configured implementation only in its staged JARs, and checks its origin, shared `BankScript` type, and public no-argument constructor before instantiation. It searches in manifest order. The parent supplies the platform classes and the worker's shared Bank Script API. Bundles containing copies of API classes, including versioned entries, are rejected. The worker uses the verified bundle loader as the thread context loader during class initialization, construction, and script execution. It restores the caller’s loader after each phase.

A loaded script handle keeps the loader and bundle open together. Close the handle after use to close the loader before deleting its staged JARs. Loading failures use fixed codes and clean up both resources. The worker maps runtime dependency failures and assertions raised during BankScript.run to SCRIPT_EXECUTION_FAILED without including exception details. Fatal JVM errors during script loading or execution remain the process supervisor’s responsibility. The class loader controls normal class lookup within the worker. The bundle still contains trusted code running with the worker's OS permissions.

### Worker request and result protocol

Both messages carry integer protocol version 1, a UUID run ID, and the pinned script identity (bank ID, script version, artifact revision, and artifact digest). A request adds the fully qualified implementation class, the absolute normalized bundle path resolved by the registry, and the trusted shared BankScriptConfig. A result carries exactly one payload for SUCCESS, SCRIPT_FAILURE, or WORKER_FAILURE. Success carries a complete shared BankSnapshot. Script failures carry typed operation and reason, optional trusted selector and page path, and cleanup resource labels. When a script throws an exception with a selector outside the wire format, the worker omits the selector and preserves the remaining diagnostic fields. The decoder rejects unsupported selectors supplied in a frame. Worker failures carry a fixed code for artifact verification, script loading, script execution, or cleanup. NGWI will correlate results against the admitted request's run ID and pinned identity and retains ownership of the final RunOutcome and the overall execution deadline.

A frame consists of a four-byte unsigned big-endian length followed by exactly that many bytes of UTF-8 JSON. The length excludes the header. Zero-length frames are invalid. The default payload limit is 1 MiB and callers can configure it from 1 byte through 16 MiB. The reader checks the length before allocating a payload buffer. The writer bounds buffered JSON before writing the header. The JSON codec rejects duplicate and unexpected fields, wrong JSON types, invalid values, unsupported versions, and extra JSON tokens. Enum values must be JSON strings that exactly match the declared names. Padded names, case changes, unknown names, and numeric representations return INVALID_MESSAGE. Timeouts and transaction dates use ISO-8601 strings, and amounts are JSON numbers that decode directly as BigDecimal. Numeric tokens may contain up to 1,000 characters, including signs, decimal points, and exponent notation. The encoder and decoder check this limit and use the same decimal parser to validate representability. Oversized tokens and unsupported decimals return INVALID_MESSAGE. The encoder validates before writing any frame bytes. Monetary values retain their exact BigDecimal precision and scale.

Request frames carry credentials and successful result frames carry banking data. Treat all frame bytes as sensitive and keep them off stdout, stderr, and logs. Model log representations omit configuration, snapshots, and free-form diagnostics. Protocol errors expose fixed codes without parser or I/O causes. Selector and path validation checks syntax only. Supply static, trusted values in those fields. The codec operates on caller-owned streams. The socket transport supplies private delivery and deadlines for stalled I/O.

### Private Unix socket transport

The supervisor side opens a one-use Java 21 Unix-domain listener in an atomically created mode 0700 directory under /tmp. The socket path is limited to 103 UTF-8 bytes for macOS. Pass the socket path and its random 256-bit token to the worker through a trusted private bootstrap channel. Keep the token out of arguments, environment variables, and logs. The worker sends the raw 32-byte token first. The listener releases the request only after verifying it and closes the exchange on an unexpected connection. The endpoint path comes from the trusted launcher. This design assumes a trusted local user and does not isolate other processes running as that user.

Each side uses nonblocking channels and monotonic connection, read, and write deadlines. The connection budget on the listener includes accepting the peer and checking its token. Each sender half-closes its output immediately after writing one frame. The receiver requires EOF after the frame and rejects trailing data. The supervisor side checks the run ID and pinned script identity before accepting a result. The listener closes its channels and removes the socket and directory on normal and exceptional exits. A forcibly terminated supervisor will require separate cleanup in the supervision step.

Transport deadlines cover connection and frame I/O. The future supervisor will enforce the overall execution deadline, including bootstrap and script execution.

### Worker entry point and Chromium registration

Launch WorkerMain in a dedicated Java 21 process. Write bootstrap version 1 as one byte, then four Java DataOutputStream.writeUTF fields in order. They carry the socket path, one-time token, canonical mode 0700 per-run directory, and canonical executable path of the pinned Playwright Chromium headless shell. Close the private stdin pipe after writing. The worker takes no command-line arguments. Bank credentials arrive only in the authenticated socket request. Failed bootstrap or transport exits with code 2. An exchanged script or worker failure is a valid result and exits with code 0.

The run directory belongs to the launcher and stays separate from the published bundle. The worker stages its short Chromium launcher there and passes its path to Mock Bank V1 through JVM-local properties. The existing public script API and normal CLI use are unchanged. In worker mode, Playwright enables Chromium sandboxing and starts the launcher as its detached browser group leader. The launcher rejects the no-sandbox flag and exits if its process group ID differs from its PID. It atomically publishes the decimal group ID followed by LF to chromium.pgid before replacing itself with Chromium. The launcher keeps the record for supervisor cleanup. Other trusted bank scripts that use Chromium must follow this same integration contract.

The worker closes the script class loader and verified staging files, restores the thread context class loader, and removes its launcher and extracted Playwright files before returning a result. It checks for live worker descendants and all live members of the registered Chromium process group, including members reparented after the leader exits. The macOS process-table probe has a three-second deadline. A live member or an inconclusive probe prevents a successful result. Worker-owned cleanup failure becomes CLEANUP_FAILED, even when the script had returned another failure. Script-owned cleanup labels are preserved in structured script failures when worker cleanup succeeds. Java stdout and stderr are discarded inside WorkerMain. The process launcher must also discard OS stdout and stderr to cover native child output. Process-group teardown after crashes or stalls belongs to the future supervisor.

## Intended run flow

1. The simulator loads a fixture from `bank-scripts` and executes it against `mock-bank`.
2. It emits diagnostics using `hintsdk` contracts. The snapshot service records the run evidence needed to reproduce the failure.
3. The AI platform consumes run evidence and proposes a change to a synthetic script. The simulator reruns the fixture against the mock bank to assess the proposal.
4. The dashboard displays the original run, proposed repair, and verification outcome.

The root Maven reactor builds `hintsdk`, `ngwi-simulator`, `ngwi-worker`, `bank-script-api`, and `mock-bank-v1`. The Maven Wrapper pins Maven, the parent POM pins the build plugins, and Maven Enforcer requires Java 21. The mock bank and AI platform are independent Python 3.12 projects managed with uv. The simulator will reach the mock bank through its local service interface.

The snapshot service, dashboard, and infrastructure can choose their build and runtime tooling when they gain an implementation. Store snapshots and other generated local data under `.local/` when those components are added.
