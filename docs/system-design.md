# System design

[Agent workflows](agent-workflows.md) · [Detailed architecture](architecture.md) · [Interview demo](interview-demo.md)

Bank Script Repair is a local proof of concept. Java owns execution, verified evidence and durable authorization. Python orchestrates investigation, coding, independent validation and Git publication through restricted interfaces. The bank, fixtures and test credentials are synthetic.

## Overall architecture

```mermaid
flowchart LR
    UI["React dashboard"] --> GW["Loopback gateway"]
    GW --> N["Bank Connectivity Runtime"]
    GW --> I["Incident Manager"]
    N --> W["Bank Connectivity Worker in Docker"]
    W --> B["Synthetic Mock Bank"]
    W --> N
    N --> K["Kafka"]
    K --> S["Snapshot Service"]
    S --> K
    K --> I
    S --> M["MinIO"]
    S --> P["PostgreSQL and pgvector"]
    I --> P
    I --> S
    N --> R["Redis sampling"]
    A["Python agents and workers"] --> I
    A -. "Explicit live mode" .-> O["OpenAI Responses API"]
    A -. "Approved publication" .-> G["Local Git or GitHub"]
```

| Component | Responsibility and main code |
| --- | --- |
| Bank Connectivity Runtime (BCR), Java 21 and Spring Boot | Selects the active artifact, pins each run, and supervises a bounded Docker worker. The worker loads the script and drives Chromium using Playwright. [Runtime](../bank-connectivity-runtime/) · [Worker](../bank-connectivity-worker/) |
| Mock Bank, FastAPI and Python 3.12 | Serves synthetic account and transaction fixtures and switchable layouts. [Mock Bank](../mock-bank/) |
| HintSDK and Snapshot Service | Project sanitized captures and typed runtime signals. Snapshot Service verifies and stores HTML and metadata, and publishes storage receipts. [HintSDK](../hintsdk/) · [Snapshot Service](../snapshot-service/) |
| Incident Manager, Java 21 and Spring Boot | Owns activation, intake, diagnosis, claims, evidence pins, budget, validation and review authorization. Reports are read-only projections of durable records. [Incident Manager](../incident-manager/) |
| Python 3.12 and LangGraph | Executes the bounded investigation and coding graphs. Separate workers run validation, publication and MiniLM reconciliation. [AI platform](../ai-platform/) · [Validation](../infrastructure/validation/) · [Publisher](../infrastructure/review/) |
| React and local gateway | Provides operator and reviewer views, scoped requests, status and provenance. [Dashboard](../dashboard/) |

Maven Wrapper builds Java modules, uv manages Python environments, and Docker Compose runs the loopback dependencies. PostgreSQL provides transactional workflow state. MinIO separates HTML object storage from metadata. Kafka decouples banking execution from evidence processing. Redis provides distributed success-sampling coordination. The deployment reuses the existing activation ledger rather than selecting a newly built bundle automatically. [Detailed design](architecture.md#bcr-run-flow)

## Bank execution and evidence collection

```mermaid
sequenceDiagram
    participant O as Operator
    participant N as Bank Connectivity Runtime
    participant W as Bank Connectivity Worker
    participant B as Mock Bank
    participant K as Kafka
    participant S as Snapshot Service
    O->>N: Request run for a bank and script version
    N->>W: Pin artifact and launch bounded worker
    W->>B: Run Playwright bank operations
    W-->>N: Outcome and bounded HintSDK projection
    N-->>O: Run result after supervision and cleanup
    N->>K: Deliver observation and run evidence asynchronously
    K->>S: Read committed events
    S->>S: Verify HTML, store objects and commit metadata plus outbox
    S->>K: Publish stored receipt and failure metadata
```

A run pins its bank, version, artifact revision and digest. The worker uses a private framed exchange with the runtime. HintSDK sanitizes before the data leaves the worker. Success captures are sampled when enabled. Failures bypass success sampling and have priority in the bounded spool. A browser start, timeout or cleanup problem can appear on a run result or timeline without creating a repair incident. [Execution limits](architecture.md#docker-supervision-and-resource-limits) · [Evidence projection](architecture.md#hintsdk-html-evidence)

## Incident detection and classification

```mermaid
flowchart TD
    F["Stored failure event"] --> D["Deduplicate and verify active artifact"]
    D --> I["Group incident and enqueue diagnosis"]
    I --> V["Verify typed context, capture, baseline and source"]
    V --> R{"Reviewed changed layout and consistent pins?"}
    R -->|Yes| A["Eligible for investigation"]
    R -->|No| B["Record triage and block repair"]
    A --> C["Claim checks evidence before model reservation"]
```

The intake verifies identities and the active registration epoch. A reviewed failure context requires the matching terminal result and the uniquely linked capture. Artifact-scoped grouping uses reviewed normalization policies and otherwise retains exact grouping. Diagnosis verifies the pinned anchor, a compatible earlier baseline and release provenance. Authentication and confirmed infrastructure failures are operational issues. Generic navigation errors and timeouts keep an unknown cause. Ambiguous, missing or conflicting evidence blocks model dispatch or coding readiness. The dashboard exposes the recorded reason. [C21 triage rules](architecture.md#c21-failure-classification-and-negative-scenarios)

## Durable data

These are logical relationships. Snapshot Service and Incident Manager use separate PostgreSQL databases in the same local instance. The evidence relationship carries run and observation identities across the service boundary. Object keys and digests bind the sanitized MinIO payload. Human-readable IDs supplement UUIDs.

```mermaid
erDiagram
    SCRIPT_REGISTRATION ||--o{ SCRIPT_ACTIVATION : versions
    SCRIPT_ACTIVATION ||--o{ INCIDENT : scopes
    INCIDENT ||--o{ DIAGNOSIS_JOB : diagnoses
    INCIDENT ||--o{ INCIDENT_EVIDENCE : retains
    SNAPSHOT_OBSERVATION ||--o{ INCIDENT_EVIDENCE : referenced_by
    DIAGNOSIS_JOB ||--o{ INVESTIGATION_JOB : admits
    INVESTIGATION_JOB ||--o{ INVESTIGATION_TURN : records
    INVESTIGATION_JOB ||--o{ INVESTIGATION_JOB : parents_or_precedes
    INVESTIGATION_JOB ||--o| CODING_TASK_PACKAGE : binds
    INVESTIGATION_JOB ||--o| JAVA_REPAIR_CANDIDATE : produces
    JAVA_REPAIR_CANDIDATE ||--o| PATCH_VALIDATION : current_run
    JAVA_REPAIR_CANDIDATE ||--o{ PATCH_VALIDATION_HISTORY : archives
    JAVA_REPAIR_CANDIDATE ||--o| PATCH_REVIEW : reviewed_by
    PATCH_REVIEW ||--o{ REPAIR_KNOWLEDGE : authorizes
```

Snapshot Service also stores run manifests and a storage outbox. Incident Manager stores its inbox and diagnosis outbox, persisted evidence packets, retry lineage, and per-job retrieval selections. The shared quota row serializes reservations and accounts for `investigation_turn` and the legacy `repair_send` ledger. Flyway owns schema changes. [Snapshot migrations](../snapshot-service/src/main/resources/db/migration/) · [Incident migrations](../incident-manager/src/main/resources/db/migration/)

## Kafka contracts and delivery

| Topic or family | Producer → consumer | Contract |
| --- | --- | --- |
| `ngwi.snapshot.observed.v1`, `ngwi.snapshot.observed.v2` | BCR → Snapshot Service | One logical sanitized observation using the applicable version. The classified envelope carries reviewed failure context when available. |
| `ngwi.run-evidence.observed.v1` / `ngwi.run-evidence.stored.v1` | BCR → Snapshot Service / Snapshot Service outbox → topic | Bounded run timeline, then durable receipt. Incident tooling reads the verified manifest through the Snapshot API. |
| `ngwi.snapshot.stored.v1` | Snapshot Service outbox → BCR | A matching successful-storage receipt can complete the Redis sampling reservation. |
| `ngwi.snapshot.failure-stored.v1` / `.v2` / `.v3` | Snapshot Service outbox → Incident Manager | Metadata-only failures. Managed classified intake uses v3. The earlier versions support compatible deployments and retained history. |
| `ngwi.incident.diagnosis-requested.v1` | Incident Manager outbox → Incident Manager diagnosis consumer | Notification for an already committed diagnosis job. Database work survives a missed notification. |
| `ngwi.snapshot.observed.dlq.v1`, `ngwi.incident.failure.dlq.v1` | Matching consumer → operator recovery | Bounded rejection references. Redrive requires the exact retained source record. |

The consumers use committed data and advance offsets after the durable write or acknowledged dead-letter handling. Each service persists its outgoing event in the same transaction as the relevant metadata. Publisher acknowledgment and database completion can be separated by a crash, so replay may duplicate delivery. Stable event IDs, observation identities, and transactional checks make replay safe and reject conflicting data. The design is at-least-once at the durable boundaries, with bounded capture, buffering, spooling and retention before those boundaries. It does not guarantee capture during outages, atomic cross-system delivery or availability beyond broker retention. [Snapshot delivery](architecture.md#component-8--kafka-delivery-plan) · [Incident replay](architecture.md#replay-pressure-and-operations)

## Security and concurrency

- Banking workers run as isolated non-root containers with bounded resources and cleanup. Catalog selection, verified file digests and the activation epoch bind the executed artifact.
- The gateway uses loopback services, role checks, sessions, explicit proxy paths and CSRF/Origin controls on mutations. Private endpoints use scoped credentials. Backend tokens, the provider key, and the repository-scoped publisher token stay out of browser responses and Git.
- Sanitized projections, bounded source and typed tool payloads cross the agent boundary. Historical text is advisory and screened. Model output cannot authorize an edit, change an activation, approve a candidate or publish it.
- Database row locks and uniqueness constraints serialize admission, revalidation, approval and spend. Queue claims carry leases and fencing tokens. A stale claimant cannot finalize work after reclaim. Stable request IDs and stored turns or receipts prevent duplicate durable effects. A send with uncertain outcome retains its reservation.
- Kafka, MinIO and PostgreSQL are local services in this POC. Production access controls, capacity, coordinated restores and failover require independent verification. [Execution trust boundary](architecture.md#docker-supervision-and-resource-limits) · [Review and recovery](architecture.md#component-13--human-review-and-git-publication)

## Independent validation and human review

```mermaid
flowchart LR
    C["Pinned candidate and reviewed profile"] --> S["Verify source and patch"]
    S --> R["Reproduce original failure"]
    R --> T["Compile and test in Java 21"]
    T --> O["Check target, preservation, authentication and failure behavior"]
    O --> D{"All nine stages passed?"}
    D -->|No| F["Persist failure and block approval"]
    D -->|Yes| H["Reviewer examines exact diff and run"]
    H --> J["Approve or reject"]
    F -. "Human revision creates a successor" .-> C
```

Validation runs against independent synthetic fixtures in isolated environments. Source, patch and original-failure checks precede compile and tests. The target, preservation, authentication and failure checks complete the nine-stage report. Revalidation keeps the replaced terminal run in history. A human revision is a new candidate and needs its own passed validation and explicit approval. [Validation contract](architecture.md#component-12--automated-patch-validation)

## GitHub publication

```mermaid
flowchart TD
    A["Approve exact candidate, run and destination"] --> Q["Durable publication queue"]
    Q --> C["Matching publisher claims a fenced lease"]
    C --> P["Reapply pinned patch and verify destination main history"]
    P --> V["Recheck approval and lease before GitHub writes"]
    V --> B["Create or verify exact repair-base and repair refs"]
    V -. "Temporary API outage" .-> C
    B --> H["Find or open matching GitHub PR"]
    H --> R["Verify returned head, base and marker"]
    R --> F["Record commit and PR URL"]
    H -. "Uncertain response" .-> C
```

The real publisher uses creation-only ref updates and a dedicated base at the source pin. Each retry computes the same commit and reconciles an existing matching PR. The database and GitHub have separate commit boundaries, so an external ref or PR can exist before local finalization. A retry still requires the existing approval and destination. Simulation uses a local bare Git repository and a fake PR adapter. Neither path merges the PR or activates a repaired artifact. [Publication design](architecture.md#component-13--human-review-and-git-publication)

## RAG indexing and retrieval

```mermaid
flowchart LR
    A["Current eligible approval and passed validation"] --> D["Bounded historical document"]
    D --> E["Local MiniLM encoder"]
    E --> P["pgvector index"]
    Q["Claimed incident and scoped query"] --> S["Filter and rank eligible history"]
    P --> S
    S --> K["Persist selected matches"]
    K --> T["Allocate optional prompt context"]
    V["Current pinned evidence"] --> T
```

The reconciler indexes approved candidates with a matching passed run and candidate digest, accepted findings and an eligible current activation. Publication is tracked alongside the approval and its provenance can be joined by candidate, validation run and digest. Raw diffs, raw HTML and reviewer comments stay out of the indexed text. The local MiniLM model produces 384-dimensional vectors. Retrieval filters by eligible model and revision, category, operation and bank scope, and excludes the current incident. The context allocator fits advisory history after mandatory evidence, then records what was retrieved and what was actually included. [Historical repair eligibility](architecture.md#component-15--historical-repair-knowledge)

## Tracing, metrics and budget

```mermaid
flowchart LR
    E["Java and Python workflow spans"] --> O["OpenTelemetry Collector"]
    E --> L["Local structured logs"]
    O --> J["Jaeger traces"]
    O --> M["Bounded span metrics"]
    I["Durable workflow and quota aggregates"] --> P["Prometheus"]
    M --> P
    P --> G["Grafana dashboards"]
```

HTTP and Kafka headers propagate trace context. Durable handoffs use span links. Prometheus labels use bounded operations, outcomes and other fixed dimensions. Trace IDs and operational identifiers belong in traces or logs. Export is bounded and best effort, so a missing trace is not evidence that a durable action failed.

The current managed cap is $1.12 on rolling durable reservations across both ledgers. The server checks eligibility and capacity before issuing a model ticket. Prepared selector investigations and coding attempts are limited to one reservation each. The wider investigation path allows up to ten turns. Recorded tokens, estimated usage, reservations and billed charges are distinct. Default offline fixture runs make zero paid model calls. [Observability runbook](observability.md) · [Shared budget design](architecture.md#component-113--autonomous-java-code-repair)
