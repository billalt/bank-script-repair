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
