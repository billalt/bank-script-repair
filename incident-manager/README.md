# Incident Manager

The Incident Manager consumes Component 8's `ngwi.snapshot.failure-stored.v1` events. It records durable incident counts, retains bounded references to stored evidence, and publishes diagnosis requests from a transactional outbox.

## Local development

`./dev.sh up` provisions the Incident Manager database and local role on the managed PostgreSQL instance and creates the incident Kafka topics. It starts the service on loopback at port 18083. Set `DEV_INCIDENT_PORT` before initial startup to override the port. Use `./dev.sh logs incident` and the read-only `GET /actuator/health` endpoint. `./dev.sh test` uses an isolated stack, enrolls the effective synthetic Mock Bank registration, and verifies diagnosis through the Snapshot Service and incident outboxes. Regular startup leaves registration activation under operator control.

For a standalone deployment, provision a PostgreSQL database and the three Kafka topics below. Supply the JDBC URL and credentials through `INCIDENT_DB_URL`, `INCIDENT_DB_USER`, and `INCIDENT_DB_PASSWORD`. Set `INCIDENT_KAFKA_ENABLED=true` and `INCIDENT_KAFKA_BOOTSTRAP`. Build with `./mvnw -pl incident-manager -am -DskipTests package`.

- Read `ngwi.snapshot.failure-stored.v1` with consumer group `ngwi-incident-manager-v1`.
- Publish diagnosis notifications to `ngwi.incident.diagnosis-requested.v1`, keyed by artifact digest. Read them in `ngwi-incident-diagnosis-v1` when diagnosis is enabled.
- Publish metadata-only rejection records to `ngwi.incident.failure.dlq.v1`, keyed by source coordinates.

Use authenticated TLS and dedicated Kafka identities for intake/publishing, monitoring, and redrive. Source ACLs need read access and the intake group, and the diagnosis consumer needs read access to the request topic and its own group. The publisher needs write access to both output topics and broker policy permissions for an idempotent producer. Configure the Kafka client via the private Spring `spring.kafka.properties` map. Keep source records and Kafka credentials in restricted locations.

## Authoritative activation

The Incident Manager accepts activation only from its PostgreSQL ledger. The deployment operator uses a PostgreSQL control role to submit changes. Keep that role separate from Kafka intake in production. Apply Flyway using a migration owner and disable application-side Flyway with `SPRING_FLYWAY_ENABLED=false` when running with restricted grants. On `script_registration`, the runtime requires `SELECT` and `UPDATE (lock_guard)` for row locking. The guard must always be true. Grant the runtime `SELECT` and `UPDATE (overflow_count)` on `script_activation`, and the required CRUD operations on the inbox, incidents, evidence, jobs, slots, and outbox. Runtime roles must lack activation-change write privileges. The control role needs registration and activation writes and the incident/job access used for retirement. Keep migration and control credentials outside the running service.

Use the JAR with the operator's database credentials. Stage a UUID and the expected epoch. Use epoch 0 for a never-enrolled bank/version. The ledger records the invoking database login. Deploy the immutable artifact through the trusted catalog publisher, verify the effective bank/version/revision/digest on every serving instance, and confirm the same staged change. In the managed single-host stack, `GET /api/v1/scripts` is the effective inventory. The CLI confirmation is an operator attestation checked against the staged target. It does not discover eligible artifacts by consuming failure events.

```sh
java -jar "$INCIDENT_JAR" activation begin "$BANK" "$VERSION" "$EXPECTED_EPOCH" "$CHANGE_ID" "$REVISION" "$DIGEST"
java -jar "$INCIDENT_JAR" activation confirm "$BANK" "$VERSION" "$CHANGE_ID" "$REVISION" "$DIGEST"
```

Retirement uses `- -` as the staged and confirmed identity after verifying the registration is absent. To abandon a transition, restore and verify the preceding registration, then invoke `activation abort` with the same arguments as `confirm` and the restored identity. Until a transition is reconciled, the affected Kafka partition waits. Confirmation supersedes eligible incidents and cancels queued jobs for the old epoch. Uncertain owners keep their digest slot. Reused digests stay history-only for v1, which has no trusted activation epoch. Regular banking runs continue using their pinned catalog registration.

Resolve an incident on the current activation with `java -jar "$INCIDENT_JAR" resolve "$INCIDENT_ID"`. The ledger records the resolving database login and time. Matching events afterward affect only the late count. Resolution cancels waiting jobs and marks owned work for reconciliation without releasing its digest slot.

## Retry and recovery

The consumer uses `read_committed` and acknowledges a source offset after the database commit or Kafka acknowledgment of a terminal rejection. A temporary dependency failure pauses and rewinds the affected partition with bounded jitter. Broker replay or an ambiguous commit is safe within the inbox retention window. Outbox retries can duplicate a diagnosis notification with the same stable ID. The outbox is a notification path and owns no executor state.

Inspect lag, invalid-offset health, rejection reason counts, transition age, incident overflow, and oldest unsent outbox age. If a retained-offset gap stops intake, confirm the missing range and explicitly select a supported recovery offset with that group stopped. For a terminal event, fix the rejection cause first and then use a separate redrive principal with topic read/write access:

```sh
java -jar "$INCIDENT_JAR" redrive "$DLQ_PARTITION" "$DLQ_OFFSET"
```

The CLI reads both exact offsets, verifies the source hash and envelope, and republishes the original Kafka key and value. It makes no group commits. Set `INCIDENT_REDRIVE_KAFKA_CONFIG` to a private Kafka properties file when authentication is required. A successful acknowledgment confirms republication. Inspect the incident or DLQ for the processing result. Source records must still be retained and within the replay window. The bounded evidence and inbox sweeps remove expired samples and deduplication rows. Terminal incident keys and outbox history remain durable in Gate 2 and need capacity monitoring.

## Read-only diagnosis

The managed stack configures diagnosis automatically with a separate read-only bearer credential. For standalone use, set `INCIDENT_DIAGNOSIS_ENABLED=true`, `INCIDENT_DIAGNOSIS_SNAPSHOT_URL=http://127.0.0.1:8082/internal/v1/snapshots`, and supply `INCIDENT_DIAGNOSIS_READ_TOKEN` from private configuration. Set the same credential as `SNAPSHOT_EVIDENCE_READ_TOKEN` on Snapshot Service. The worker needs no MinIO credential. Configure the Snapshot Service at a literal loopback address.

PostgreSQL holds one job and one current fence per owned digest. Kafka replay can only mark the original job notified. A worker polls due jobs and may claim one at a time. It selects the most recent earlier matching success and stores that reference before reading the baseline HTML. An absent baseline gets a 10-minute grace period. The job retries temporary failures and expired leases at most five attempts including the initial attempt, with 2, 4, 8, and 16 seconds of backoff. Restart recovers read-only work after its 45-second lease expires. A superseded owner cannot persist a pin or finding.

Inspect `diagnosis_job.state`, `available_at`, `lease_until`, `retry_count`, `baseline_state`, and `result->>'finding'` to distinguish backlog, missing evidence, integrity problems, denied access, and exhaustion. Findings move open incidents to `NEEDS_REVIEW`. A missing pinned object requires evidence recovery or operator review. Jobs keep the same pin across retries. Keep observation metadata and object storage available for the supported diagnosis window. Capacity tuning, production alerting, and coordinated archival remain readiness work.

An authorized operator may retry the latest eligible investigation attempt through `POST /internal/v1/investigation/retry/{job}` with `{"requestId":"<uuid>"}`. Eligibility includes `EXPIRED`, `ABSTAINED`, `BLOCKED/CONTEXT_LIMIT`, transient `BLOCKED/BUDGET_LIMIT`, `BLOCKED/RATE_LIMIT`, and `BLOCKED/CONCURRENCY_LIMIT`, plus historical `BLOCKED/WORKER_LIMIT` only below the ten-turn cap with all reservation rows settled. The API creates one `investigation_job` successor linked through `retry_of`, preserving every prior job/result and copying its verified evidence/source pin. It rechecks incident eligibility, current activation epoch, source provenance, and evidence authorization; uses a durable request ID for idempotency; and rejects branching, stale or non-latest attempts, unsupported blocked reasons, and concurrent active incident work. A successor may be retried explicitly when it later reaches an eligible terminal state. Retries never happen automatically; the regular worker queue and existing budget accounting process each explicit request.

Investigation source inventory starts from the verified release manifest. When `INCIDENT_INVESTIGATION_REPOSITORY` points to the trusted local checkout, it may additionally discover referenced Java files within the same bank-script module at the pinned commit. These supplemental files are blob-hash checked and read-only; they do not alter the signed release manifest or the Java repair workspace's edit allowlist. Run `./run.sh investigation test` for focused evidence-context/source-discovery checks and the isolated PostgreSQL/Kafka retry-lineage integration cases, including multi-generation retries, fencing/provenance, concurrency, authorization, and idempotency. This command does not touch the regular managed environments and makes no model-provider calls.

## Acceptance tests

Use a disposable database named `incident_gate2_it` with the `vector` extension installed and an isolated Kafka broker. Set `INCIDENT_IT=true`, the service database and Kafka settings, and `INCIDENT_IT_ADMIN_URL` to the same PostgreSQL server's maintenance database. The test role must be able to create fixture roles and interrupt and restore connections to the disposable database. The suite truncates its incident tables and changes retention offsets on its fixed incident topic fixtures.

```sh
./mvnw -pl incident-manager -am -Pdocker-it verify -Dit.test=IncidentIT -Dfailsafe.failIfNoSpecifiedTests=false
```

## Opt-in repair proposal API

Component 11 adds `/internal/v1/repair` for a private worker. Keep the API on a loopback or authenticated private TLS route. The repair API requires the worker bearer token and a random per-claim key with the artifact fence on job operations. Only new eligible READY rows are enrolled. Historical READY rows receive no automatic backfill.

| Setting | Purpose |
| --- | --- |
| `INCIDENT_REPAIR_ENABLED` | Defaults to `false`. Enable alongside `INCIDENT_DIAGNOSIS_ENABLED` after all Incident Manager replicas have migrated and recognize repair slot ownership. Disable worker claims before rolling back binaries. |
| `INCIDENT_REPAIR_TOKEN` | URL-safe bearer credential, injected into both services. |
| `INCIDENT_REPAIR_POLICY`, `INCIDENT_REPAIR_POLICY_SIGNATURE`, `INCIDENT_REPAIR_POLICY_PUBLIC_KEY` | Paths to the approved TSV and its raw 64-byte Ed25519 signature, and the Base64 DER public key. |
| `FAILURE_SOURCE_BLOBS` | Private read-only mount containing SHA-256-named Java bytes staged by the release publisher. The existing release catalog and source manifest settings remain required. |
| `AI_LLM_MODEL` | Defaults to `gpt-5.4-mini` and must match the worker. The alternate supported model is `gpt-6.2-sol`. |
| `INCIDENT_REPAIR_DAILY_MICRODOLLARS` | Reserved maximum spend per rolling 24 hours. Defaults to zero, which prevents model requests. |
| `INCIDENT_REPAIR_REQUESTS_PER_MINUTE`, `INCIDENT_REPAIR_TOKENS_PER_MINUTE` | Rolling limits, defaulting to 8 requests and 100,000 reserved tokens. Four unexpired dispatch reservations can be concurrent globally. |
| `INCIDENT_AI_GLOBAL_DAILY_MICRODOLLARS` | Shared maximum for the combined `investigation_turn` and `repair_send` ledgers over rolling 24 hours. Defaults to zero. Every positive reservation obtains the shared database quota lock before insertion; the first reservation pins the setting and a later mismatch fails closed. |

The signed policy contains one TSV row per enrolled bank, artifact and failure step. Fields in order are bank ID, bundle SHA-256, source manifest SHA-256, operation, page role, step ID, manifest-relative Java path, one-based source line, previous ID, replacement ID, and expected HTML tag. The locator grammar accepts only reviewed CSS ID literals. Review all usages before enrolling a selector constant. The release publisher can add `--retain-source-blobs` to the existing `artifact.py attest` command to stage verified Git bytes in the release directory's `blobs/` subdirectory. Distribute only a read-only copy to Incident Manager. The signed repair policy binds eligibility to the attested manifest. The builder's artifact-to-source attestation still depends on the release trust process.

Configure identical per-agent and shared quota values on every replica. The first reservation records each agent's settings in its existing quota table and pins the combined ceiling in `ai_reservation_quota`. To change a tuple, stop workers and follow an explicit budget migration procedure; do not delete reservation rows. The managed local stack supplies the same configured cap to both per-agent quotas and applies the global cap across both ledgers. Coding jobs allow at most ten sends/claims (five sends per decision stage) within bounded cumulative input/output limits; V17 raises the persisted claim bound without changing existing claim counts. Keep reservation rows through the rolling quota window and associated investigation/replay periods. Repair admission is capped at 32 pending jobs per bank. Diagnose queue age and repair API request/outcome counters without labels containing job IDs or evidence.

## Historical repair knowledge

The managed PostgreSQL image and `run.sh` bootstrap install pgvector in the incident database. With a separately managed PostgreSQL 17 installation, an administrator must install pgvector 0.8.2 and run `CREATE EXTENSION IF NOT EXISTS vector` in the incident database before starting Flyway. Existing data volumes should remain attached at their current path. Fit the extension to the existing server image and platform.

Enable `INCIDENT_KNOWLEDGE_ENABLED=true` alongside the existing investigation and review configuration. Set `INCIDENT_KNOWLEDGE_PROVIDER=local` on an investigation or Java repair worker after running `./run.sh knowledge prepare`. The investigation worker periodically reconciles committed approvals. `./run.sh knowledge index` performs one batch using the existing loopback `INCIDENT_INVESTIGATION_URL` and `INCIDENT_INVESTIGATION_WORKER_TOKEN`. The managed demo supplies isolated synthetic scope, credentials and adapters automatically. No embedding HTTP service runs.

The Apache-2.0 local model is `sentence-transformers/all-MiniLM-L6-v2` at revision `8b3219a92973c328a8e22fadcfa821b5dc75636a` with 384 dimensions. The optional lock pins Sentence Transformers 5.1.2, PyTorch 2.8.0, Transformers 4.57.1, and the Hugging Face Hub dependency. Inference uses two CPU threads and local SafeTensors files. From outside the repository root, set `INCIDENT_EMBEDDING_DIR` to the absolute model cache directory containing the revision subdirectory. The Apple Silicon smoke measured 87 MiB on disk and 487.5 MiB peak inference-process RSS.

`INCIDENT_KNOWLEDGE_TOP_K` accepts 1–5 and defaults to 3. `INCIDENT_KNOWLEDGE_MINIMUM_SIMILARITY` defaults to 0.35. `INCIDENT_KNOWLEDGE_CROSS_BANK` defaults to false and still requires the target bank and artifact in the existing synthetic scope. `INCIDENT_KNOWLEDGE_FAKE` permits the deterministic vector namespace in isolated tests. Real and fake model revisions never share a vector search.

The worker routes under `/internal/v1/investigation` are `POST /knowledge/pending`, `POST /knowledge/{candidate}/store`, and `POST /{job}/knowledge`. The job route requires the active fenced investigation lease. Approval and the latest passed validation must continue to match the candidate hash, revision and activation. Retrieval fails closed if a binding changes. Use `./run.sh knowledge test` for the focused database verification.

## Incident and repair reporting

Set `INCIDENT_REPORTING_ENABLED=true` to expose the read-only report API. The API authenticates with `INCIDENT_INVESTIGATION_OPERATOR_TOKEN`, rejects a worker credential used in place of the operator credential, and sends `Cache-Control: no-store`. It adds no migration or reporting table. Reports are deterministic projections over persisted incident, evidence, diagnosis, investigation, historical retrieval, candidate, validation, review, and publication records.

| Request | Response |
| --- | --- |
| `GET /internal/v1/reports/incidents?limit=20&offset=0&bank=...&status=...&from=...&to=...` | Stable, bounded summary page and total count. `limit` is 1–100; date range is start-inclusive/end-exclusive. |
| `GET /internal/v1/reports/incidents/{uuid}` | Full structured lifecycle report. |
| `GET /internal/v1/reports/incidents/{uuid}/timeline` | Chronologically sorted persisted events and available durations. |
| `GET /internal/v1/reports/usage?bank=...&from=...&to=...` | Aggregated persisted dispatches, token availability, and reservation accounting by model and phase. |
| `GET /internal/v1/reports/incidents/{uuid}/markdown` | Deterministic Markdown projection; no LLM invocation. |

A detail response is structured for clients rather than shaped as a database dump:

```json
{
  "incident": {
    "id": "<uuid>", "bank": "mock-bank", "operation": "LOGIN",
    "status": "NEEDS_REVIEW", "failureOutcome": "FAILURE",
    "failureReason": null, "sourceRevision": "<pinned-revision>", "evidence": []
  },
  "diagnosis": { "investigations": [], "modelTurns": [], "toolCounts": {} },
  "historicalKnowledge": { "status": "RETRIEVED", "matches": [] },
  "candidates": [], "validations": [], "reviews": [], "timeline": { "events": [] },
  "aiUsage": {
    "providerProvenance": "NOT_RECORDED", "dispatches": 0,
    "reservedBudgetUsd": "0", "estimatedInferenceCostUsd": null,
    "actualApiChargesUsd": null
  }
}
```

Empty arrays and explicit nulls reflect the actual workflow state or unavailable persisted metadata; they are not filled with inferred values. The demo response includes persisted findings/evidence IDs, prior and current validation records, the synthetic review, and simulated publication details.

Use `./run.sh report <incident-uuid>` to retrieve JSON, or add `--markdown` to export Markdown. The CLI reads the actual loopback port and separate operator token from the managed mode-0600 `.local/dev/environment.json`. Set `INCIDENT_REPORT_URL` only for an explicitly configured API; HTTP must be loopback and remote URLs must use HTTPS. `INCIDENT_INVESTIGATION_OPERATOR_TOKEN` may override the locally stored operator token. Older local state is upgraded by adding the token without deleting database volumes or workflow records. `./run.sh reporting test` runs the CLI tests and a managed PostgreSQL integration test.

The report distinguishes supported findings from hypotheses, includes evidence identifiers and hashes rather than evidence content, and labels historical matches as advisory. Patch download remains in the existing review API. The timeline never infers absent timestamps: incident creation, complete processing, validation completion, publication time, queue wait, and human review wait may be unavailable. Usage counts durable dispatch rows once. Null token fields mean usage is incomplete or absent. `reservedBudgetUsd` reflects the durable reservation ledger only; actual charges and estimated inference cost are unavailable because provider provenance, pricing, and invoices are not stored. Fake LLM dispatches are not represented as paid provider charges. Publication is not deployment or proof of incident resolution.

The default `./run.sh demo` fetches JSON, timeline, usage, and Markdown from the local Incident Manager after its synthetic second incident reaches approved simulated publication. This supports a future React dashboard through the JSON contract without coupling the dashboard to database schemas.
