# Project progress

## Current scope

The project is a local proof of concept for learning and demonstrating autonomous investigation and Java bank script repair. Current gates assess representative synthetic cases and working end-to-end behavior. Earlier production and scale assessments remain historical context.

### C11.2 bounded context and retry lineage follow-up · 2026-12-14

- Explicit operator retry accepts only the latest eligible terminal investigation attempt, including retry successors: `EXPIRED`, `ABSTAINED`, `BLOCKED/CONTEXT_LIMIT`, and transient `BLOCKED/BUDGET_LIMIT`, `RATE_LIMIT`, or `CONCURRENCY_LIMIT`. Legacy `BLOCKED/WORKER_LIMIT` is eligible only below ten reservation rows with every reservation settled. Other blocked reasons, including correction exhaustion, remain ineligible by default.
- Attempts form a linear `retry_of` chain. The existing unique-successor constraint, row locking, idempotency key, latest-successor check, and active-incident-job check prevent branches, duplicate successors, and concurrent active attempts. Operator authorization, incident/evidence eligibility, active activation epoch, source provenance, spend reservations, and the ten-turn per-attempt cap remain enforced. Previous attempts and results are not rewritten; no schema migration was needed and no automatic retry loop was added.
- The dashboard exposes retry for the latest eligible attempt and successor, labels the stop reason, and only offers legacy `WORKER_LIMIT` retry below ten settled turns. Incident Manager remains authoritative and rejects stale or otherwise ineligible attempts.
- The isolated PostgreSQL/Kafka integration passed four variants (`EXPIRED`, `ABSTAINED`, `BLOCKED/CONTEXT_LIMIT`, bounded legacy `BLOCKED/WORKER_LIMIT`). Each checks operator authentication, competing requests (one successor), same-request idempotency, conflicting request rejection, a second generation, ancestor rejection, unchanged prior state/result, identical evidence/source pins, and a zero-cost offline reservation. `./run.sh investigation test` passed 23 investigation, 6 coding, 2 deterministic fixture, and 7 Java contract/source-discovery tests, plus all four database-backed variants. `./run.sh dashboard test` passed 17 frontend and 7 gateway tests and the production build.
- The read-only live ledger confirms latest attempt `755413a9-d887-4610-9263-503a62802778` is `BLOCKED/WORKER_LIMIT` after seven turns, all settled. Its incident remains `NEEDS_REVIEW` at active epoch 1. Rolling 24-hour reservations are 392,000 of 1,120,000 microdollars, leaving **728,000 ($0.728)**. This covers one full ten-call investigation reservation ceiling of $0.560, leaving $0.168; it cannot guarantee both a full investigation and a full ten-call coding job at current ceilings. Historical actual provider charges are unavailable.
- Recommended third live test: use the isolated `ngwi-live-c17` project. Reload this implementation with the private key and existing model/budget settings using `DEV_PROJECT=ngwi-live-c17 DEV_STATE_DIR="$PWD/.local/ngwi-live-c17" ./run.sh restart`, then verify `./run.sh status` reports live mode. Open `http://127.0.0.1:18184`, sign in as operator, open incident `377bae6b-580f-408e-926b-00c164cf2fc4`, and choose **Retry investigation** on attempt `755413a9-d887-4610-9263-503a62802778`. Accepted findings automatically admit the coding job; the shared reservation guard will reject work when funds are insufficient, so the remaining ceiling cannot guarantee a full ten-call coding attempt. This procedure was not executed here.
- No paid calls, actual live retries, budget changes, managed-service restarts, or managed-data writes occurred. Existing managed environments remain running.

- The second persisted live investigation (`755413a9-d887-4610-9263-503a62802778`) stopped after seven completed turns because the eighth context exceeded the fixed 16,000-unit input cap: after receipt compaction and source excerpt minimization, the byte-based estimate was 16,404. Context construction returned no prompt and the worker recorded the generic `WORKER_LIMIT`; it did not dispatch an eighth model request. The ten-turn limit, durable budget, and provider rate limit were not the cause. No live request or record mutation was made during this follow-up.
- Investigation and coding prompts now target 15,232 units, retaining 768 units of headroom under the unchanged 16,000-unit cap. Compaction removes duplicate snapshot metadata and merges overlapping source reads while preserving receipt IDs, source digests, exact source ranges, and provenance. It compacts low-priority tool history before prioritizing failure-frame/source lines. The coding prompt uses the same headroom policy and keeps cited source ahead of repeated receipts and optional RAG.
- Investigation guidance now generically traces failure frames through classes and referenced constants, searches before additional reads, avoids unmotivated adjacent reads, distinguishes a baseline that was never requested from one confirmed unavailable, and directs targeted rereads when an excerpt was omitted. It does not prescribe bank-specific sequences. Complete durable receipts remain unchanged in PostgreSQL.
- Context exhaustion, turn/correction limits, budget exhaustion, rate limits, and concurrency limits now have distinct durable diagnostic codes. Reserve responses carry a bounded code; stop requests carry a typed reason under the existing lease/fence checks. Existing generic `WORKER_LIMIT` records remain historical.
- Replayed the two persisted histories through the current builder using read-only database access. With the unchanged 16,000 cap, target 15,232, and model/schema framing included, the first history's largest real dispatch context was 15,225 (775 headroom). The second history's formerly blocked eighth context is 15,216 (784 headroom); its seven actual dispatch contexts also fit (largest 15,183). The implementation's 768-unit reserve is therefore preserved with 7–16 units beyond the reserve in these largest replayed prompts. These estimates use the existing byte-based estimator, not provider token counts.
- Focused offline verification passed 23 investigation tests, six Java repair context tests, two deterministic demo-model tests, and seven focused Java contract/source-discovery tests (38 total; no failures or skips). Stress coverage exercises ten-turn histories, large and duplicate receipts, source retention and citations, context limits, repeated requests, compact inventory decoding, diagnostic codes, and coding-context compaction. Self-review also added a regression ensuring explicitly empty visible source ranges never become a full-span citation. The run.sh integration command and isolated PostgreSQL/Kafka retry gate subsequently passed; details are above.
- The original root attempt is `ABSTAINED` with retry successor `755413a9-d887-4610-9263-503a62802778` (`BLOCKED/WORKER_LIMIT`). This follow-up makes that latest, settled seven-turn legacy attempt explicitly retryable while retaining its history and source/evidence pin.
- No provider calls, embedding calls, retries, budget changes, service restarts, or managed data changes occurred. Paid spend for this follow-up was $0; provider actual charges for historical calls remain unavailable. Both managed environments were left running.

### C11.2 evidence and context management follow-up · 2026-12-13

- Replayed the persisted first live investigation offline from its ten saved turns. Source excerpts returned in early turns were omitted from later provider context while their evidence IDs remained; the final abstention accurately noted the missing context. The READ_SOURCE chain also omitted the referenced selector-constant class because it was absent from the release source manifest. The job never requested the pinned successful V1 baseline, so its availability was not tested. This task made no provider request and changed no persisted records.
- Context compaction now preserves bounded source text together with receipt ID, file, digest and exact line range, plus critical runtime match/navigation signals, frames and sanitizer provenance. Raw HTML, redundant receipt detail and repeated receipt payloads are compacted first. Pinned baseline state is explicitly distinguished from retrieval and verified unavailability.
- Incident Manager discovers bounded related Java source from the attested local Git commit. Discovered entries are digest-verified and read-only; candidate-edit authorization and immutable release metadata are unchanged. The worker flags repeated identical successful evidence requests with `INVESTIGATION_DUPLICATE_REQUEST`, allowing its existing correction mechanism to guide the next decision.
- Exact-prefix replay builds all ten original model contexts offline within the existing 16,000-byte input cap. The final context retains zero matches, failure frames, source digests and line-range provenance for all five successful source receipts, including the source excerpt around failure-frame line 25; three identical reads are represented once with their receipt aliases. The pinned baseline is explicitly marked `NOT_REQUESTED`.
- The initial focused baseline passed **21 tests** (16 Python investigation/source-discovery tests and 5 Java source-discovery/diagnostic tests). Follow-up regression coverage added offline fixture compatibility and bounded coding-context compaction; the final focused run passed **28 tests** (16 investigation Python, 5 Java, 2 offline fixture, and 5 Java-repair Python tests), with no failures or skips. `sh -n run.sh` and `git diff --check` passed.
- The committed-revision full isolated demo passed **25/25 stages in 179.839 seconds**, with no skipped or failed stages. It verified the complete offline workflow, C15 retrieval for a subsequent eligible incident (one eligible item in each agent context; cosine similarities 0.5345 and 0.8315), both actual agent contexts receiving historical knowledge, and the C16 report from persisted records. Offline model dispatches and local deterministic embeddings incurred no paid API charges. The coding agent successfully completed its seven-turn fixture run after evidence-preserving compaction; all validation, review, and simulated publication stages passed. An earlier attempt ended with `PROCESS_CLEANUP_FAILED` during the dashboard-triggered operator script run; the NGWI supervisor recovered the container, and the subsequent full run passed the same browser action.
- The follow-up changes compact redundant coding context before removing citation guidance, keep accepted/current source excerpts and exact provenance ranges aligned, and preserve compact history markers expected by the offline fixture. No evidence requirements or validators were weakened. Both managed environments and their persisted records were preserved; no live retry, spend change, service restart, paid API call, or C18 work was performed.
- Historical readiness check before this extension: the preserved target attempt was `ABSTAINED`, and the retry endpoint then accepted only `EXPIRED`. The read-only ledger showed 560,000 microdollars reserved against a 1,120,000-microdollar cap at that earlier check. The extension below now supports explicit operator retry of either eligible root terminal state; the prior attempt remains preserved.

## Roadmap

- **Component 1 · Project scaffold — complete.** Monorepo structure and local tooling established.
- **Component 2 · Mock Bank — complete.** Synthetic fixtures, signed sessions, two layouts, and runtime layout switching.
- **Component 3 · Java Bank Script — complete.** Shared API, Playwright login and extraction, standalone CLI, structured failures, and end-to-end tests.
- **Component 4 · NGWI Simulator — complete.** The versioned script registry, strict execution models, isolated Java worker, Docker supervision and crash recovery, resource limits, loopback REST API, end-to-end tests, and final review are complete through Step 4.12.
- **Component 5 · HintSDK — complete.** Optional HTML capture, browser-side sanitization, structural hashing, concurrent success sampling, authenticated worker IPC, and final review are complete.
- **Component 6 · Redis distributed snapshot sampling — complete.** The optional sampler, acceptance tests, final review, and full regression are complete through Step 6.4.
- **Component 7 · Snapshot storage — complete.** The snapshot service, asynchronous delivery, and local development automation are complete through Step 7.5.
- **Component 8 · Kafka delivery — complete through Gate 4.** The [approved direction](architecture.md#component-8--kafka-delivery-plan) targets 15,000 banks and covers durable offset handling, Redis cooldowns, and reliable post-storage failure events.
- **Component 9 · Incident management and diagnosis — Gate 4 readiness verification complete.** The [Incident Manager](architecture.md#gate-4-measured-results) met the local intake target. Production approval depends on topology, diagnosis-capacity, and restore testing.
- **Component 9.1 · Dynamic DOM normalization.** Reviewed account and transaction cardinality can vary without changing the normalized structure. [Design and rollout](architecture.md#component-91--dynamic-dom-normalization)
- **Component 10 · Failure classification and AI diagnosis preparation.** Gate 3 readiness verification complete for a controlled rollout. [Component 10 verification](architecture.md#gate-3-readiness-verification)
- **Component 11 · AI Java Repair Agent.** Gate 3 evaluation completed. Production rollout remains gated on quality, provenance and capacity. [Component 11 verification](architecture.md#component-11-gate-3-verification)
- **Component 11.1 · Generalized evidence collection.** Bounded run timelines and authenticated evidence retrieval. [Architecture](architecture.md#component-111--generalized-evidence-collection)
- **Component 11.2 · Autonomous investigation — POC complete.** Opt-in read-only investigation with job-scoped tools and durable evidence requests. GPT-6.2 Sol demonstrated grounded findings and abstention. [Paired comparison](architecture.md#paired-comparison-and-poc-decision)
- **Component 11.3 · General Java repair — functional POC complete.** Live single-selector, multi-file, pagination and abstention cases passed. [Architecture](architecture.md#component-113--autonomous-java-code-repair)
- **Component 12 · Automated patch validation — POC complete.** Three synthetic repairs passed the independent Java 21 and Mock Bank checks. The Incident Manager report records C13 eligibility. [Architecture](architecture.md#component-12--automated-patch-validation)
- **Component 13 · Human review and Git publication — POC complete.** Review, revalidate, and approve pinned candidates. A separately enabled publisher can open a PR. [Architecture](architecture.md#component-13--human-review-and-git-publication)
- **Component 15 · Historical repair knowledge — POC complete.** Committed repairs feed a scoped pgvector knowledge base for the investigation and coding agents. [Architecture](architecture.md#component-15--historical-repair-knowledge)
- **Component 16 · Incident and repair reporting — POC complete.** Authenticated read-only JSON, timeline, usage, and Markdown reports project authoritative workflow records without duplicating incident state. The offline demo verifies reports for a knowledge-informed, validated, revalidated, synthetically approved, simulated-published incident. [Architecture](architecture.md#component-16--incident-and-repair-reporting)
- **Component 17 · Professional React dashboard — local POC complete; interactive managed runtime integration verified for the supported synthetic login repair.** Ordinary startup now integrates Kafka-backed failure intake, safe synthetic activation, persistent C11–C13 workers, the C15 ingestion worker, explicit offline/live modes, and the dashboard layout control. The complete repair-to-review path was exercised through the normal managed stack. See limitations below. [Architecture](architecture.md#c17-interactive-managed-runtime-follow-up)

### C17 live embedding path correction · 2026-12-12

- Standardized `INCIDENT_EMBEDDING_DIR` to mean the exact prepared MiniLM revision directory. Managed live startup validates `config.json` and `model.safetensors` there; `repair_worker.knowledge.model_path()` now resolves that same directory directly. When unset, the pinned default remains `.local/embedding-models/<revision>`.
- Investigation, coding, and knowledge workers already inherit one shared environment, so the same local provider and model path reach all three without changing deterministic offline fake embeddings or their provenance. Added path-contract regression tests and documented isolated live startup.
- The existing cached model is compatible with Python 3.12 and arm64 and produces 384-dimensional vectors. CPU execution is used because MPS is unavailable. Live preflight was verified with test-only credentials and no provider request. Paid inference remains unexecuted.
- Verification: 3 focused managed-startup tests and all 12 knowledge-worker tests passed. The real local-model smoke loaded the pinned model, emitted a normalized 384-dimensional vector (norm 1.00000004), and reported 6.358-second cold start with 510,689,280-byte peak RSS. `git diff --check` and `sh -n run.sh` passed. The existing `run.sh up --live-ai` path remains the integrated entry point; no full demo or service restart was needed.

## Unified local demonstration

- `./run.sh` exposes the existing managed lifecycle and smoke tests. `./run.sh demo` starts an isolated synthetic stack and runs extraction, failure, evidence delivery, investigation, Java repair, validation, review, revalidation, synthetic approval and local Git publication.
- Offline mode uses receipt-driven model fixtures, deterministic embeddings, and a file-backed fake GitHub adapter. The separately opted-in `--live-ai` mode keeps the durable model budget and still publishes only locally.
- Run conditions, spending configuration and the JSON report location are documented in [Run the POC](../README.md#run-the-poc).
- Before C15, two full offline runs completed in 94.6 and 90.6 seconds. Each run passed 19 stages, verified two accounts and ten transactions, passed all nine C12 checks on both validation runs, and published the exact approved patch to its disposable Git remote. Each used ten fixture model turns and zero paid calls. The focused suites passed 84 tests across local orchestration, Mock Bank layouts, validation and publication.

## C17 interactive managed runtime follow-up

The managed C17 follow-up adds an operator-only retry for terminal expired or abstained top-level investigation attempts. It preserves history, rechecks current activation/evidence eligibility, and creates a durable child attempt on the same incident with idempotency and active-attempt database constraints. The retry runs through the existing workers and spend limits. Manual interactive verification against the persisted incident is complete.

- Ordinary startup now uses Kafka-backed ordered evidence, provisions artifact-scoped selector classification/source attestations, and idempotently activates only the verified default synthetic artifact. Conflicting or incomplete Activation Ledger transitions stop startup.
- The reported historical run `99469f79-db7c-47c7-93a9-c240035e3bc4` remained stored as evidence but had no transactional failure-outbox event, and mock-bank/v1 had no activation at that time. It was not replayed or edited. The normal startup path now enables the existing outbox route and activation before future operator runs.
- Investigation, coding, C12 validation and C13 publication workers run persistently under the existing process owner. Incident Manager advances eligible work through its existing durable queues. Human approval remains explicit, and publication remains local/simulated.
- V14 permits zero-cost deterministic offline dispatch rows while preserving positive live reservations; the forward migration does not rewrite existing spend records.
- Offline is the default and uses deterministic model/embedding fixtures. `--live-ai` explicitly opts into the existing OpenAI provider and requires a private key plus bounded reservation preflight. No paid model calls are made during this work.
- The dashboard operator can switch Mock Bank V1/V2 through the fixed admin route. Runtime provenance and verified owner process status are displayed without exposing worker credentials.
- The existing V15 retry lineage now also accepts `ABSTAINED` root attempts, retaining the prior result and evidence pin. The operator-only dashboard action offers retry for `EXPIRED` and `ABSTAINED` attempts and suppresses it when a successor already exists. Active activation/source/evidence checks, request idempotency, one-successor and active-attempt constraints, fencing, and the ten-turn limit are unchanged. No schema or migration change was needed.
- Follow-up verification ran the focused retry integration in a fresh isolated PostgreSQL/Kafka project (the 49 prior focused tests were reused, not rerun). Both parameterized cases passed for `EXPIRED` and `ABSTAINED`. Each verified worker-token rejection, concurrent retries yielding one queued successor and one conflict, same-request idempotency, conflicting second successor rejection, unchanged prior terminal status/result, identical copied evidence/source pin, worker claim, and zero offline reservation. A test-only assertion was corrected to read PostgreSQL's boolean as `Boolean`. The isolated services were stopped; neither existing managed environment was restarted or modified. `./run.sh investigation test` now includes this integration runner.
- Read-only ledger check (2026-12-14) found zero reservations in the rolling 24-hour ledgers against the configured 1,120,000-microdollar cap; the full USD 1.12 is available. Both investigation and coding use GPT-6.2 Sol, with 56,000 microdollars per turn; the maximum ten-turn investigation plus ten-turn coding reservation is USD 1.12, leaving no headroom if both consume their full limits. The target incident remains `ABSTAINED`; no retry or paid call was made. The existing `ngwi-live-c17` managed stack is healthy and running in live mode; it was only queried, not restarted.
- Focused checks passed: 53 Python orchestration/demo/worker tests and three Incident Manager investigation tests. The selector repair was exercised through the actual dashboard and persistent workers: V1 extracted two accounts and ten transactions; V2 failed as expected and generated incident `362e45f8-f853-4eac-bb69-b212a4269e4d` from run `aca8377e-8570-4485-911f-b77e4fe7f436`. Investigation `ecd9da44-f41f-46ef-b9bf-de625b1a28d1` and candidate `1c3996f9-0f55-46aa-8490-8ddaa39afa42` completed; both independent validations passed; explicit reviewer approval produced simulated publication on `repair/1c3996f9-0f55-46aa-8490-8ddaa39afa42`, commit `e1d01ed5dd7aebe9442a9f5ab6345258e3285d48`, fake PR `https://example.invalid/local/repairs/pull/1`. The C15 worker indexed the approved repair. Restart preserved workflow state and matching activation remained a no-op.
- A distinct subsequent `LOGIN` incident in the full managed offline demo (`c1d9c1e2-b3e7-4c24-b97e-18f127d0586e`) retrieved the eligible approved repair in both actual agent requests. The Investigation Agent matched candidate `873f16a7-58af-4b1e-ac37-db9fc3d3e31d` at cosine similarity `0.5345225`; the Coding Agent matched it at `0.8315218`. Both candidates were grounded in current incident evidence. The earlier `GET_TRANSACTIONS` case correctly returned no `LOGIN` match under operation filtering.
- The final committed-source `./run.sh demo` passed **25/25 stages in 179.013 seconds**. It validated candidate `873f16a7-58af-4b1e-ac37-db9fc3d3e31d`, revalidated and explicitly approved it, simulated publication, indexed it, and verified subsequent same-operation retrieval. The C16 report and C17 browser/review flows passed. The primary failed run was `952ee715-c7f4-45d2-82c0-ce7946e1f99e`; its incident was `7f59381f-6bbc-4d6a-b1ee-ca5c600470a2`. Subsequent C15 candidate: `d19b7607-8a84-4d47-8124-67d7bc5da23e`. Publication used simulated commit `d00a9914f90ccf2b8bd528e3ee1d89cf7b9a5620` and fake PR `https://example.invalid/local/repairs/pull/1`.
- The final demo made **30 deterministic model dispatches, zero paid calls, and zero durable inference reservations**. Its C16 report recorded offline fixture usage, zero reserved cost, and unavailable actual provider charges; no cost was represented as paid inference. `git diff --check` and `sh -n run.sh` pass.
- Finalization verification ran `./run.sh demo` against implementation commit `83871d072665bfcd241e32f7bce75619600fe5e3`: **25/25 stages passed in 175.903 seconds**. It verified V1 extraction, V2 selector failure and incident intake, retry-capable worker workflow, all nine C12 validation stages, explicit approval, simulated publication, actual C15 retrieval by both agents in a distinct synthetic incident (similarities 0.5345 and 0.8315), C16 persisted reports, C17 browser review, stale approval rejection, and cleanup. Dispatches remained deterministic/offline; paid calls and inference reservations were zero. The isolated demo restored V1 and stopped only its disposable services.
- Startup recovery follow-up: V15 adds a separate retry attempt lineage; the first migration draft exposed that V10 had already replaced the original per-incident unique constraint with a partial index. The migration was corrected to drop the actual V10 index only. On the existing default environment, V14 and V15 applied successfully and activation epoch 1 remained unchanged.
- The expired investigation `76ee37b8-d550-41b9-a4d3-56b7663e8e95` was retried from the authenticated operator API on the same incident `39f06b7b-647c-4d69-8b9e-aff96d11f7ed`. New attempt `f2185909-2e59-47e0-b494-141a349f2ed2` completed eight offline turns at zero reserved cost; an identical request returned the same attempt and a different request for the same expired parent returned HTTP 409. The first candidate `5647e0d1-964d-4ed8-950d-9992b870f473` was revised after review found positional selectors and missing test coverage. Final candidate `9f336903-762b-48a8-b833-5d254f3d2b8f` passed all nine C12 checks in validation run `f2df5c56-9049-47ae-8f3a-76c67b31c0b5`; six focused Java 21 selector and V1/V2 compatibility tests passed. Human approval was persisted for validation run `f2df5c56-9049-47ae-8f3a-76c67b31c0b5`, and simulated publication completed on branch `repair/9f336903-762b-48a8-b833-5d254f3d2b8f`, commit `fff2cd6abd105b879b6626fd33d2741265298a44`, with a fake `example.invalid` PR URL. PostgreSQL contains the corresponding 384-dimensional offline embedding and candidate/approval/source provenance; the candidate appears in the eligible knowledge view. Three recorded retrieval contexts are for the same incident and correctly exclude its own repair, so a distinct post-index managed retrieval has not yet been observed. `knowledge.log` had no ingestion line; the persisted database record confirms indexing. The original expired attempt and source activation remain unchanged.
- The default `./run.sh up` stack was started successfully in offline mode, and a second invocation confirmed all services/workers ready with the same activation and no new epoch. It remains running at the configured default ports. Only the disposable verification project was stopped, with its volumes retained.

## Component 15 · Historical repair knowledge

- The approved selector repair was indexed once after C13 approval and retrieved by both agents for a distinct incident. The deterministic demo scored 0.5000 for investigation and 0.8485 for coding. The local model smoke scored 0.5825 and 0.8694 through PostgreSQL with the same fake LLM fixtures. Both agents still cited current evidence.
- On Apple Silicon and Python 3.12, the pinned MiniLM model used 87 MiB of local model files, peaked at 487.5 MiB RSS, and took 6.331 seconds for cold initialization and its first embedding during the smoke. A standalone local probe scored a related selector pair 0.6905 and unrelated pagination text 0.1238. These results verify the plumbing and a semantic example. They do not measure real-model repair quality.
- Database integration checks cover selector and pagination retrieval, idempotency, recovery, incompatible vectors, approval eligibility, supersession, and metadata and bank scope. The demo retains named volumes and generated local reports after cleanup. No paid LLM or embedding calls were made.
- `./run.sh test`, `./run.sh knowledge test`, and both 20-stage demonstrations passed. The final deterministic run took 94.140 seconds. The local embedding run took 99.686 seconds. The affected Python and orchestration suites passed 52 AI platform, 26 orchestration, 48 Mock Bank layout and five publisher tests.

## Component 16 · Incident and repair reporting

- Incident Manager exposes authenticated read-only paginated summaries, incident reports, timelines, aggregated usage, and Markdown downloads. Reports join authoritative incident, diagnosis, evidence, investigation, knowledge, candidate, validation, review, and publication records on demand; no new table or migration is required.
- The managed run.sh lifecycle enables the endpoints with a distinct operator token persisted in the existing mode-0600 local state; the report CLI reads it without printing it. Existing local state receives the token on setup without deleting volumes or history.
- Timeline events use persisted timestamps only. Missing incident creation, job completion, validation completion, and publication timestamps remain unavailable. Queue, processing, and human wait durations are null unless durable timestamp pairs exist. Usage reports count persisted dispatches and tokens, distinguish budget reservations from cost, and leave estimates and actual charges unavailable because provider provenance and pricing are not stored.
- `./run.sh reporting test` runs focused CLI and managed PostgreSQL checks. The default demo's C16 stage obtains JSON, timeline, usage, and Markdown through the local API for its second incident. Exact full-demo results and duration are recorded in the execution report under ignored `.local` output.
- Final focused Python CLI/demo/orchestration checks passed **13 tests**. The managed pgvector/PostgreSQL report integration passed its end-to-end JUnit test, including authorization, filter ordering, null-cost semantics, Markdown, and read-only assertions.
- Final `./run.sh demo` passed 21/21 stages in 125.211 seconds with zero skipped stages and zero paid calls. C16 reported a persisted `NEEDS_REVIEW` incident with failure operation `LOGIN`, one evidence receipt, two investigation/coding retrieval matches, one Java candidate, two passed validation records, synthetic approval, and simulated publication. It counted ten fixture dispatches, displayed `$0.560000` reserved budget accounting, and left actual charges unavailable. JSON and a 5,086-byte Markdown report were generated from the running API.
- Structured JSON supports the future React dashboard. Markdown is deterministic and does not invoke an LLM. Reports exclude prompts, raw HTML, credentials, lease keys, and patch contents; complete diff download remains with the existing review API.

## Component 17 · Professional React dashboard

- Added a React/TypeScript/Vite/Tailwind interface, pinned npm lockfile, focused frontend tests, and a Python same-origin gateway. Operator and reviewer roles use mode-0600 local passwords and server-side bearer tokens; the gateway allowlists backend operations, checks Host/Origin/CSRF, binds to loopback, and authorizes snapshot reads against incident evidence references.
- Added a dense overview, registered bank/script execution, reports and usage, health, and incident review. Incident detail is full-width with Summary, Investigation, Evidence, Historical Knowledge, Repair, Validation, and Timeline tabs. Findings render as structured facts and hypotheses with a collapsed raw-data view. Historical matches group by candidate and identify agent provenance. Repair diffs support unified and side-by-side Java-highlighted views.
- Review actions remain bound to authoritative candidate digest and validation state. Revalidation, rejection, manual source revision, approval, and publication retry use the actual C13 APIs; Incident Manager continues to enforce eligibility and C12 validation. Stale `409` clears confirmation and requires reviewer reinspection. Duplicate pending submissions are disabled.
- `run.sh` builds/caches the frontend, starts and owns the gateway, includes it in status/logs/restart/down, and exposes dashboard startup/credentials/testing commands. The existing synthetic demo now verifies browser operator execution, persisted review and publication, report download, failed publication recovery, and backend rejection/stale-approval paths. Dashboard screenshots remain ignored under `.local/c17-final-screenshots/` and `.local/ngwi-test-*/`.
- Final focused verification: **10 frontend tests** and **6 gateway security/route tests** passed; the production TypeScript/Vite build succeeded. Tests cover review actions, stale state, duplicate prevention, theme selection, incident tabs, findings/history grouping, diff modes, role boundaries, CSRF/origin rejection, explicit routes, and credential non-disclosure.
- Final managed default offline `./run.sh demo` passed **25/25 stages in 159.910 seconds**, with zero skipped or failed stages. Real browser checks loaded persisted incident and historical knowledge, opened the candidate diff and validation, approved against the digest/run, downloaded the patch and Markdown report, executed the registered script (2 accounts, 10 transactions), and confirmed simulated publication. Additional backend checks created a new manual revision, observed independent validation fail, persisted explicit rejection, confirmed stale approval returned HTTP 409, retried a controlled failed publication successfully, and exercised idempotent revalidation. Source and active script were preserved and the synthetic layout/services were cleaned up.
- The run recorded 20 deterministic model dispatches and zero paid calls. Its $1.12 durable reservation is synthetic budget accounting, not inference spend; actual provider charges were unavailable. No OpenAI provider changes or real GitHub publication occurred. Updated local screenshots are under `.local/c17-final-screenshots/` and are not tracked.
- The dashboard is a local POC: no production identity provider or multi-user directory, no safe worker-process health API, and no deploy/activate action. Unsupported health remains `UNKNOWN`; dashboard publication status is not deployment or incident resolution.

## Component 11.1 · Generalized evidence collection

- Added opt-in worker protocol v3 and a v1 run manifest alongside existing snapshot events. Added independent relay validation, bounded typed telemetry, a Kafka manifest lane, immutable PostgreSQL storage with an outbox receipt, and authenticated ordered retrieval.
- Added synthetic intermediate, paginated and changed-hierarchy pages. The existing V1 bank script still applies its original navigation and extraction rules. Existing snapshot sanitization, integrity, baseline selection, incident fingerprints and C11 locator repair remain on their existing contracts.
- The quality gate confirmed Redis success cooldown explains absent HTML for pagination and hierarchy. Failure HTML still persists during the same cooldown. Added explicit capture decisions, one-to-one reference linking, strict manifest decoding and collector thread confinement.
- The pagination fixture exposed five transactions per account, while the unchanged script returned two and reported success. Evidence can support triage, and business completeness requires independent behavioral validation. No bank-specific detection rules were added.
- Passed 698 regression tests and the final managed HTTPS smoke. All 24 Incident Manager integration tests passed separately after a concurrent build interrupted their first run. The diff audit found only Component 11.1 changes and synthetic fixtures, and the local credential handoff remains Git-ignored.
- The final local collector benchmark measured 3.46 µs p95, 5.50 µs p99 and 6,200 bytes of mean allocation for 64 typed events, excluding browser and storage.

## Component 11.2 · Autonomous investigation

- Added a separate investigation route for trusted incidents, including incidents with unknown causes and no signed locator policy. Incident Manager owns admission, activation checks, model charges, leases, typed tool dispatch, evidence requests and findings.
- Added a bounded LangGraph worker. Synthetic fixtures exercise dynamic tool use, a recovered model decision, verified HTML and Java source, a persisted behavioral-oracle request, and an abstention for incomplete pagination evidence. The C11 locator-repair route remains separate.
- Added a held-out evaluation harness with the labels kept outside model context. The gate uses synthetic fixtures and a deterministic model. Real-provider quality and capacity, unrestricted evidence acquisition, code changes and deployment stay outside this component.
- Final verification passed 705 regression tests and the managed HTTPS smoke. Real Incident Manager HTTP and PostgreSQL tests passed for durable recovery, idempotent replay, refused corrupt evidence, spend exhaustion and stale leases. No paid requests were made.

## Component 11.2 · Real-model evaluation preflight

- Prepared 12 development and eight independent holdout fixtures with a separate scoring rubric and an independent pagination oracle. The harness meters provider attempts, usage, proposed citations, accepted tools and latency.
- The run-evidence tool now includes typed failure categories and bounded application-owned frames. The worker accepts a valid resumed checkpoint at the full stored size.
- Verified the OpenAI model capability and price. The plan caps 200 prospective model calls at $3.84 in standard uncached token charges and $4.80 in durable reservations. All 25 Python tests and two managed Investigation API integration tests passed without provider calls.

## Component 11.2 · Real-model evaluation outcome

- Recovered all 12 completed development checkpoints from the original PostgreSQL ledger. Each blocked on invalid model output. No development case was rerun.
- Restricted the initial model decision to reading incident context or run evidence. Froze the workflow and rubric, then ran the eight untouched holdout cases once. All eight read incident context and one also read the run timeline. All eight then blocked on invalid output. The quality gate failed and publication remains blocked.
- The ledger settled 35 requests with $0.840 reserved and zero uncertain sends. Holdout usage cost $0.021171. The combined standard-rate usage cost is at most $0.04682850 because the development cache totals were unavailable. [Evaluation results](architecture.md#real-model-evaluation-results)
- Final verification passed 587 Java and 124 Python tests and the managed HTTPS smoke. The integration suites covered Incident Manager checkpoint recovery and spend enforcement, snapshot storage and delivery, browser workers, Docker supervision, and Redis persistence.

## Component 11.2 · INVALID_OUTPUT diagnostic follow-up

- Reproduced the Responses SDK aggregation failure on live traffic. Commentary and final-answer JSON were concatenated before the worker decoded the action. The adapter now selects the final answer. Source-read and findings schemas expose the server's existing limits, and PostgreSQL records bounded reason codes for rejected decisions.
- Three separate probes used 14 calls, $0.02590875 in usage and $0.336 in reservations, with zero unsettled sends. The third restored successful multi-tool dispatch through an attested source read, then the server rejected its finding on a semantic rule. Publication remains blocked.
- All 33 Python tests, two Java contract tests and four managed Incident Manager integration tests passed. The original results and fixtures were preserved. Eight new independent holdout fixtures are prepared and have not been run. [Diagnostic follow-up](architecture.md#responses-api-diagnostic-follow-up)

## Component 11.2 · Findings acceptance gate

- Added durable, lease-fenced correction for recoverable output and findings rejections. It preserves accepted receipts and uses up to two additional reservations per rejected decision. The model sees fixed guidance and a citation guide from the saved receipts.
- Three new probes used 16 calls, $0.03435675 in measured usage and $0.384 in reservations. Two reference rejections were corrected and one abstention passed quality review. The accepted diagnosis was incorrect and the complex case abstained before inspecting available evidence. A correct live diagnosis with an actionable repair plan remains unverified. The independent holdout was preserved. [Findings acceptance gate](architecture.md#findings-acceptance-gate)
- Final verification passed 34 Python tests, three Java contract tests and all 28 Incident Manager integration tests. The managed cases exercised receipt replay, correction exhaustion, stale-worker rejection, and recovery after a lost correction reservation.

## Component 11.2 · Investigation quality review

- Reconstructed the three diagnostic investigations. G01 received a zero match and had conflicting operation metadata. G02 stopped with seven calls unused, a captured document and an unread source lead. G03 had a genuine evidence gap. These runs provide no evidence for raising the turn cap.
- Added a compact evidence overview, verified source discovery and a server-side check for unexamined leads. Preserved historical fixtures and created a corrected, separate development set with offline oracles. [Architecture and paired comparison](architecture.md#investigation-quality-review)
- Prepared a four-case GPT-5.4 mini and GPT-6.2 Sol comparison with identical evidence and ten calls per job. The maximum is 80 additional calls, $3.008 in token charges and $3.20 in durable reservations. No paid calls were made and the independent holdout was untouched.
- Offline verification passed 38 Python tests, six Java contract and review tests, and all 28 managed Incident Manager integration tests. The browser oracle compiled 12 fixture Java sources, verified 13 selector counts and both repair behaviors, and confirmed the production sanitizer removed the D12 HTML comment.

## Component 11.2 · POC completion

- Ran the authorized four-case comparison once per model. GPT-6.2 Sol diagnosed both changes, produced a complete multi-change plan and a partial export repair plan, and abstained correctly twice. GPT-5.4 mini missed all four cases.
- Selected GPT-6.2 Sol with low reasoning effort as the default. GPT-5.4 mini remains configurable with `AI_INVESTIGATION_MODEL=gpt-5.4-mini`. The C11.2 investigation path meets the POC criteria. C11.3 will verify concrete Java repairs and remains separate.
- The comparison used 54 calls, $0.221612 in measured token usage and $2.288 in reservations. Cumulative reservations are $3.848. No unsettled sends, fabricated references or unauthorized tool executions occurred.
- The exact replacement export selector remains unresolved, and the eight independent holdout cases remain unexecuted.
- Final checks passed seven focused Python tests, six Java contract and review tests, and two managed Incident Manager tests for recovery and budget enforcement.

## Component 11.3 · Autonomous Java code repair

- Added opt-in repair admission, a job-scoped source overlay, and a fenced unified-diff handoff for C12. The agent can gather more evidence, read SDK contracts, and stage arbitrary scoped Java edits.
- Managed deterministic scenarios produced three applicable patches. Java 21 oracles failed before the patches and passed after. The insufficient-evidence case abstained. The service rejected SDK and out-of-scope edits and a fabricated receipt. A stale worker could not advance a recorded edit, and recovery resumed it with the original reservation.
- The authorized four-case GPT-6.2 Sol probe produced an applicable pagination patch and a correct abstention. It abstained on both selector cases, including the multi-file case whose staged edits passed the offline checks. Both selector cases identified missing provenance as the blocker at that checkpoint.
- The probe used 31 calls and $0.1662655 in rated usage. New reservations were $1.736, with $5.584 reserved cumulatively. The independent C11.2 holdout remains unexecuted. C12 implementation remains pending.
- Added verified selector provenance to repair receipts. The two-case rerun published both patches and passed the single-selector gate. Both production selectors in the multi-file patch are correct, and the existing login path is preserved. The full oracle still fails on the stale confirmation expectation in `BankCheck.java`.
- The provenance rerun used 13 calls and $0.0707267 in rated usage. New reservations were $0.728, with $6.312 reserved cumulatively.
- The agent now reviews staged source edits against related pinned tests before submission. In the single authorized multi-file rerun it updated both production selectors and the affected test's verified expectation. The patch applied cleanly and passed the unchanged Java 21 target and preservation checks.
- The final rerun used nine calls, $0.0566246 in rated usage and $0.504 in reservations. All four functional scenarios passed across the three cycles. C11.3 totaled 53 calls, $0.2936168 in rated usage and $2.968 in reservations. Cumulative evaluation reservations were $6.816. The independent holdout remains untouched.

## Component 12 · Automated patch validation

- Added a PostgreSQL validation queue and an offline worker that verifies source and patch hashes, runs Maven in isolated Java 21 containers, and compares behavior against independent Mock Bank fixtures.
- Selector, multi-file and pagination candidates passed. The isolated checks rejected compilation failure, behavioral failure after compilation and tests, unauthorized changes, and a timed-out candidate. Duplicate submits and exact report retransmissions were idempotent, and a stale report was rejected after reclaim.
- The validator exposes approval eligibility for passing candidates. No model or paid API calls were made.

## Component 13 · Human review and Git publication

- Added the review API and CLI for incident and evidence inspection, exact patch download, tracked C12 revalidation, manual candidate revisions, and authenticated decisions.
- Added a fenced Git publisher with deterministic commits, dedicated branches, base-revision checks, and idempotent fake and opt-in GitHub adapters.
- The managed local demo exercised exact patch application, successful C12 revalidation, failed revalidation blocking approval, rejection, stale and modified candidates, and a lost fake GitHub response recovered without duplicate commits or PRs. The source and main branch were preserved. No paid calls or real GitHub publication occurred.

## Design checkpoint · Component 11 Gate 1

- Proposed one Python 3.12 LangGraph worker with two bounded roles, an abstention path, and deterministic Java unified diff generation from reviewed locator edits. Incident Manager owns claims, fencing, artifact exclusivity and proposal persistence. Banking execution keeps its existing path.
- The private job API re-verifies the two pinned snapshots and exact attested Java blobs. Capture aliases stay non-executable. Model inputs and outputs are untrusted, and provider calls have no tools. The future testing and approval pipeline receives a proposal and its audit record.
- OpenAI is the initial provider behind a provider-independent interface. Model choice is environment-configured, `OPENAI_API_KEY` is injected securely, and automated tests use fake responses. Gate 1 made no model calls. Provider account controls, model quality, throughput and the benefit of two roles remain to be verified.
- Implementation gates cover replay, fencing, strict validation, egress and spend limits, and a separately authorized synthetic model evaluation. Rollout requires verified provenance and retention controls and independent sizing of the AI worker and Component 10 diagnosis pool, which measured 3.23–3.40 jobs/s with two workers.

## Readiness checkpoint · Component 11 Gate 3

- Fixed candidate starvation, quota deferral and locator evidence bounds. Verified the durable $5 evaluation cap against concurrent reservations and restart using fake responses.
- Both offline workflows exercised 12 labeled cases each with 3 exact repairs, 8 correct abstentions, one rejected evidence packet and zero incorrect proposals. Exact-limit evidence verified locally at 61.6 ms p95 in 40 samples. These results establish wiring and bounds.
- The full regression plus targeted reruns covered 685 distinct tests. The affected Redis and Docker tests passed after correcting the test subnet setup. The managed HTTPS smoke and the fake-model recovery and publication tests passed.
- The controlled GPT-5.4 mini run completed 12 paired cases with 25 requests. Reported token usage priced to $0.020334, with no uncertain sends. Both workflows produced all 3 exact repairs and zero incorrect proposals. Two roles scored 8/11 correct root dispositions and 5/8 correct abstentions, versus 3/11 and 0/8 for one call. Retain two roles. Neither workflow met the readiness thresholds.
- The two-role quality follow-up passed the unchanged thresholds on the original regression and a separate 12-case holdout. Each scored 11/11 correct root dispositions, 8/8 correct abstentions and 3/3 exact repairs, with zero incorrect proposals. Total evaluation usage cost $0.038493 across both runs. Production rollout still depends on broader validation. [Quality follow-up](architecture.md#component-11-gate-3-quality-follow-up)
- Finalization set GPT-5.4 mini as the configurable default and passed all 687 tests in a clean regression run, plus the managed HTTPS banking smoke. The prior real-model results were reused. No paid calls were made during final verification.

## Implementation checkpoint · Component 11 Gate 2

- Added the opt-in fenced repair queue and private API, verified evidence and signed locator scope, two-role Python graph, OpenAI adapter, and deterministic proposal publication. Banking execution keeps its existing path.
- PostgreSQL reserves model capacity and spend before dispatch. Crash recovery retains ambiguous charges, rejects stale owners and resumes from committed stages. Automated tests use deterministic responses or an HTTP mock.
- Focused verification passed 53 Java unit tests, 24 PostgreSQL/Kafka integration tests, 9 Python tests and 6 release automation tests. The managed Python-to-Java smoke recovered a committed edit without another model call. The activation CLI smoke passed with repair enabled in the environment. No paid APIs were called.
- Production release provenance, provider contract and privacy configuration, large-evidence capacity, and the controlled model evaluation remain open.

## Completed checkpoint · Component 10 Gate 3

- Closed a false-merge path for transaction layout failures on the wrong account, rejected cleanup-affected results as trusted evidence, and made each step ID unique within its release digest. The artifact release command verifies the bundle and bounded source manifest against the stated Git commit and rejects changes to existing published attestations.
- A two-instance local load test enrolled 15,000 banks and checked 24,075 unique observations with zero fingerprint/count mismatches. Normal and burst p95 inbox latency were 14.9 ms and 11.6 ms. A concentrated 400/s storm reached 28.9 s p95, and the 20,000-delivery backlog drained in 82.1 s after restart. [Measurements and limitations](architecture.md#gate-3-readiness-verification)
- An evidence-read run prepared all 80 jobs. Two workers drained 3.23–3.40 jobs/s and fell short of a sustained 5 new eligible jobs/s. Verify diagnosis throughput and shared evidence-store capacity with additional worker replicas before broad enrollment.
- The full regression passed 667 tests, including real Kafka, PostgreSQL, MinIO, Docker worker, and Redis integrations. One additional targeted catalog regression passed. The managed HTTPS smoke verified grouping across different transaction counts, isolation of an unrelated failure with the same normalized shape, and successful banking after restoring the layout.
- Production release signing, live banking latency, multi-broker recovery, and concurrent preparation with large evidence remain open. Provision reviewed source attestations and authorize the new topic producers before enabling policy 3.

## Implementation checkpoint · Component 10 Gate 2

- Implemented opt-in worker and Kafka failure context, release-catalog validation, and fingerprint policy 3. Unknown context or an unreviewed normalization profile retains exact grouping. Replay preserves existing event IDs, incident assignments, and activation fencing.
- The fenced diagnosis job now persists a bounded input with verified failure and baseline references, classification, normalization results, and a source manifest bound to the executed bundle digest. Missing or unverified evidence produces a non-ready status. Trusted release metadata is provisioned by the release publisher.
- Focused verification passed **87 unit tests** and **43 integration tests** with Kafka, PostgreSQL, and MinIO. Coverage included mixed-version projection, spool restart, duplicate and conflicting replay, concurrent consumers, grouped and ambiguous evidence, fenced input writes, and source-manifest mismatch.

## Design checkpoint · Component 10

- Reviewed worker failure codes, outcome and evidence verification, strict worker and Kafka contracts, spool replay, artifact publication, and fenced diagnosis jobs.
- The revised scope adds trusted step-level failure context, opt-in grouping across exact hashes, and a bounded input package with two verified HTML references and exact Java source provenance. Unclassified or ambiguous evidence stays on exact grouping.
- Architecture defines the rollout sequence, compatibility behavior, input safety, failure handling, and verification at 15,000-bank scale. The future agent owns structural interpretation and root-cause analysis.

## Completed checkpoint · Component 9.1

- Versioned normalization preserves exact evidence and treats ambiguous repeated content as unknown. Diagnosis records data variation separately from verified layout changes.
- Snapshot Service can publish an optional v2 projection. Existing v1 events, snapshots, fingerprints, and active epochs keep their original semantics. Policy 2 requires v2 delivery on explicitly enrolled activations.
- The synthetic Mock Bank data modes exercise additions, removals, reordering, and valid empty lists.
- The readiness review extracted artifact-scoped policies into a validated deployment file. Empty structures now remain inconclusive, and normalization informs diagnosis while unclassified failures keep exact incident grouping. Earlier keys, event identities, and activation ownership remain durable.
- Readiness verification passed **659 tests** with no failures or skips, including 430 Java unit tests, 133 Java integration tests, 76 Mock Bank Python tests, and 20 local automation tests. The policy test loaded 30,000 entries across 15,000 synthetic banks. Kafka acceptance kept equal normalized shapes with different exact hashes in separate incidents and preserved replay, retirement, and resolved-incident handling. The managed smoke passed with rule version 3, including banking data variations and separate exact incidents that both reported `DATA_VARIATION_ONLY`.
- The original implementation checkpoint passed **657 tests** with no failures or skips, including **428 Java unit tests**, **133 Java integration tests**, **76 Mock Bank Python tests**, and **20 local automation tests**. Kafka and PostgreSQL verification covered concurrent consumers, restart replay, v1 and v2 deduplication, enrichment conflicts, and isolated legacy fingerprints.

## Completed checkpoint · Component 9 Gate 4

- The 15,000-bank benchmark admitted **24,075 distinct failures** from **26,750 Kafka deliveries**. The 20/s burst reached 195.3 ms p99. The concentrated 6,000-record storm reached 12.21 seconds p99, and the 20,000-record backlog drained in 84.49 seconds after restart began. [Measured load and production estimates](architecture.md#gate-4-measured-results)
- Shutdown now lets Kafka leave its consumer group before interrupting a stalled intake thread. Diagnosis discards non-success HTTP bodies and retries transient gateway responses regardless of body size. Targeted regressions cover both behaviors and missing or corrupt pinned baselines.
- Authenticated TLS and restricted ACL tests passed, along with exact-source redrive and a real broker stop and restart. A killed diagnosis JVM recovered in 47.86 seconds with a newer fence. Evidence retention guidance coordinates Snapshot Service metadata, MinIO, and durable diagnosis pins. The change introduces no automatic evidence deletion.
- The full regression passed **644 tests**, including **422 Java unit tests**, **131 Java integration tests**, **71 Mock Bank Python tests**, and **20 local automation tests**, with zero failures or skips. The managed HTTPS smoke passed for V1 banking, V2 failure, restored V1, and read-only incident diagnosis.
- The local results support a controlled pilot. Production capacity testing for diagnosis, multi-broker failover, and coordinated restore verification remain open.

## Completed checkpoint · Component 9 Gate 3

- Diagnosis workers validate and deduplicate Kafka notifications against PostgreSQL, which also drives recovery and due-job polling. The shared artifact digest slot fences stale writes and blocks new work for retired registrations.
- The Snapshot Service exposes scoped, loopback-only evidence reads. The worker pins the failure and a time-scoped baseline, verifies metadata and both hashes, and persists a bounded finding. Missing and corrupt evidence, unavailable services, and expired claims have explicit recovery or review outcomes.
- Verification passed **422 Java unit tests**, **28 real integration tests** across PostgreSQL, Kafka, and MinIO, and **20 local automation tests**, with zero failures or skips. The managed smoke passed through V1 and V2 banking, Kafka storage, the scoped evidence API, and a completed diagnosis with a pinned baseline.
- Production-scale readiness, alert thresholds, authenticated Kafka deployment validation, and coordinated retention remain Gate 4 work. The diagnosis compares observed page structure and supplies no root-cause attribution.

## Completed checkpoint · Component 9 Gate 2

- The Java 21 Incident Manager strictly validates failure-stored v1. PostgreSQL commits the inbox, activation-scoped incident count, bounded evidence references, initial diagnosis job, and outbox atomically. Kafka offset commits follow durable handling. The consumer isolates delayed partitions and stops on expired committed offsets. The metadata-only DLQ supports exact-source redrive.
- A database-backed activation procedure records the operator's deployment attestation. Retired registrations and ambiguous v1 digest reactivations stay historical. Audited incident resolution prevents delayed repeats from reopening incidents. Digest-scoped ownership primitives reject stale fences and keep uncertain owners in reconciliation. Gate 2 publishes notifications and launches no diagnosis worker.
- Verification passed **420 Java unit tests**, **13 real PostgreSQL/Kafka acceptance tests**, and **20 local automation tests**, with zero failures or skips. The managed smoke passed across HTTPS Mock Bank, Snapshot Service, Kafka, PostgreSQL, MinIO, and the incident outbox. Acceptance covered multi-instance races, rollback, lost acknowledgments, restart and rebalance, a real database connection outage, activation and resolution, and DLQ recovery.
- The [operator guide](../incident-manager/README.md) explains the controlled activation procedure, separated database roles, replay, and local configuration. The Gate 2 checkpoint deferred diagnosis execution, terminal incident and outbox archives, and production rollout validation.

## Design checkpoint · Component 9 Gate 1

- Reviewed the Component 8 failure event, snapshot baseline and reads, NGWI worker diagnostics, and catalog publication at commit `13c6c0772e108336a578d97df94c78e6d9802a18`.
- Proposed a Java 21 Incident Manager with PostgreSQL event deduplication, activation-scoped fingerprints, atomic incident and diagnosis job creation, and transactional outbox publication. A durable digest-scoped slot serializes work across fingerprints and registrations. Uncertain ownership requires reconciliation.
- V1 carries no failure type or activation epoch. It supports provisional grouping, with retired or ambiguous evidence restricted to history. The design includes a versioned enrichment path, bounded evidence and baseline pinning, and an evaluation of upstream failure sampling.
- Gate 1 changed documentation only and proposed the later intake, orchestration, and readiness gates.

## Completed checkpoint · Component 8 Gate 4

- The [benchmark](architecture.md#gate-4-measurements) covered normal traffic, 4× bursts, partition skew, consumer-backlog recovery, and producer-spool recovery. The accelerated hour-equivalent run represented all 15,000 banks and stored and published 62,982 observations, including all 18,000 failures, at 443 ms p95. One success was suppressed during cold Redis startup and 17 successes were shed at that accelerated rate.
- Ingestion now skips aborted Kafka transactions. Snapshot Service requires an idempotent publisher, and removing batch linger reduced single-receiver 4× p95 from 2.29 seconds to 339 ms in the matched 48-partition test. NGWI exposes queue depth, drops, and uncertain Kafka attempts through Micrometer.
- An independent SASL-over-TLS fixture verified successful delivery and redrive with least-privilege Kafka principals. Invalid credentials, trust failures, hostname mismatch, and unauthorized writes were rejected. The [operations guide](../snapshot-service/README.md#production-operations) records ACLs, secret handling, monitoring, and recovery.
- The clean regression passed **621 tests** with zero failures or skips, including **418 Java unit tests**, **112 Java integration tests**, **71 Mock Bank Python tests**, and **20 local automation tests**. The managed smoke independently passed the HTTPS worker, both bank layouts, Kafka ingestion, PostgreSQL metadata, and MinIO HTML.
- Estimates for production retention and storage are [separate from the measured results](architecture.md#production-estimates). Multi-broker resilience, Redis failover, and physical power-loss recovery remain unverified.

## Checkpoint · Component 8 Gate 3

- Kafka ingestion commits the observation and metadata-only outbox row atomically after verifying the MinIO object. The publisher leases rows with PostgreSQL row locking, publishes outside the transaction, and marks sent only after broker acknowledgment. Claim tokens fence stale publishers. Sent rows preserve event IDs for replay, and a backlog warning surfaces delayed failure events.
- The optional Kafka spool reserves one quarter of its byte and file capacity for failures, protects in-flight entries, and evicts the oldest eligible successes when a failure can fit. Recovery revalidates evidence and replays failures first using their original IDs. Kafka acknowledgment clears the spool file. A matching storage receipt can finalize the original Redis reservation while it is still live.
- The [redrive command](../snapshot-service/README.md#dlq-redrive) validates an exact retained source record against its DLQ reference and republishes it with the same identity. It needs restricted broker access, and it cannot recover source records past retention.
- The clean regression passed **620 tests** with zero failures or skips. This includes 418 Java unit tests, 111 Java integration tests, 71 Mock Bank Python tests, and 20 local automation tests. Docker acceptance covered Kafka outage, simulator restart, spool replay, PostgreSQL and MinIO storage, and Redis cooldown from the published receipt. Storage and Kafka acceptance covered stale outbox claims, lost acknowledgments, transactional rollback, and redrive after an actual DLQ rejection.
- Delivery can duplicate events after an uncertain acknowledgment. Queue saturation, spool expiry, and interruptions before durable publication can lose evidence. The local broker is single-node, and physical power-loss recovery and production load capacity remain unverified.

## Completed checkpoint · Step 7.5

- `./dev.sh up` prepares private state, TLS, Compose infrastructure, a private MinIO bucket and restricted service credentials, worker images, the script catalog, and the host services. Compose reconciles owned containers after checking persisted credentials, named-volume mappings, and loopback bindings. MinIO startup uses read-only checks for existing resources. Host service owners use private Unix sockets for shutdown.
- Dependency-aware Maven caches track Snapshot Service, NGWI, the worker context, and the script bundle separately. Project-scoped image tags prevent isolated smoke builds from changing managed image pins. The `artifact-bundle` profile excludes the shared API, verifies checksums, and publishes immutable revisions through an atomic catalog update. A live REST run picked up a new script revision without an NGWI restart.
- Isolated smoke runs release their bridges and preserve named volumes. When Docker exhausts its default subnet pools, startup can reclaim up to two verified idle worker bridges from earlier smoke runs and retry once. Network ownership and checkout locking were reviewed and tested.
- The final gate passed **20 focused automation tests** and **573 full-regression tests** with zero failures or skips. The full suite included **406 Java unit tests**, **96 Java integration tests** with Docker, Redis, PostgreSQL, and MinIO coverage, and **71 Mock Bank Python tests**. The automated smoke test verified V1 over HTTPS, two accounts, ten transactions, 32950.50 USD, persisted success and V2 `LOGIN / SELECTOR_MISMATCH` evidence, and restoration of V1.
- A managed restart after the smoke run reused both worker image IDs and preserved credentials, TLS files, Docker volumes, PostgreSQL observations, and MinIO HTML. Seven existing observations matched their persisted HTML SHA-256 hashes and byte lengths before and after restart. An expiring Redis probe retained its original value and absolute expiry.
- The workflow targets ARM64 Docker Desktop. Each project needs an initial image build. Cold Redis connections can miss the first bounded success sample, so the smoke test allows a limited retry. Test state and volumes remain available after teardown. Controlled restart was verified. Physical power-loss recovery and Redis failover remain unverified.

## Checkpoint · Step 7.4

- Hardened storage receipts to check all observation metadata and both hashes, forced synchronous PostgreSQL commits, and protected the spool lock from competing openers in the same JVM. Newly created spool directories are synced through their parents.
- **573 tests passed with zero failures or skips** across the clean regression. This includes **406 Java unit tests, 96 Java integration tests** (nine real Redis, 11 Docker worker, and nine MinIO/PostgreSQL acceptance tests), and **71 Mock Bank Python tests**.
- The diff audit found no added credentials, generated files, or temporary artifacts. Physical power-loss durability and Redis failover remain unverified. Evidence may still be lost before spool publication or beyond the configured limits.

## Checkpoint · Step 7.3

- The simulator keeps its in-process delivery default. Opt-in storage delivery uses a private synced spool, stable observation IDs, bounded senders, and receipt-checked sampling finalization. Redis ownership tokens stay in memory and leases are never renewed.
- **48 focused tests passed**, including both selected Docker acceptance tests and the new real Redis acknowledgment-budget test. The worker-to-storage test exercised a storage outage, a lost receipt after commit, and a Redis outage against MinIO and PostgreSQL. Two Redis infrastructure cases from Step 6 were skipped in this focused run.
- See the [simulator delivery settings](../snapshot-service/README.md#simulator-delivery). An outage may outlast the lease or spool retention. A crash before spool publication may lose queued evidence.

## Checkpoint · Step 7.2

- The Java 21 snapshot service validates sanitized HintSDK projections, verifies immutable MinIO objects, and acknowledges observations after the PostgreSQL commit. The private API supports deterministic baselines, verified HTML downloads, and paginated orphan reports.
- **24 focused tests passed** with zero failures or skips, including eight against the running MinIO and PostgreSQL containers. The suite covered concurrent writes, deduplication, conflicting retries, integrity failures, and deferred commit failure followed by a successful replay.
- The [snapshot service guide](../snapshot-service/README.md) documents local startup and the pinned Community build's support limits. Orphan reports are advisory. Simulator delivery, spooling, and Redis lifecycle changes remain deferred.

## Completed checkpoint · Component 6

- The final review found no critical or high-severity issues and required no production changes. The diff audit found no added secrets, generated files, or temporary artifacts.
- The final regression passed **549 tests** with zero failures or skips. This includes **393 Java unit tests, 85 Java integration tests** (eight real Redis tests and ten Docker acceptance tests), and **71 Mock Bank Python tests**.
- The [README](../README.md#component-6--redis-distributed-snapshot-sampling) documents local configuration. The [architecture](architecture.md#redis-distributed-success-sampling) records lease ownership, wait bounds, and recovery behavior. Abrupt power loss and failover remain unverified. A crash can lose queued evidence independently of the Redis cooldown.

## Checkpoint · Step 6.3

- Verified AOF persistence across graceful Compose container recreation, rejection under `noeviction` pressure, token-safe release, concurrent reservations, and abandoned lease expiry.
- Fault injection dropped Redis replies after reserve, delivery, and release had executed. The sampler reconnected without replaying the writes. Concurrent outage tests verified bounded callers and command-thread shutdown.
- **19 focused tests passed**, including eight against real Redis and one through REST and Docker workers. During a Redis stall, banking outcomes remained unchanged and failure evidence reached the supervisor.

## Checkpoint · Step 6.2

- The opt-in Redis sampler uses deadline-derived leases and token-checked delivery and release. In-memory sampling remains the default. Redis outages preserve confirmed reservations and failure capture.
- **40 focused Java tests passed**, including five against the pinned Redis service and one real REST and Docker worker test with a stalled Redis endpoint.
- See the [architecture](architecture.md#redis-distributed-success-sampling) and [local Redis setup](../infrastructure/README.md#redis-sampling).

## Completed checkpoint · Component 5

- Mock Bank V1 captures evidence at login, accounts, and transaction operation boundaries. The isolated selector preserves reviewed literals, aliases other eligible tokens with HMAC-SHA-256, and sends sanitized structure for Java validation and structural SHA-256 hashing.
- The bounded in-memory sampler defaults to one success per bank, script version, artifact digest, and operation per hour after delivery. Failures bypass sampling. Authenticated IPC carries validated projections to a bounded host handoff after verified container cleanup. Evidence is opt-in and requires a matching worker image. REST responses retain their banking payloads.
- Final review isolated malformed optional evidence from the banking result and retained failure evidence when the frame could fit it without success evidence.
- The final regression passed **532 tests** with no failures or skips. This includes **385 Java unit tests, 76 Java integration tests** (nine Docker acceptance tests), and **71 Mock Bank Python tests**.
- Playwright capture remains best effort during driver stalls. Worker crashes can lose undelivered evidence. The sampler and handoff reset on restart. See the [configuration](../README.md#component-5--hintsdk) and [architecture](architecture.md#hintsdk-html-evidence).

## Completed checkpoint · Step 4.12

- The [README](../README.md#component-4--ngwi-simulator) documents local startup, bundle publication, and API calls. The [architecture](architecture.md) records the final execution flow, isolation, resource limits, and recovery behavior.
- The final clean regression passed **515 tests** with no failures or skips. The total includes **370 Java unit tests, 74 Java integration tests** (including seven Docker acceptance tests), and **71 Mock Bank Python tests**.
- Docker daemon restart and host power-loss recovery remain unverified. Unresolved ownership or cleanup retains the admission slot. The simulator assumes trusted local callers and trusted script bundles.

## Completed checkpoint · Step 4.11

- The final review fixed Docker pipe blocking on a single Java 21 virtual-thread carrier and moved worker interruption and bounded cleanup before Spring's HTTP drain. Focused regression passed 104 Java tests and one Docker integration test.
- The worker and API models duplicate validation for trusted diagnostic fields. This remains a minor maintainability finding.

## Completed checkpoint · Step 4.10

- The real REST API and Docker workers returned a V1 snapshot with two accounts, ten transactions, and a total balance of 32950.50 USD. The V1 script reported `LOGIN / SELECTOR_MISMATCH` on the V2 layout. The test restored V1 through Mock Bank's loopback admin endpoint and verified the original snapshot again.
- Docker acceptance tests verified concurrent sandboxed runs, immediate HTTP `503` when both slots were occupied, and HTTP `504` at the execution deadline. Artifact verification failure and Docker-confirmed OOM both returned HTTP `502` with their respective codes. The tests verified container cleanup and readmission, rejected caller-supplied credentials, and checked that synthetic credentials were absent from API responses and Docker metadata.
- The clean regression passed **369 Java unit tests, 73 Java integration tests** (including six Docker acceptance tests), and **71 Mock Bank Python tests**, with no failures or skips. The Docker tests use a dedicated synthetic Mock Bank over HTTPS. Docker daemon restart and host power-loss recovery remain untested.

## Completed checkpoint · Step 4.9

- `GET /api/v1/scripts` lists public catalog metadata. `POST /api/v1/runs` accepts only `bankId` and optional `scriptVersion` as strict UTF-8 JSON. Execution is synchronous and uses the existing admission gate and Docker supervisor. The health endpoint remains available without API configuration.
- The final review corrected the run response mapping to `200` for success or script failure, `400` for invalid input, `404` for an unknown bank or version, `502` for worker or infrastructure failure, `503` for exhausted capacity or unavailable execution, and `504` for timeout. Regression coverage includes forwarded-header spoofing and readmission after verified cleanup.
- The API requires loopback clients and Host headers, returns sanitized errors and `Cache-Control: no-store`, and resolves credentials from server configuration. The Docker CLI runs without the simulator's environment.
- The focused gate passed **103 Java tests and four Docker integration tests**. The clean regression passed **369 Java unit tests, 71 Java integration tests, and 71 Mock Bank Python tests**, with no failures or skips. Docker daemon restart and host power-loss recovery remain untested.

## Completed checkpoint · Step 4.8

- Admission defaults to two concurrent runs and rejects excess requests immediately. Each container defaults to 1536 MiB RAM with no additional swap, two CPUs, 256 PIDs, and 128 MiB of private shared memory. The limits are configurable and validated before container creation.
- Docker-confirmed OOM returns `WORKER_RESOURCE_EXHAUSTED` when cleanup is verified. Capacity remains reserved while cleanup is uncertain. Other exhaustion failures use the existing failure or timeout outcomes when Docker supplies no specific cause.
- The final review passed 13 focused Java unit tests and three Docker integration tests. It also verified the default and custom memory, swap, CPU, PID, and shared-memory limits in the running Linux containers. The implementation regression passed **361 Java unit tests, 70 Java integration tests, and 71 Mock Bank Python tests**, with no failures or skips.

## Completed checkpoint · Step 4.7

- The supervisor runs one non-root Linux ARM64 container and one fresh Java 21 worker JVM per admitted run. It reuses pinned artifact verification and loading, the authenticated Unix-domain socket, and the worker protocol through a framed relay. The container uses private PID and IPC namespaces and keeps Chromium's renderer sandbox enabled. The HTTP surface remains health-only.
- The supervisor persists launch intent before container creation and the full container ID before startup. It recovers late containers and abandoned runs by verified ownership and holds admission capacity until it confirms cleanup. A single monotonic deadline covers execution.
- Final review fixed the cleanup deadline so every attempt shares one bounded teardown budget. Recovery now discards unpublished journal files under the exclusive lease, and Docker removes anonymous volumes with the owned container.
- The final regression passed **358 Java unit tests, 69 Java integration tests, and 71 Mock Bank Python tests**, with no failures or skips. The Docker acceptance tests verified concurrent runs, Linux renderer sandbox enforcement, and cleanup of detached, TERM-resistant descendants.
- Docker daemon restart and host power-loss recovery remain untested. An unresolved creation or ownership record keeps its admission slot reserved pending reconciliation.

## Architecture and deferred work

- Java 21 and Maven for the runtime, Python 3.12 and uv for Mock Bank and the AI platform, and synthetic data for local development and testing.
- The contracts and deployment assumptions are documented in [architecture](architecture.md) and the [Docker worker guide](../infrastructure/ngwi-worker/README.md).
- The navigation guard covers top-level navigation on designated pages, leaving subresources and separate popups outside its scope.

## Next step

Component 11 Gate 3 met the existing thresholds on both synthetic sets after the quality follow-up. Production rollout requires broader quality and capacity testing and verified provenance and provider controls. [Component 11 quality follow-up](architecture.md#component-11-gate-3-quality-follow-up) · [Component 10 readiness verification](architecture.md#gate-3-readiness-verification)

### C18 additional requirement (not started)

Add stable, human-readable operational identifiers for incidents, investigation attempts, candidates, validation runs, and publication records where useful for operator workflows. Preserve existing UUIDs as canonical identifiers and API/database references; human-readable identifiers are supplemental labels and must not replace or weaken UUID-based identity, authorization, idempotency, or provenance bindings.
