# Local React dashboard

C17 adds a desktop-first React, TypeScript, Vite, and Tailwind dashboard served by a small Python standard-library gateway. TanStack Query handles bounded REST requests and polling, Recharts renders complete incident aggregates, and Lucide provides icons. Dependencies are pinned in `package-lock.json`.

## Start and sign in

```sh
./run.sh up
./run.sh dashboard credentials
```

Startup prints its URL, `http://127.0.0.1:<DEV_DASHBOARD_PORT>` (default port 18084). Use the displayed reviewer or operator credential from the second command. Passwords and backend service tokens are stored in the ignored, mode-0600 `.local/dev/environment.json`; the credential command deliberately prints only the two local login passwords. The browser receives a short-lived HttpOnly, SameSite session cookie and a same-origin CSRF token, never backend tokens. The top bar shows configured execution mode and simulated publication provenance when available.

`./run.sh down`, `restart`, `status`, and `logs dashboard` manage the gateway through the same owner socket and service lifecycle as the existing local applications. `DEV_DASHBOARD_PORT` selects its loopback port on first setup. `./run.sh dashboard test` runs focused frontend, production-build, and gateway checks. `./run.sh demo` runs the real cross-service workflow and Playwright browser review; its model and publication adapters remain deterministic and simulated by default.

## Pages

- **Overview** — persisted recent incidents, recorded usage, budget reservations, and an incident-state chart. The gateway scans all report pages up to 2,000 incidents; when the bounded aggregate cannot be complete it reports the chart and counts as unavailable.
- **Incidents** — compact paginated list with direct incident links and a full-width detail view. Tabs separate Summary, Investigation, Evidence, Historical Knowledge, Repair, Validation, and Timeline. Findings distinguish supported facts from hypotheses, with raw JSON available only in a collapsed debug view. Repeated historical candidates are grouped while preserving which agent retrieved each result; cosine similarity is a retrieval score, not confidence.
- **Investigation retry** — an operator can retry the latest eligible terminal investigation attempt, including retry successors and context-limit blocks. Historical `WORKER_LIMIT` is offered only below ten settled turns. Every attempt remains visible and the new attempt uses the same evidence/source pin through Incident Manager's authenticated, idempotent, activation-checked queue API.
- **Repair review** — C13 review queue and exact candidate diff in unified or side-by-side view with Java syntax colors, pinned source and candidate digests, C16 evidence context and advisory historical knowledge, validation history, patch download, revalidation, approval/rejection, publication retry, and bounded manual source revisions. Backend authorization and eligibility remain authoritative.
- **Banks & scripts** — registered NGWI artifacts and an explicitly confirmed run request. The request is synchronous; no progress percentage is invented, and ambiguous failures are not retried.
- **Reports & AI usage** — recorded dispatches/tokens and distinct reserved, estimated, and actual cost fields. Unknown values remain unavailable.
- **Evidence** — requires an incident and a persisted evidence reference before reading snapshot metadata or sanitized HTML. HTML is rendered as inert escaped text.
- **System health** — actual application readiness probes where exposed; unsupported infrastructure/worker health remains `UNKNOWN`.

## Gateway security

The gateway binds only to IPv4 loopback and accepts only the configured loopback Host value. It uses explicit routes and methods rather than a general proxy, separates operator and reviewer dashboard roles, requires an authenticated session for health and service data, applies same-origin and CSRF checks to mutations, limits request/response sizes and upstream timeouts, and returns bounded generic upstream errors. Evidence reads are authorized against the C16 incident report before the separate snapshot credential is used. The operator, reviewer, evidence-read, and publisher credentials remain distinct; publisher credentials are not passed to the gateway. HTML, source, findings, and model text are always escaped by React.

The standard managed stack enables Kafka-backed runtime evidence, reuses the currently active verified script artifact, and starts investigation, coding, validation, review, reporting, historical knowledge, and local simulated publication. A platform rebuild does not activate a bank artifact; intentional activation is a separate `./run.sh script activate --revision <digest>` operation. Dedicated persistent workers consume existing durable jobs, including C15 knowledge reconciliation after eligible approval. Default offline mode uses deterministic providers and fake embeddings; fake dispatches do not reserve inference spend. `./run.sh up --live-ai` explicitly selects the existing OpenAI provider and requires a private key and bounded spend configuration before services start. It never silently falls back. Both modes use fake GitHub publication, and a human reviewer must still approve candidates.

### Isolated interactive OpenAI test

For an interactive live test that preserves the default offline stack and its incident history, use a separate Compose project, state directory, and loopback ports. Enter the key privately in zsh; never put it in a command argument or checked-in file:

```zsh
read -s "OPENAI_API_KEY?OpenAI API key: "
export OPENAI_API_KEY
export AI_INVESTIGATION_MODEL=gpt-6.2-sol AI_JAVA_REPAIR_MODEL=gpt-6.2-sol
export LOCAL_AI_BUDGET_MICRO=1120000
export DEV_PROJECT=ngwi-live-c17 DEV_STATE_DIR="$PWD/.local/ngwi-live-c17"
export DEV_BANK_PORT=18181 DEV_SNAPSHOT_PORT=18182 DEV_NGWI_PORT=18180
export DEV_REDIS_PORT=16381 NGWI_REDIS_PORT=16381 SNAPSHOT_DB_PORT=15434
export SNAPSHOT_MINIO_PORT=29002 SNAPSHOT_MINIO_CONSOLE_PORT=29003 SNAPSHOT_KAFKA_PORT=19093
export DEV_INCIDENT_PORT=18183 DEV_DASHBOARD_PORT=18184
export INCIDENT_EMBEDDING_DIR="$PWD/.local/embedding-models/8b3219a92973c328a8e22fadcfa821b5dc75636a"

./run.sh up --live-ai
./run.sh status
./run.sh dashboard credentials
```

`INCIDENT_EMBEDDING_DIR` names the pinned model directory itself (the directory containing `config.json` and `model.safetensors`), not its parent cache. The local MiniLM provider is used by investigation, coding, and knowledge workers; it runs locally on CPU and makes no embedding API calls. The default interactive test cap is $1.12 of durable reservations, not a prediction of provider charges. The dashboard is at `http://127.0.0.1:18184`. Run V1, switch the synthetic Mock Bank to V2 from the authorized dashboard control, then run again. Review and approve explicitly as a reviewer; publication remains simulated. Stop only this environment with `./run.sh down` while the same exports remain set. To return to the ordinary offline environment, open a separate shell without these overrides.

## Development

```sh
cd dashboard
npm ci
npm test
npm run build
npx playwright install chromium   # one-time browser setup
```

The full Playwright test is driven by `./run.sh demo`, which starts actual managed services and supplies the run-scoped test identifiers privately. Browser reports and screenshots are written under ignored `.local/ngwi-test-*/dashboard/` directories. The reviewed C17 polish captures are in `.local/c17-final-screenshots/` (overview in dark and light themes, banks/scripts, incident tabs, findings/history, evidence, repair diff, validation, timeline, usage, health, and publication report). For normal interactive operation and the V1-to-V2 workflow, see the [interactive runbook](../docs/local-interactive-runbook.md).
