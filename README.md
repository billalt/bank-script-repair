# Bank Script Repair

A local proof of concept for investigating bank-script failures and proposing Java repairs using synthetic banking data. The Bank Connectivity Runtime (BCR) executes the active script in a sandboxed Bank Connectivity Worker. Verified runtime evidence and pinned source guide two Python agents. An independent validator checks the candidate, and an authorized reviewer decides whether to publish it.

## Run the POC

Requires JDK 21, Git, Python 3.12 with uv, Node.js with npm, and a local Docker engine and Compose with Linux ARM64 support. The Maven Wrapper supplies Maven.

```sh
./run.sh demo --observability
```

Start with the disposable demo on a fresh checkout. It provisions its own synthetic activation. For an independently provisioned managed profile with a verified entry in the Activation Ledger, use `./run.sh up --observability`, `./run.sh status`, and `./run.sh dashboard credentials` with that profile's environment. The default managed dashboard address is [http://127.0.0.1:18084](http://127.0.0.1:18084). Operators run scripts and reviewers decide on candidates. Enter local passwords privately. Offline inference and simulated publication are the managed defaults. Live inference and real GitHub publication are independent opt-ins. [Local operations runbook](docs/local-interactive-runbook.md)

| Command | Purpose |
| --- | --- |
| `./run.sh demo guide` | Print the 15-minute walkthrough |
| `./run.sh demo --observability` | Run the end-to-end workflow in an isolated offline stack |
| `./run.sh classification test` | Run focused triage and failure-context checks |
| `./run.sh accounts test` / `./run.sh transactions test` | Verify the scoped selector repairs |
| `./run.sh report <incident-id> --markdown` | Export a persisted incident report |
| `./run.sh logs incident` / `./run.sh down` | Inspect logs or stop the managed stack |

The automated demo requires local `main` and a clean bank-script, SDK, and Maven input tree. It writes reports under the ignored `.local/bcr-test-*/` directory. Positive cases use fixture responses, approve only disposable candidates, and publish to a local Git remote. Negative controls check that unsupported failures consume no model budget.

## How it fits together

| Layer | Responsibilities |
| --- | --- |
| Java 21, Spring Boot, Playwright and Docker | Execute the pinned script, collect sanitized evidence, and enforce deterministic classification, validation and review boundaries |
| Kafka, PostgreSQL, MinIO and Redis | Deliver evidence events, persist workflow state, store sanitized HTML, and coordinate success sampling |
| Python 3.12 and LangGraph | Investigate through bounded evidence tools, then generate one structured coding decision from a verified package |
| MiniLM and pgvector | Index eligible approved repairs and retrieve advisory context for later incidents |
| React, OpenTelemetry, Jaeger, Prometheus and Grafana | Operate the local dashboard and inspect workflow state, traces and budget metrics |

Publication opens a review PR for the exact validated patch. Artifact activation is a separate explicit operation. The first real PR demonstrates a live investigation, a model-proposed transaction repair, a human-assisted correction, and a separately approved validation run. [Open repair PR #1](https://github.com/billalt/bank-script-repair/pull/1)

## Documentation

- [Complete `run.sh` command reference](docs/run-sh-reference.md)
- [System design and diagrams](docs/system-design.md)
- [AI agent workflows](docs/agent-workflows.md)
- [15-minute interview demo](docs/interview-demo.md)
- [Detailed architecture and design history](docs/architecture.md)
- [Runtime component reference](docs/runtime-reference.md)
- [Observability](docs/observability.md) and [project progress](docs/progress.md)
- [Final engineering and release review](docs/final-engineering-review.md)

This POC runs on a local, single-node stack with synthetic fixtures. Its checkpoints establish functional behavior and recovery under tested conditions. Production deployment, high availability, live-bank coverage, and general repair accuracy remain outside the verified scope.
