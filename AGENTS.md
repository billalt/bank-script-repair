# Repository guidance

- Keep Java runtime code on Java 21 and AI platform code on Python 3.12. Use Maven and uv for their respective modules.
- Keep module ownership and dependencies aligned with [the architecture](docs/architecture.md). Document new cross-module contracts when introducing them.
- Use the mock bank and synthetic data for local development and integration testing. Keep customer data, live session state, credentials, and API keys out of source and fixtures.
- Put only safe example values in `.env.example`. Keep local overrides in ignored `.env` files.
- This scaffold defines the project structure. Add business logic, integrations, and AI workflows when requested in later work.
