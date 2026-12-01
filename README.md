# Bank Script Repair

A local development platform for simulating bank-script failures and evaluating future AI-assisted repairs against a mock bank and synthetic fixtures. The simulator targets Java 21. The AI platform targets Python 3.12 and will use LangGraph.

Component 2 (Mock Bank) is complete. The Java simulator and supporting modules remain scaffolds. See [Architecture](docs/architecture.md) for module boundaries and the intended run flow.

## Local prerequisites

- JDK 21 for the simulator and Hint SDK. Use the Maven Wrapper to run the pinned Maven version.
- Python 3.12 and uv for the AI platform and mock bank. uv can select an existing Python 3.12 installation even when it is absent from `PATH`.
- Git for version control.
- Docker with Compose and Node.js for future local services and dashboard development.

## Component 2 · Mock Bank

Mock Bank is a standalone FastAPI service managed with uv on Python 3.12. It provides a local website for exercising login, account extraction, transaction extraction, and selector changes against synthetic data. The service uses Jinja2 for both layouts and signed, one-hour cookies for authenticated routes. Frozen account and transaction fixtures use `Decimal` for USD amounts. The Java simulator will consume the service over HTTP. Mock Bank owns the website, session validation, and synthetic data.

### Start Mock Bank

From the repository root, run:

```sh
cd mock-bank
export MOCK_BANK_SESSION_SECRET="$(uv run --locked --no-dev python -c 'import secrets; print(secrets.token_urlsafe(32))')"
uv run --locked --no-dev uvicorn app.main:app --host 127.0.0.1 --port 8081 --workers 1 --no-proxy-headers
```

Open `http://127.0.0.1:8081/login`. The synthetic demo username is `demo_user` and the password is `demo_password`. The session signing secret comes from the environment. Keep it out of Git.

### Endpoints

- `GET /health` returns `{"status":"UP","service":"mock-bank"}`.
- `GET /login` renders the active login page.
- `POST /login` accepts the `username` and `password` form fields. Successful login sets the signed cookie and returns HTTP 303 to `/accounts`. Invalid or missing credentials return 401. Valid credentials with no signing secret return 503.
- `GET /accounts` shows the two synthetic accounts and their total balance. `GET /accounts/{account_id}/transactions` shows the selected account and its five newest-first transactions. Both routes redirect unauthenticated requests to `/login` with HTTP 303. An authenticated request for an unknown account's transactions returns 404.
- `GET /admin/layout` returns the active version. `PUT /admin/layout` accepts `{"version":"v1"}` or `{"version":"v2"}` and returns the active version. Invalid input returns 422 and leaves the state intact. A disallowed client address or Host header returns 403.

### Switch layouts at runtime

V1 is the default and uses the green layout with a transactions table. V2 uses the blue layout with account cards, an activity list, and different HTML selectors. Switching affects subsequent page requests and preserves existing sessions, URLs, and banking data.

```sh
curl --fail --silent --show-error http://127.0.0.1:8081/admin/layout
curl --fail --silent --show-error -X PUT -H 'Content-Type: application/json' \
  -d '{"version":"v2"}' http://127.0.0.1:8081/admin/layout
curl --fail --silent --show-error -X PUT -H 'Content-Type: application/json' \
  -d '{"version":"v1"}' http://127.0.0.1:8081/admin/layout
```

Admin requests require a loopback client and a Host of `localhost`, `127.0.0.1`, or `[::1]`, optionally with a valid port. Reverse proxies must exclude `/admin/layout`. See the [Mock Bank README](mock-bank/README.md#layout-v1-to-v2-selectors) for the full selector mapping.

### Validation

From the repository root, verify the Maven reactor with Java 21 and check the AI platform scaffold:

```sh
./mvnw clean verify
uv sync --dry-run --no-python-downloads --project ai-platform
```

Run the Mock Bank checks from its module directory:

```sh
cd mock-bank
uv lock --check
uv run --locked pytest -W error
```

Component 2 completion validation on Python 3.12.12 passed with **71 tests and zero warnings**. The suite covers authentication, session continuity, both layouts, synthetic data, admin validation, and concurrent layout access.

### Known simulator limitations

- Mock Bank serves one synthetic user and fixed, read-only account and transaction fixtures.
- The active layout is shared within a single worker. Run switching scenarios sequentially or use separate Mock Bank processes on different loopback ports. Restarting the server resets the layout to V1.
- The Java NGWI Simulator remains a Maven scaffold. The Python suite verifies Mock Bank's HTTP and selector contracts. Java scraper integration and cross-language end-to-end verification are pending.
