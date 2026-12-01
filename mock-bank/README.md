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

## Layout V1 to V2 selectors

The live routes serve V1. The tests render V2 directly with the existing data. V2 uses the same URLs and the login form still sends the `username` and `password` fields.

### Login

- `#loginForm` → `#sign-in-form`, `#loginNotice` → `#sign-in-notice`
- `#username` → `#sign-in-username`, `#password` → `#sign-in-password`, `#loginBtn` → `#submit-login`
- `.content` → `.sign-in-panel`, `.field` → `.sign-in-field`, `.error` → `.sign-in-error`

### Accounts

- `#accountsList` → `#account-cards`, `.account-item` → `.account-card`
- `.account-number` → `.card-account-number`, `.account-type` → `.card-account-type`
- `.account-balance` → `.card-balance`, `.account-currency` → `.card-currency`
- `.transactions-link` → `.card-activity-link`
- `#totalBalance` → `#portfolio-balance`, `.total` → `.balance-summary`
- `.content` → `.accounts-overview`, `.notice` → `.accounts-notice`
- `.number` → `.card-number-line`, `.balance` → `.card-balance-line`

### Transactions

- `#transactionsTable` → `#activity-list`, `.transaction-row` → `.activity-item`
- `.transaction-id` → `.activity-reference`, `.transaction-date` → `.activity-date`
- `.transaction-description` → `.activity-description`, `.transaction-amount` → `.activity-amount`
- `.transaction-type` → `.activity-type`, `.transaction-currency` → `.activity-currency`
- `#backToAccounts` → `#back-to-accounts`, `#accountNumber` → `#activity-account-number`, `#currentBalance` → `#activity-current-balance`
- `.content` → `.activity-overview`, `.account-details` → `.activity-account-details`, `.current-balance` → `.activity-balance-summary`
- `.table-scroll` → `.activity-feed`. The table caption becomes a section heading. The amount column header (`.amount`) becomes an Amount label inside each activity entry.
