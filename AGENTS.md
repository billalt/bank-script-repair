# Repository guidance

- Keep Java runtime code on Java 21 and AI platform code on Python 3.12. Use Maven and uv for their respective modules.
- Keep module ownership and dependencies aligned with [the architecture](docs/architecture.md). Document new cross-module contracts when introducing them.
- Use the mock bank and synthetic data for local development and integration testing. Keep customer data, live session state, credentials, and API keys out of source and fixtures.
- Put only safe example values in `.env.example`. Keep local overrides in ignored `.env` files.
- This scaffold defines the project structure. Add business logic, integrations, and AI workflows when requested in later work.

## Engineering workflow

- Explore only files relevant to the current task. Reuse existing architecture and implementation patterns.
- Write simple, maintainable, production-quality code. Never reduce security, correctness, or test coverage to save tokens.
- Implement one approved engineering step at a time. Request approval before changing architecture or scope.
- Self-review the work and batch related fixes within the approved scope. Avoid repeated reviews without new evidence.
- Run targeted tests during implementation and full regression tests at the final review gate. Add a regression test for every confirmed bug.
- Report critical and high-risk findings immediately. Keep tool output and implementation reports concise.
- Update [project progress](docs/progress.md) at approved engineering checkpoints. Never commit or push without approval.
