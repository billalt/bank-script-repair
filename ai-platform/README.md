# AI Java repair worker

The Python 3.12 LangGraph worker consumes opt-in Component 10 READY inputs through Incident Manager. It verifies the pinned snapshots and release source, then asks for a structured assessment and an optional reviewed edit ID. Incident Manager assembles the Java unified diff and records an immutable proposal. A separate future pipeline owns testing and approval.

## Local verification

```sh
cd ai-platform
uv sync --locked
uv run --locked python -B -m unittest discover -s tests
```

Tests use deterministic providers and an HTTP mock for the OpenAI adapter. The Incident Manager integration suite also runs the Python graph through the actual authenticated API when `COMPONENT11_PYTHON` points to the virtual environment's Python executable and `COMPONENT11_WORKFLOW_TEST` points to the absolute path of `tests/managed_fake.py`.

## Worker configuration

- `INCIDENT_REPAIR_URL` is the configured Incident Manager origin. Use HTTPS for remote origins. HTTP is limited to loopback.
- `INCIDENT_REPAIR_TOKEN` is the private 32–256 character URL-safe bearer credential shared with Incident Manager. The claim adds its own random key and fence.
- `AI_LLM_PROVIDER` defaults to `openai`. `AI_LLM_MODEL` defaults to `gpt-5.4-mini` and must match Incident Manager. The alternate supported model is `gpt-6.2-sol`.
- `OPENAI_API_KEY` comes from the worker environment, supplied by a secret manager. Keep it out of files, logs and source. `AI_REPAIR_OPENAI_ENABLED=true` explicitly enables the OpenAI adapter. Running the tests needs neither setting and makes no paid requests.

Run the operator-enabled worker with `uv run --locked repair-worker`. Enable it only for separately authorized synthetic workloads until rollout controls are verified. The process needs egress only to the fixed Incident Manager origin and `api.openai.com`. Enforce the network allowlist and read-only process filesystem in deployment. Keep framework tracing, request-body logging, and core dumps disabled.

The worker runs two claims concurrently. Each model request is capped at 45 seconds and uses a fixed 8,192-token input reservation, with output limits of 1,000 assessment tokens or 2,000 repair tokens. PostgreSQL applies global concurrency, rolling spend and rate limits before issuing a send ticket. Ambiguous sends stay charged at the reserved maximum. Model-specific price ceilings and framing assumptions must be verified before paid use.

## Gate 3 evaluation

From `ai-platform`, run `uv run --locked python -B tests/evaluation.py` for the offline comparison. It uses the built-in synthetic corpus and deterministic replies. It requires no provider access.

The separate `--real` mode requires an authorized evaluation project, `OPENAI_PROJECT_ID`, a securely injected `OPENAI_API_KEY`, and `OPENAI_EVAL_PRIVACY_VERIFIED=true` after checking applicable project controls. The model defaults to `gpt-5.4-mini` and is configurable via `AI_EVAL_MODEL`. Reuse the same private temporary directory across invocations to retain the $5 reservation ledger, including uncertain sends. Per-case and aggregate output contains scores and usage metadata. It excludes raw requests, source code, and secrets.


## Component 11.2 investigation worker

Enable `INCIDENT_INVESTIGATION_ENABLED` on a disposable Incident Manager with the existing diagnosis Snapshot Service configuration. Set separate `INCIDENT_INVESTIGATION_OPERATOR_TOKEN` and `INCIDENT_INVESTIGATION_WORKER_TOKEN` values through the environment. Configure `INCIDENT_INVESTIGATION_SYNTHETIC_SCOPE` as a comma-separated set of reviewed `bankId:artifactDigest` pairs. Use the existing `FAILURE_RELEASE_CATALOG` and `FAILURE_SOURCE_MANIFESTS` to pin the Java inventory, and set `INCIDENT_INVESTIGATION_BLOBS` to its read-only blob directory. Reviewed SDK Java entries in the same manifest are available through `READ_SDK`.

The C11.2 worker defaults to GPT-6.2 Sol with low reasoning effort. Set `AI_INVESTIGATION_MODEL=gpt-5.4-mini` on Incident Manager to select the optional model. Allocate an independent `INCIDENT_INVESTIGATION_DAILY_MICRO` budget to enable reservations. The default allocation is zero. The operator admits a completed diagnosis by posting to `/internal/v1/investigation/admit/{diagnosisId}`, and reads the result at `/internal/v1/investigation/{jobId}/status`. The independent worker only needs the worker token and `INCIDENT_INVESTIGATION_URL`. The real adapter additionally requires `OPENAI_API_KEY` and explicit `AI_INVESTIGATION_OPENAI_ENABLED=true` before running `python -m repair_worker.investigation`.

The offline test path injects a fake provider and runs without the API key. `tests/investigation_holdout.py` prints the offline budget plan by default. Use `--fixtures --cohort development` to export fixture-side material without the rubric or expected-record oracle. The observed notes describe material to provision as typed evidence. Keep them out of model instructions. Raw HTML must pass the existing sanitizer. Source comments remain untrusted data.

A separately authorized evaluation uses a dedicated synthetic Incident Manager with a 4,800,000-microdollar investigation quota. Supply one immutable, Git-excluded map of all 20 case IDs to distinct, separately admitted job UUIDs. Run the development cohort before opening the holdout. The live CLI requires `--live --cohort development --jobs path/to/job-map.json --authorized-additional-usd 5` and explicit provider enablement. Use the same map for the holdout and retain the reservation ledger between cohorts. Write findings and usage metrics to a private local file for independent scoring against `tests/investigation_eval/rubric.json`. The CLI flag records the budget limit and requires prior user authorization.

The operator status includes the latest settlement's optional `diagnostic` code. Codes distinguish provider and output failures from rejected tool decisions and findings. Diagnostic records contain no model output or provider error details. The original 20 cases are historical. The [next holdout](tests/investigation_eval/next_holdout/README.md) is kept outside the current runner and awaits a separately approved quality gate.

The bounded investigation and coding prompts reserve 768 units inside the existing input cap. Context compaction removes repeated snapshot metadata and overlapping source reads, summarizes low-priority receipts first, and retains source provenance and receipt-level citations. If needed, the investigation source inventory is represented as rows ordered by `sourceFileFields`; omitted field labels are not implied. Historical RAG context remains optional and is added only after current evidence fits. Durable receipts in PostgreSQL are not compacted. A blocked status reason distinguishes `CONTEXT_LIMIT`, `TURN_LIMIT`, `CORRECTION_EXHAUSTED`, `BUDGET_LIMIT`, `RATE_LIMIT`, and `CONCURRENCY_LIMIT`.

An operator may explicitly retry the latest eligible `EXPIRED`, `ABSTAINED`, context-limit, or transient budget/rate/concurrency-blocked attempt, including a retry successor. Legacy `WORKER_LIMIT` is eligible only below ten settled reservations. Retries preserve the existing evidence/source pin and activation checks, use idempotent single-successor lineage, and remain subject to existing spend and per-job turn limits; workers never retry automatically. Run `./run.sh investigation test` for focused prompt/contract checks and the isolated PostgreSQL/Kafka multi-generation retry gate.

The [corrected development set](tests/investigation_eval/development_v2/README.md) supports a separate paired comparison. Run `python tests/investigation_comparison.py --ledger <reconciled-ledger.json>` from the AI platform to calculate ceilings, or use `--fixtures` to export the four unlabeled cases. The planner is offline-only. The two provider arms require equivalent synthetic evidence and separate model-scoped queues. Paid execution requires new authorization.

## Component 11.3 Java repair worker

Use the C11.2 synthetic evidence configuration, then enable `INCIDENT_JAVA_REPAIR_ENABLED=true` on Incident Manager. Java repair shares `INCIDENT_INVESTIGATION_DAILY_MICRO` and the investigation rate limit. Both modes default to zero spend. `AI_JAVA_REPAIR_MODEL` defaults to `gpt-6.2-sol` and accepts `gpt-5.4-mini` as an override. The repair worker uses low reasoning effort.

With the investigation operator credential, POST to `/internal/v1/investigation/java-repair/admit/{investigationId}` after C11.2 accepts findings. Poll the returned repair job at `/internal/v1/investigation/{jobId}/status`. Retrieve a completed patch at `/internal/v1/investigation/java-repair/{jobId}/candidate`. An abstention has a reason in the status result and no candidate artifact.

The worker uses the existing loopback `INCIDENT_INVESTIGATION_URL` and `INCIDENT_INVESTIGATION_WORKER_TOKEN`. For separately authorized use, provide `OPENAI_API_KEY` securely, set `AI_JAVA_REPAIR_OPENAI_ENABLED=true`, and run `uv run --locked python -m repair_worker.java_repair` from this module. The offline suite supplies a deterministic provider through the existing `IncidentIT` test harness and requires no API key.

The candidate is an unapplied, source-pinned unified diff. The functional evaluation verified a stale form lookup changing from `#previous-form` to `#replacement-form`, two related control lookups plus their pinned Java test, and a pagination repair that replaces the first-row return with a loop that consumes SDK pages and accumulates their rows. See the [verification and handoff contract](../docs/architecture.md#component-113--autonomous-java-code-repair).
