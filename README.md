# Bank Script Repair

A local development platform for simulating bank-script failures and evaluating future AI-assisted repairs against a mock bank and synthetic fixtures. The simulator targets Java 21. The AI platform targets Python 3.12 and will use LangGraph.

This repository contains project scaffolding. See [Architecture](docs/architecture.md) for all ten modules and their boundaries.

## Local prerequisites

- JDK 21 for the simulator and Hint SDK. Use the Maven Wrapper to run the pinned Maven version.
- Python 3.12 and uv for the AI platform and mock bank. uv can select an existing Python 3.12 installation even when it is absent from `PATH`.
- Git for version control.
- Docker with Compose and Node.js for future local services and dashboard development.

From the repository root, build the Java modules and validate both Python projects without downloading a Python interpreter or creating a virtual environment.

```sh
./mvnw clean verify
uv sync --dry-run --no-python-downloads --project ai-platform
uv sync --dry-run --no-python-downloads --project mock-bank
```

No services are started by this scaffold. Use `.env.example` as the template for local settings when configuration is needed. Keep real credentials, API keys, session data, and customer information out of Git. Use synthetic fixtures for local development.
