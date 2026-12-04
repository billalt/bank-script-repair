# Architecture

Bank Script Repair is a local monorepo. The Java 21 bank script can run standalone or through the NGWI Simulator, which reproduces bank-script failures against the synthetic Mock Bank. The Python 3.12 repair workflow and its use of simulator evidence are future work.

## Module responsibilities

- `ngwi-simulator` is a Java 21 Spring Boot application bound to `127.0.0.1:8080`. It exposes the local scripts and runs API alongside the status-only `GET /actuator/health` endpoint. It includes the local script registry and in-process Docker run supervisor.
- `ngwi-worker` is a standalone Java 21 module that depends on the shared bank script API. It receives one private request, verifies and loads the pinned script bundle, runs the script, and sends a structured result after closing worker-owned resources. A small container relay launches the worker and forwards its result.
- `hintsdk` provides opt-in HTML evidence collection, sanitization, and structural hashing. It depends on the Bank Script API. Playwright stays in the script bundle, and only the Bank Script API types cross the script classloader boundary.
- `bank-scripts/bank-script-api` defines the `BankScript` interface, validated configuration, immutable banking snapshots, and structured failures. It has no production dependencies.
- `bank-scripts/mock-bank-v1` implements the supported NGWI execution contract, `BankScript.run(BankScriptConfig)`, using Playwright and headless Chromium. Each run owns one authenticated session, extracts accounts and transactions using V1 selectors, and returns a complete snapshot or a structured failure. Login and session classes were intentionally made package-private. Extraction, navigation authorization, and cleanup stay inside the implementation. The standalone CLI writes snapshot JSON to stdout or failure JSON to stderr.
- `mock-bank` is a Python 3.12 uv project for the local bank endpoints and synthetic responses used by the simulator and integration tests.
- `ai-platform` owns future LangGraph workflows for analyzing run evidence and proposing script repairs. It consumes evidence through data contracts.
- `snapshot-service` is a Java 21 Spring Boot service for storing and retrieving sanitized HintSDK evidence. HintSDK owns capture, and the simulator owns optional asynchronous delivery.
- `dashboard` presents run outcomes, evidence, and proposed repairs through local service interfaces.
- `infrastructure/ngwi-worker` owns the pinned Linux ARM64 worker image, the Chromium seccomp profile, and the Docker setup guide.
- The Java modules house their integration suites. The simulator's Docker acceptance profile drives the real REST API, Docker workers, and a dedicated synthetic Mock Bank. `integration-tests` is reserved for future cross-service tests.
- `docs` records architecture and development conventions.

## NGWI run flow

1. A loopback client selects a bank and optional script version. Admission rejects requests immediately when no slot is available. An admitted run pins one catalog registration and resolves the bank settings from trusted server configuration.
2. The supervisor starts one monotonic execution deadline at admission. It journals intent before creating one Docker container and persists the full container ID before startup. The relay starts a fresh Java worker and sends the request over an authenticated Unix-domain socket.
3. The worker verifies and stages the pinned bundle, runs it against Mock Bank with sandboxed Chromium, and returns a structured result. The supervisor validates the result identity and verifies container removal before releasing the slot.
4. The API maps the final outcome to HTTP. After a crash, recovery reconciles outstanding journal records by verified Docker identity and keeps capacity reserved while cleanup is uncertain.

See the [local startup instructions](../README.md#start-ngwi-locally) and [Docker worker configuration](../infrastructure/ngwi-worker/README.md).

## Bank script diagnostics

`GET_ACCOUNTS` and `GET_TRANSACTIONS` are the canonical `BankOperation` values for extraction. The shared enum retains `EXTRACT_ACCOUNTS` and `EXTRACT_TRANSACTIONS` as deprecated values for compatibility. Mock Bank V1 emits the canonical names.

A run that finishes extraction but encounters a cleanup failure returns `CLEANUP` with reason `CLEANUP_FAILED` and produces no snapshot. If a structured script failure already exists, it retains its operation, reason, selector, and safe page path. The Java exception and CLI JSON can carry `cleanupFailures` in either case. It contains resource labels only, such as `PAGE` or `BROWSER_CONTEXT`. The CLI omits this field when no cleanup failure was recorded.

## NGWI execution models

A `RunRequest` carries a bank ID and optional script version. Omitting the version selects the catalog default. A `RunOutcome` identifies the run and the resolved bank, version, artifact revision, and digest. It includes a non-negative elapsed duration, serialized as an ISO-8601 duration.

- `SUCCESS` carries one complete shared `BankSnapshot`. Monetary fields stay as `BigDecimal` and serialize as JSON numbers. Consumers that need exact amounts must parse them as decimals.
- `SCRIPT_FAILURE` carries the selected script's operation, failure reason, optional selector and safe page path, and cleanup resource labels. A script-reported `TIMEOUT` reason remains a script failure.
- `TIMEOUT` represents the overall simulator deadline and carries no result payload.
- `INFRASTRUCTURE_FAILURE` carries a simulator failure code for artifact verification or worker launch, exit, result validation, or cleanup.

Construct outcomes from the registration selected at admission. All four factories copy its artifact identity, which stays pinned if the catalog changes during a run. The supervisor returns success only after the script returns a complete snapshot. Failed outcomes carry no snapshot.

Use `ExecutionJson` to decode execution requests and outcomes. It rejects wrong JSON types, duplicate or unknown fields, trailing content, and absent or null required values. An omitted or null request version selects the catalog default. Optional payload fields are omitted when serialized.

Diagnostics copy typed fields and unique cleanup labels. Exception objects, messages, causes, and traces are excluded. The log representations omit snapshots, account details, selectors, and page paths. Selector and path checks validate syntax only and cannot guarantee that a string is free of sensitive values. Publish only trusted diagnostic values. Selectors can use ID and class forms, including tag-qualified forms, and V1 scoped child forms.

## NGWI REST API

`GET /api/v1/scripts` returns a JSON array sorted by bank ID and script version. Each entry includes `bankId`, `scriptVersion`, `artifactRevision`, `artifactDigest`, and `isDefault`. The registry builds this projection from one validated catalog read. Implementation class names and bundle paths stay internal.

`POST /api/v1/runs` accepts UTF-8 `application/json` up to 4096 bytes. The body contains `bankId` and optionally `scriptVersion`. Omission or `null` selects the catalog default. Query parameters are rejected. The API uses the existing strict execution decoder. For an admitted request, it returns the existing `RunOutcome` synchronously after execution and cleanup handling.

- `200` for `SUCCESS` or `SCRIPT_FAILURE`. Clients read the outcome's `status` to distinguish them.
- `400` for an invalid request, including unsupported media types and charsets.
- `404` for an unknown bank or script version.
- `502` for a worker or infrastructure failure.
- `503` when admission is full or the supervisor, catalog, or execution configuration is unavailable.
- `504` when execution times out.

Invalid, unknown, or unavailable requests carry a fixed error code.

The API accepts loopback peers with a loopback Host header and ignores forwarded headers. Every API response uses `Cache-Control: no-store`. Execution credentials, bank URLs, and browser timeouts come from trusted server configuration selected by the resolved bank ID. The request can only select a published registration. The Docker CLI has an explicit endpoint and does not inherit the simulator environment. The simulator remains health-checkable when API configuration is absent. See the [Docker worker guide](../infrastructure/ngwi-worker/README.md) for API configuration.

## Docker supervision and resource limits

Each admitted run gets one Linux ARM64 Docker container and one fresh Java 21 worker JVM. The in-process `RunSupervisor` rejects excess work without queuing and starts one monotonic deadline at admission. The deadline includes catalog resolution, setup, attached I/O, script execution, exit, and normal cleanup. Deadline expiry yields a payload-free `TIMEOUT`. Cleanup uses one bounded budget from the start of teardown. Normal cleanup is also capped by the execution deadline, and any continuation uses only the time left in the original cleanup budget. File operations use the local filesystem and are checked against the deadline when they return.

Admission defaults to two runs. The configured execution deadline defaults to 45 seconds and the cleanup budget defaults to eight seconds. `RunSupervisor.Configuration` can override the capacity, both time budgets, and the per-container resource limits. Each container defaults to 1536 MiB of memory, two CPUs, 256 PIDs, and 128 MiB of private shared memory. Docker applies a hard memory limit with no additional swap allowance, a CPU quota, and a PID limit that counts processes and threads. The supervisor checks that the engine supports these limits before creating a container. The operator sizes the Docker host and chooses the admission capacity.

The supervisor opens an exclusive lease on its private journal directory, discards unpublished journal temporary files, and reconciles existing records before admission opens. It fsyncs a launch intent before Docker create, then fsyncs the full container ID before Docker start. Intents carry a store UUID, run UUID, Docker engine ID, expected image ID, phase, and container ID when known. The simulator verifies the exact name, unique run label, image, and full ID through the same Docker engine before starting or cleaning up a container.

Cleanup stops the container, escalates to kill when required, verifies the stopped state, and records removal intent. It removes the container by full ID with its anonymous volumes and verifies that the container is absent. The kernel tears down all processes in the private PID namespace, including detached Chromium and reparented descendants. The supervisor keeps admission capacity reserved while an engine outage, ownership mismatch, or other uncertainty prevents verification. An unresolved create intent stays reserved even when the first inventory scan finds nothing, since a create request may still complete. A bounded recovery pass retries such records periodically and can adopt the late container solely for cleanup. An absent container can retire a durable removal intent after verification. Operators must independently reconcile permanently unresolved records before changing the journal.

Docker's `OOMKilled` state on the verified container yields `WORKER_RESOURCE_EXHAUSTED` after cleanup, even if the worker sent a result frame. An overall deadline takes precedence as `TIMEOUT`. When the supervisor cannot verify cleanup, it reports cleanup failure within the execution budget and retains the admission slot for recovery. CPU throttling still counts against the same wall-clock deadline. Other exhaustion failures use the existing sanitized worker failure codes when Docker supplies no specific cause.

Orderly shutdown stops admission, interrupts active runs, and gives cleanup a bounded grace period before Spring drains active HTTP requests. The exclusive journal lease remains held while an active cleanup or recovery operation is still in progress. Deployment assumes a locally managed Docker engine, an operator-controlled image, network and journal, and trusted bank script bundles. The Docker socket stays on the simulator host.

The worker image pins Linux ARM64 Playwright Chromium and Java 21. Docker starts UID/GID 1001 with all outer capabilities dropped, no new privileges, a private PID namespace, private IPC, private shared memory, a dedicated Docker bridge network, a read-only root filesystem, and a bounded executable tmpfs for staging. The worker has a read-only bundle mount. It has no Docker socket, host namespaces, privileged mode, or raw log driver. Chromium uses its own user namespace and renderer seccomp filters. The pinned Playwright seccomp profile adds an ARM64-only allowance for `chroot`. The kernel continues to require `CAP_SYS_CHROOT` in the calling namespace and the outer worker lacks that capability. Seccomp cannot inspect the pathname argument. See [worker image setup](../infrastructure/ngwi-worker/README.md).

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

The verifier returns an immutable ordered classpath of staged, read-only JARs. The loader uses those staged files only and retains the verified bundle for the class loader's lifetime. Changes to the published bundle after verification do not affect the staged bytes. The staging parent lives in the per-run container tmpfs. Docker removes it if the worker is terminated. Artifact publication assumes trusted operators and worker code.

The registry checks only the catalog digest format and bundle path. The worker verifies the pinned bundle before execution. The REST API uses the registry and supervisor directly.

### Dynamic script loading

`BankScriptLoader` takes ownership of a verified bundle, finds the configured implementation only in its staged JARs, and checks its origin, shared `BankScript` type, and public no-argument constructor before instantiation. It searches in manifest order. The parent supplies the platform classes and the worker's shared Bank Script API. Bundles containing copies of API classes, including versioned entries, are rejected. The worker uses the verified bundle loader as the thread context loader during class initialization, construction, and script execution. It restores the caller’s loader after each phase.

A loaded script handle keeps the loader and bundle open together. Close the handle after use to close the loader before deleting its staged JARs. Loading failures use fixed codes and clean up both resources. The worker maps runtime dependency failures and assertions raised during BankScript.run to SCRIPT_EXECUTION_FAILED without including exception details. Fatal JVM errors during script loading or execution remain the process supervisor’s responsibility. The class loader controls normal class lookup within the worker. The bundle still contains trusted code running with the worker's OS permissions.

### Worker request and result protocol

Both messages carry integer protocol version 1, a UUID run ID, and the pinned script identity (bank ID, script version, artifact revision, and artifact digest). A request adds the fully qualified implementation class, the in-container bundle path `/bundle`, and the trusted shared `BankScriptConfig`. A result carries exactly one payload for `SUCCESS`, `SCRIPT_FAILURE`, or `WORKER_FAILURE`. Success carries a complete shared `BankSnapshot`. Script failures carry typed operation and reason, optional trusted selector and page path, and cleanup resource labels. When a script throws an exception with a selector outside the wire format, the worker omits the selector and preserves the remaining diagnostic fields. The decoder rejects unsupported selectors supplied in a frame. Worker failures carry a fixed code for artifact verification, script loading, script execution, or cleanup. NGWI correlates the result with the admitted run ID and pinned identity and owns the final `RunOutcome` and execution deadline.

A frame consists of a four-byte unsigned big-endian length followed by exactly that many bytes of UTF-8 JSON. The length excludes the header. Zero-length frames are invalid. The default payload limit is 1 MiB and callers can configure it from 1 byte through 16 MiB. The reader checks the length before allocating a payload buffer. The writer bounds buffered JSON before writing the header. The JSON codec rejects duplicate and unexpected fields, wrong JSON types, invalid values, unsupported versions, and extra JSON tokens. Enum values must be JSON strings that exactly match the declared names. Padded names, case changes, unknown names, and numeric representations return INVALID_MESSAGE. Timeouts and transaction dates use ISO-8601 strings, and amounts are JSON numbers that decode directly as BigDecimal. Numeric tokens may contain up to 1,000 characters, including signs, decimal points, and exponent notation. The encoder and decoder check this limit and use the same decimal parser to validate representability. Oversized tokens and unsupported decimals return INVALID_MESSAGE. The encoder validates before writing any frame bytes. Monetary values retain their exact BigDecimal precision and scale.

Request frames carry credentials and successful result frames carry banking data. Treat all frame bytes as sensitive. The relay reserves the attached Docker streams exclusively for binary transport. Worker OS stdout and stderr are discarded, Docker logging is disabled, and the simulator discards CLI stderr. Model log representations omit configuration, snapshots, and free-form diagnostics. Protocol errors expose fixed codes without parser or I/O causes. Selector and path validation checks syntax only. Supply static, trusted values in those fields. The codec operates on caller-owned streams. The socket transport supplies private delivery and deadlines for stalled I/O.

### Private Unix socket transport

The container relay opens a one-use Java 21 Unix-domain listener in an atomically created mode 0700 directory under /tmp. The socket path is limited to 103 UTF-8 bytes for macOS. Pass the socket path and its random 256-bit token to the worker through a trusted private bootstrap channel. Keep the token out of arguments, environment variables, and logs. The worker sends the raw 32-byte token first. The listener releases the request only after verifying it and closes the exchange on an unexpected connection. The endpoint path comes from the trusted launcher. This design assumes a trusted local user and does not isolate other processes running as that user.

Each side uses nonblocking channels and monotonic connection, read, and write deadlines. The connection budget on the listener includes accepting the peer and checking its token. Each sender half-closes its output immediately after writing one frame. The receiver requires EOF after the frame and rejects trailing data. The relay and the host supervisor both check the run ID and pinned script identity. The listener closes its channels and removes the socket and directory on normal and exceptional exits. If either JVM is killed, removing the container also removes the private socket and its directory.

Transport deadlines bound connection and frame I/O independently. The host execution deadline remains authoritative across the whole run.

### Worker entry point and container relay

The container relay reads one request frame over Docker attach and launches `WorkerMain` in a separate Java 21 process. It sends bootstrap version 2 as one byte, then four Java `DataOutputStream.writeUTF` fields in order. They carry the socket path, one-time token, canonical mode 0700 per-run directory, and canonical Chromium headless shell path. It closes the private stdin pipe after writing. The worker takes no arguments and receives credentials only after socket authentication. The relay forwards one validated result only after the worker exits normally. The host checks the frame, EOF, exit state, and container cleanup before returning the outcome.

The worker closes the script class loader and verified staging files, restores the thread context class loader, and removes the extracted Playwright workspace. Mock Bank V1 enables Chromium sandboxing in worker mode and its browser launcher rejects the no-sandbox flag. The container bootstrap uses a launcher that leaves process-group ownership to the private PID namespace. Bootstrap version 1 retains the existing macOS launch and cleanup checks for direct worker development tests. The standalone script CLI keeps its existing behavior. Production recovery uses Docker container IDs exclusively.

## Known limitations

- The simulator is a loopback service for trusted local users. The Docker engine, worker image, catalog, script bundles, and journal are operator-controlled. The worker container isolates each run. The script loader uses verified bytes and assumes trusted script code.
- The navigation guard covers top-level navigation on designated pages. Subresources and separate popups are outside its scope. Mock Bank layouts are shared by sessions within one Mock Bank process.
- Docker daemon restart and host power-loss recovery remain unverified. An unresolved creation or ownership record keeps its admission slot reserved until reconciliation. Filesystem operations use a local filesystem and are checked against the deadline when they return.

## HintSDK HTML evidence

`BankOperationObserver` defines optional capture and completion hooks in the shared Bank Script API. `HtmlSnapshotCollector` applies the per-operation sampling decision and capture budget, validates the sanitized projection through `DomSanitizer`, and records `HtmlSnapshot` metadata. `PlaywrightSnapshotCapture` owns the browser adapter and tracks the top-level document generation. The supervisor owns sampling through `SnapshotSampler` and keeps the in-process handoff separate from REST.

`BankScript.run(config)` continues to run without HTML evidence. The default overload on `BankScript` lets existing implementations ignore the observer. NGWI enables the per-run `HtmlSnapshotCollector` only when explicitly configured with `ngwi.runtime.evidence.enabled=true`. Enable it with a worker image built from the same release as the simulator. Set `ngwi.runtime.evidence.alias-key` from private configuration and use `ngwi.runtime.evidence.trusted-selectors` for reviewed literals. The optional `ngwi.runtime.evidence.capture-timeout` and `ngwi.runtime.evidence.success-interval` default to 100 ms and one hour.

Mock Bank V1 observes login, accounts, and transaction pages before their cleanup. For successful login it stages the form after authentication and before navigating to accounts, then attaches the final login outcome. An isolated Playwright custom selector traverses the live DOM. One `Locator.getAttribute()` call reads the sanitized projection from a detached element. Snapshots require the expected URL and a new top-level document for the operation. A navigation during capture makes the observation stale. The selector runs by itself on the Playwright owner thread. Its use of a detached element is covered by a regression test against the pinned worker image.

The browser drops text, form values, URLs, active content, and unapproved attributes. It preserves element nesting, reviewed static `id`, `class`, and `name` literals, and keyed aliases for eligible unverified tokens. Unrecognized HTML elements become inert containers. The browser computes aliases with Web Crypto HMAC-SHA-256 using the configured private key and truncates each to 128 bits. Unverified tokens on an origin without Web Crypto make capture unavailable. Generate a random 32-byte key and keep it private. Reusing the key preserves correlation across runs. Aliases help compare layouts but cannot be converted into executable selectors. Supply trusted literals from reviewed sources independently of the observed DOM. Java validates the projection again and hashes the canonical sanitized HTML with SHA-256. Raw DOM attributes, the alias key, and HTML evidence stay out of logs.

The initial limits are 100 ms per capture, 25 ms of additional deadline headroom, 2,000 elements, depth 48, 64 KiB per snapshot, and 128 KiB per run. The policy allows bounded overrides, and the collector caps each run at 16 snapshots. Evidence is discarded after the local timeout or caller deadline. Playwright's timeout is best effort when its driver is unresponsive. A stalled driver can delay a synchronous capture and reduce the time available for scraping or cleanup. The existing supervisor deadline remains the hard wall-clock limit. Optional capture errors preserve the original scraping result or exception when the run can still finish.

NGWI reserves success samples before worker startup by bank ID, script version, artifact digest, and operation. The worker checks the reservation before reading a successful page and keeps at most one success per selected operation. Failures bypass success sampling and can evict success evidence within the run budget. The in-memory sampler holds at most 4,096 keys, expires pending leases, and declines new keys when full. Missing or invalid evidence releases its reservation. In-memory sampling history clears on restart.

The optional evidence plan travels through the existing authenticated request. It carries the remaining host budget and a wall-clock cutoff the worker converts to a local monotonic budget. Clock skew can cause evidence to be skipped. The host's monotonic deadline still governs Docker. The worker sends only bounded, sanitized projections as an optional field in the existing result frame. The relay and supervisor revalidate the run identity, timestamps, operation, role, size, sanitized structure, and structural hash. The result decoder discards invalid evidence within a valid frame. If the full result overflows the frame limit, the encoder tries failure-only evidence before sending the core result alone. A worker that exits before sending a valid result can lose its evidence.

The supervisor accepts evidence only after verified cleanup. In the default delivery mode it offers the batch to the existing 16-batch in-process handoff, which callers can consume with `RunSupervisor.drainSnapshots()`. That mode starts the cooldown on handoff acceptance. A full handoff rejects the batch and releases its reservations. HTML evidence is absent from the banking REST response.

The secure path reuses the private Unix-domain socket between worker and relay and the existing framed Docker attach stream between relay and supervisor. The relay validates the evidence before it leaves the container. The supervisor validates it again before handing it off. The default banking-only exchange works without an evidence plan.

The final regression passed **532 tests** with no failures or skips. The Docker acceptance suite covers detached-element capture on pinned Chromium, redaction, concurrent success sampling, and failure evidence alongside unchanged banking outcomes.

### Redis distributed success sampling

Evidence remains disabled by default. When enabled, the in-memory sampler remains the default. Set `ngwi.runtime.evidence.sampler=redis` to share success sampling across simulators through a standalone Redis instance. The [local Compose service](../infrastructure/README.md#redis-sampling) binds to loopback and assumes trusted local clients. Under `ngwi.runtime.evidence.redis`, the defaults are `host=127.0.0.1`, `port=6380`, `namespace=local`, `connect-timeout=100ms`, and `command-timeout=75ms`. Simulators share sampling only when they use the same Redis instance and namespace.

Spring Data Redis uses a shared Lettuce connection that initializes lazily. The simulator allows up to four active Redis command tasks without a task queue, and Lettuce caps pending requests at 16 per connection. The simulator caps aggregate Redis wait at 150 ms per admitted run, shares it across reservation and finalization, and preserves the evidence headroom on the existing execution deadline. The client rejects disconnected operations and disables replay on reconnect.

The key contains a schema version, namespace, and SHA-256 of the length-delimited bank ID, script version, artifact digest, and operation. Redis stores only a pending owner token or a delivered marker. `SET NX PX` acquires a lease based on the remaining execution time plus the cleanup allowance. A token-checked Lua script changes a pending lease to the delivered marker and starts the configured interval. A second token-checked script releases unused reservations. Repeated delivery cannot extend cooldown, and stale owners cannot alter a newer reservation. Only the host simulator connects to Redis.

During an outage, unconfirmed reservations suppress success capture while confirmed reservations and failure capture remain eligible. The simulator does not retry ambiguous commands or fall back to local sampling. A lost reservation or release reply can leave a short lease until expiration. An ambiguous finalization can leave either a lease or a cooldown in Redis. In in-memory delivery mode a simulator crash can lose queued evidence after the cooldown starts. Under the Compose memory limit, new writes can be rejected while banking and failure capture continue.

The supported configuration uses a single standalone Redis instance. The acceptance test confirmed that graceful container recreation with the same AOF volume preserves a pending lease and a delivered cooldown, with their original expirations. Redis uses its own clock for expiry. Abrupt power loss with `appendfsync everysec`, volume loss, eviction if misconfigured, and asynchronous replica promotion can all lose sampling state and allow duplicates.

The final regression passed **549 tests** with zero failures or skips. Redis acceptance covered concurrent acquisition, lease expiry, stale tokens, memory pressure, graceful AOF recovery, and dropped replies. The REST and Docker worker suite verified that a stalled Redis endpoint leaves banking results unchanged and still permits sanitized failure evidence.

## Snapshot storage service

The service accepts individual observations on its loopback-only, bearer-authenticated `/internal/v1/snapshots` API. It applies the HintSDK projection validator with its own reviewed selector list and checks the structural hash before storage. It derives a second SHA-256 hash from the exact canonical HTML bytes. MinIO receives a conditional write at `html/v1/sha256/<prefix>/<hash>.html`. The service checks the actual object bytes before committing a PostgreSQL observation. Metadata writes require synchronous commit for the transaction. Credentials, raw DOM, and banking results are excluded from the contract.

Flyway manages the metadata table. The key `(run_id, observation_no)` preserves every submitted observation even when several refer to one object. Exact retries are idempotent. Conflicting retries return HTTP 409. Baselines select the most recent success strictly before the requested instant within the exact bank, script version, artifact digest, operation, and page role. The index sorts by observation second, nanosecond, run ID, and observation number. Downloads are authenticated, hash-checked attachments.

Object storage and PostgreSQL commit separately. A failure between them can leave an unreferenced object. A replay can reuse that object, and a bounded, paginated report lists older candidates for offline review. There is no automatic deletion. The pinned MinIO Community build is for local testing. See the [snapshot service setup and API](../snapshot-service/README.md).

### Asynchronous simulator delivery

Set `ngwi.runtime.evidence.delivery=storage` with evidence enabled to use a 16-batch memory queue, one spool writer, and two HTTP senders. The banking thread offers the already-validated projections without doing disk or network delivery I/O. The writer assigns a stable observation number from batch order, syncs newly created spool directories through their parents and uses file sync, atomic rename, and directory sync to publish each observation, and recovers published entries on startup. The spool defaults to 256 MiB and 24 hours, with a separate 4,096-file cap. The directory is exclusive to one simulator process and uses owner-only permissions. The disk format omits credentials and sampling ownership tokens.

The sender revalidates recovered projections and requires an authenticated HTTP 200 receipt with matching observation metadata, structural and content hashes, and byte length. It retries transport problems, uncertain receipts, and retryable statuses with bounded HTTP time and jittered exponential backoff until retention expires. Permanent responses quarantine the file until retention expires. An acknowledged observation is removed and the directory change is synced. A crash after storage commit but before spool removal can replay the same ID. Queue or disk pressure can drop evidence, and the simulator logs aggregate drop counts. Unsafe spool state disables delivery while banking continues.

Storage delivery transfers live success reservations to the writer. A valid receipt starts the cooldown only if the reservation still owns its lease. Redis finalization has a separate command budget and never renews leases. Replayed observations carry no reservation, so storage can succeed after restart or expiry without starting a cooldown. A process crash before publication can lose evidence. The filesystem must support atomic rename and directory sync, and physical power-loss durability depends on the filesystem and device. See the [simulator delivery settings](../snapshot-service/README.md#simulator-delivery).

## Component 8 · Kafka delivery plan

Kafka will become the primary distributed transport for sanitized observations. Size partitions, producer buffers, and consumer groups for **15,000 banks** using measured volume, payload size, and bank-level skew. Partition by bank identity to preserve ordering within a bank and measure hot partitions. Set time and size retention to cover the agreed replay and outage windows.

Producers will publish asynchronously with bounded buffers and delivery timeouts so banking requests stay independent of Kafka. Consumers will use stable observation IDs and the existing idempotent storage contract. Advance offsets for successfully processed observations only after verified object storage and the synchronous PostgreSQL commit. Define bounded backpressure and retry policies and a dead-letter queue (DLQ) for terminal failures, with durable DLQ publication and an explicit redrive policy.

Preserve token-checked Redis cooldown finalization after durable storage. Expired ownership cannot be renewed or used to change a replacement lease. Evaluate keeping the local disk spool as a bounded Kafka outage fallback, including replay ordering, capacity, and evidence loss on host failure. Publish failure events only after snapshot storage succeeds. Evaluate a transactional PostgreSQL outbox and idempotent publishing to close the gap between commit and event publication.

## Future repair workflow

The AI platform will use stored evidence to propose script changes, and the simulator will rerun the fixture against Mock Bank to assess the proposal. The dashboard will display the original run, repair, and verification outcome.

The root Maven reactor builds `hintsdk`, `ngwi-simulator`, `ngwi-worker`, `snapshot-service`, `bank-script-api`, and `mock-bank-v1`. The Maven Wrapper pins Maven, the parent POM pins the build plugins, and Maven Enforcer requires Java 21. Mock Bank and the AI platform are independent Python 3.12 projects managed with uv. NGWI workers reach Mock Bank through its service interface on the dedicated Docker network.

The dashboard can choose its build and runtime tooling when it gains an implementation. The snapshot service uses Compose volumes for MinIO and PostgreSQL. Keep local service credentials and generated fixtures outside version control.
