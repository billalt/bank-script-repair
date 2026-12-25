# C23 final engineering and release review

Reviewed on 2026-12-25 from `main` at `a8239d7eb5e5b4bfa639d07575129752312acb40`. The release is a **functional local proof of concept** for synthetic banking and controlled Java repair. The review supports a POC release. Production operation of a financial platform requires separate validation.

## Completed components

| Area | Delivered capability |
| --- | --- |
| Banking runtime and evidence | Active artifact selection, isolated Java 21 and Playwright execution, synthetic layouts, HintSDK projections, Redis success sampling, bounded Kafka spool, Snapshot Service, MinIO and PostgreSQL storage |
| Incident management | Deduplicated failure intake, activation-scoped grouping, verified diagnosis, deterministic C21 classification and repair eligibility |
| Agents and source controls | Durable LangGraph investigation with scoped evidence tools, source-pinned coding package, and a single tool-free coding call with abstention |
| Validation and delivery | Independent nine-stage validation, revalidation and human-assisted revisions, digest-bound human decisions, simulated Git publication and explicit GitHub publication |
| Knowledge, operations and documentation | MiniLM and pgvector eligibility, audited prompt allocation, dashboard reports and operational IDs, local traces and metrics, architecture diagrams, and a timed demo guide |

[System design](system-design.md) · [Agent workflows](agent-workflows.md) · [Demo guide](interview-demo.md)

## Findings

| ID | Severity | Evidence and disposition |
| --- | --- | --- |
| H1 | High | **Confirmed and fixed.** A transient Incident Manager disconnect or API error could escape the managed validation or publisher polling loop. The process owner exits with its child, leaving subsequent durable work unserved until an operator restarts it. The publisher also treated a temporary approval verification error as a stale approval. Both loops now defer transport errors, retryable statuses and lost lease conflicts with bounded polling. A temporary verification error leaves the claim recoverable without authorizing additional Git operations. Permanent authentication and contract errors still surface. The validator replays the same finish payload after a temporary failure. There is no change to the reviewed validator bytes or validation profiles. [Validator](../infrastructure/validation/managed_worker.py) · [Publisher](../infrastructure/review/publisher.py) |
| M1 | Medium | **Confirmed inverse lock order.** Investigation retry paths lock attempt rows before the registration lock. Claim and ownership paths take the registration lock first. A conflicting overlap can cause PostgreSQL to abort one transaction. The review did not reproduce a deadlock or observe inconsistent durable state. A consistent lock order and a transaction-level regression are follow-up work. [Investigation queue](../incident-manager/src/main/java/local/bankscriptrepair/incident/InvestigationQueue.java) |
| M2 | Medium | **Confirmed local resource boundary.** The gateway uses one thread per connection and an in-memory session map. Expired entries are removed when their sessions are consulted. These are acceptable for trusted local demo use. Concurrent connection limits, request deadlines, rate controls and regular session cleanup are needed before wider exposure. [Gateway](../dashboard/gateway.py) |
| L1 | Low | **Confirmed onboarding limitation.** Managed startup requires a provisioned Activation Ledger entry. The fresh-checkout path uses the disposable demo, which creates its own synthetic activation. Existing managed startup preserves the authorized epoch. [Local runbook](local-interactive-runbook.md) |

No Critical defects were confirmed. The remaining findings are distinct from the unverified production requirements below.

## Security and reliability assessment

- **Runtime and trust boundaries.** The simulator pins the active artifact per run and isolates browser execution. The dashboard gateway applies local origin checks, CSRF, role checks and fixed routes. Worker, operator, reviewer, validation and publisher credentials have distinct roles where their APIs require them. Provider credentials and the repository-scoped publisher token stay in private local configuration. The system assumes a trusted host owner and local runtime. [Execution](architecture.md#docker-supervision-and-resource-limits) · [Dashboard boundary](../dashboard/README.md)
- **Kafka and database consistency.** Consumers read committed records and advance offsets after durable processing or acknowledged rejection handling. Snapshot metadata and its outbox share a transaction. Incident intake deduplicates identities and rejects inconsistent replays. Leased outboxes, stable event IDs and transactional deduplication handle at-least-once delivery. MinIO, Kafka, PostgreSQL and GitHub have separate commit boundaries. Spool capacity and retention bound replay, and an interrupted cross-system operation can leave material for reconciliation. [Delivery design](system-design.md#kafka-contracts-and-delivery)
- **Redis, concurrency and recovery.** Token-checked Lua operations bind success receipts and prevent a stale sender from clearing a replacement reservation. Deadlines and bounded threads keep Redis stalls from blocking banking indefinitely. Failure capture bypasses the success cooldown. Registration locks and database uniqueness enforce admission and retry rules. A lease or fence protects database updates from stale workers. The identified retry lock-order issue affects availability under overlap. [Sampling](architecture.md#redis-distributed-success-sampling)
- **AI input, tools and candidate provenance.** Synthetic captures are sanitized and treated as untrusted. Strict schemas limit actions. Server-side tools check evidence and source pins and verify citations. Reserved model requests are bounded. The coding worker receives an immutable package with digest-bound application edit ranges and no provider tools. Java constructs the diff from pinned originals, and validation reapplies it against a verified release. These controls constrain model output and reduce prompt-injection impact. They do not establish universal resistance to malicious inputs. [Agent workflows](agent-workflows.md)
- **Validation, approval and publication.** The validator runs reviewed independent checks in isolated containers with time and resource limits. A passed report is tied to the candidate hash and validation run. A corrected patch is a new candidate with a new run. An explicit human decision binds publication mode and repository. Deterministic commits, creation-only refs and the exact PR marker support reconciliation after an uncertain acknowledgment. GitHub writes can become visible before database completion or while a lease or activation changes. [Validation and publication](system-design.md#independent-validation-and-human-review)
- **RAG and accounting.** Historical repairs require accepted findings, an eligible approval and exact candidate/run bindings. Retrieval is scoped and excludes the current incident. The allocator uses the mandatory evidence first and records actual historical inclusion separately from retrieval. The managed $1.12 rolling reservation cap is enforced by a database lock across both ledgers. Uncertain sends retain their reservations. Ledger figures account for reservations, and actual provider charges remain unavailable in the POC. [Knowledge and budget](system-design.md#rag-indexing-and-retrieval)
- **Operational limits.** Worker admission, execution, capture, Kafka buffers and validator sandboxes use explicit bounds. C19 propagates correlation through HTTP and Kafka and links durable work. Prometheus labels exclude workflow identifiers. Jaeger and exporters have bounded retention and can lose telemetry during outages. The seven healthy managed scrape targets measure local availability. Earlier synthetic throughput experiments remain topology-specific. [Observability](observability.md) · [Historical load results](architecture.md#gate-4-measured-results)

In one read-only managed sample, Kafka used about 545 MiB, MinIO 92 MiB, PostgreSQL 45 MiB, Redis 10 MiB and the collector 59 MiB. The AI workers were stopped. This sample describes the observed local containers and excludes the host processes, worker bursts and production capacity.

## Live repair and real publication

The historical live investigation `INV000000010` recorded an HTTP 200 response with 3,657 input and 556 output tokens. Coding attempt `COD000000015` recorded an HTTP 200 response with 3,027 input and 276 output tokens and produced `REP000000004`. Its independent validation `VAL000000004` passed eight stages and failed the final diagnostic check.

The human-assisted successor `REP000000005` preserved the original diagnostic selector while keeping the repaired lookup. Its independent run `VAL000000005` passed all nine stages. A human approved the exact candidate and validation for `billalt/bank-script-repair`. The database records `GITHUB / PUBLISHED` and matches the open PR head `def3def84a532b939bca55fac7a016633b9acc6e` and pinned base `d0f0a8b3603dc676b71c9c03d54d12dfd33dcd27`. The still-eligible 384-dimensional MiniLM entry joins back to that approval, validation report and candidate hash. The live attempts retrieved zero historical matches. Advisory retrieval and prompt inclusion are demonstrated separately by the offline workflows. [Open PR #1](https://github.com/billalt/bank-script-repair/pull/1) · [Historical verification](progress.md#c201--first-live-github-publication--2026-12-24)

## Verification

| Check | Result |
| --- | --- |
| `./run.sh validation test` | 15 passed, including transient polling recovery, idempotent finish retransmission and a disconnected transport |
| `./run.sh publication test` | 13 passed across managed lifecycle and publisher tests, including temporary verification failure, polling recovery and lost GitHub response reconciliation |
| `./run.sh demo --observability` | 26 stages passed, including cleanup of the disposable services. A simulated approval verification outage left no repair branch and the publisher reclaimed the work after lease expiry. Eight negative scenarios produced zero model calls and reservations. The positive scenarios used four fixture calls, zero paid calls and zero reserved microdollars. |
| `./run.sh publication integration-test` | Nine transaction validation stages passed. The publisher reconciled a lost Mock GitHub response with exactly one simulated PR. The 384-dimensional local MiniLM entry retained review and publication provenance. The incompatible baseline was blocked before reservation. Zero paid model or embedding calls. |
| Local lifecycle and documentation | 46 lifecycle, artifact and infrastructure unit tests passed. The shell syntax and guide checks passed, and all 11 Mermaid diagrams rendered in Chromium. |
| Recent C21 regressions reused | 47 focused Java checks, 22 dashboard checks, 10 gateway checks, 10 mock provider checks, 18 demo unit checks, three fixture-proof checks, nine-stage accounts validation, and PostgreSQL/Kafka coding transport and reporting. Their relevant logic was unchanged. |
| Managed profile and GitHub | Read-only verification matched the C22 baseline across 12 durable tables, credentials, attestation catalog and activation settings. The dashboard returned HTTP 200 and seven Prometheus targets were up. Both AI polling workers were stopped. GitHub publication and MiniLM provenance remained intact. |

C23 used only synthetic offline workloads for new verification. The existing managed profile stayed on its verified C21 deployment. The managed artifact remains V1 at epoch 1 and PR #1 remains open.

## Production considerations and future work

- Establish a supported deployment topology with authenticated network boundaries, managed secrets, least-privilege identities, role isolation, and reviewed data retention and privacy policies. The current loopback setup and synthetic credentials are for local operation.
- Verify broker and Redis failover, and coordinated PostgreSQL/MinIO backup and restore. Measure concurrency, storage pressure, and recovery against the intended workload. Validate worker lifecycle and escalation for stuck claims, and align the retry-path lock order.
- Expand independent behavior and negative tests with governed evidence, held-out layouts and repeated model evaluations. Review provider accounting, spend ceilings, trace retention and alarms against operational requirements.
- Exercise repository rules, stale-base recovery, human approval and rollback under the intended GitHub policy. Adoption of a published patch on main and activation of an artifact are separate audited decisions.
