# Mock bank

Mock Bank is a FastAPI service managed with uv. It requires Python 3.12 and serves a test login page and a health endpoint on localhost port 8081. Port 8080 is reserved for the future NGWI Simulator.

## Start the service

From the repository root, run:

```sh
cd mock-bank
export MOCK_BANK_SESSION_SECRET="$(uv run --locked --no-dev python -c 'import secrets; print(secrets.token_urlsafe(32))')"
uv run --locked --no-dev uvicorn app.main:app --host 127.0.0.1 --port 8081
```

Open `http://127.0.0.1:8081/login` and sign in with the synthetic username `demo_user` and password `demo_password`. A successful sign-in redirects to `/accounts`, which shows synthetic checking and savings accounts and their combined USD balance. Each account links to its own five transactions, listed newest first alongside the current balance. Invalid credentials return HTTP 401. Without a session signing secret, valid credentials return HTTP 503.

The `mock_bank_session` cookie is signed and expires after one hour. It uses `HttpOnly`, `SameSite=Lax`, and `Path=/`. The documented loopback URL uses local HTTP, so the cookie's `Secure` flag is off for that URL. Generating a new signing secret invalidates existing sessions. Keep the secret in the environment.

In another terminal, check the health endpoint:

```sh
curl --fail --silent --show-error http://127.0.0.1:8081/health
```

The response is `{"status":"UP","service":"mock-bank"}`. Press Ctrl+C in the server terminal to stop it.

## Run the tests

From `mock-bank`, run:

```sh
uv run --locked pytest -W error
```
