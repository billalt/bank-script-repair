# Repository guidance

## Project purpose

- Build a functional, local proof of concept for learning and demonstrating autonomous AI investigation and Java bank script repair. Production deployment and production-scale readiness are outside the project scope.
- Prioritize a working end-to-end demonstration, functional correctness, simple architecture, and practical learning with AI agents, LangGraph, and tools. Favor small changes and fast feedback.
- Preserve existing working security, authorization, privacy, spend controls, and durability. Add abstractions and infrastructure only to meet a concrete functional need.
- Keep Java runtime code on Java 21 and AI platform code on Python 3.12. Use Maven and uv for their respective modules.
- Keep module ownership and dependencies aligned with [the architecture](docs/architecture.md). Document new cross-module contracts when introducing them.
- Use the mock bank and synthetic data for local development and integration testing. Keep customer data, live session state, credentials, and API keys out of source and fixtures.
- Put only safe example values in `.env.example`. Keep local overrides in ignored `.env` files.

## Engineering workflow

- Explore only files relevant to the current task. Reuse existing architecture and implementation patterns.
- Write simple, maintainable code for the POC. Preserve existing safeguards and test coverage.
- Complete approved work autonomously. Ask before a major architecture or scope change, a destructive action, or provider spend beyond the approved budget.
- Self-review the work and batch related fixes within the approved scope. Avoid repeated reviews without new evidence.
- Run focused tests for changed behavior, including a regression for every confirmed bug. Run broader suites when a change crosses shared contracts or focused checks leave a concrete gap. Reuse recent successful results.
- As part of the Definition of Done for every future component, update `run.sh` and its delegated workflow to cover the component, and verify the affected `run.sh` commands before marking the component complete.
- Report critical and high-risk findings immediately. Keep tool output and implementation reports concise.
- Update [project progress](docs/progress.md) at approved engineering checkpoints. Never commit or push without approval.
