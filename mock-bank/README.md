# Mock bank

Mock Bank is a FastAPI service managed with uv. It requires Python 3.12 and serves a test login page and a health endpoint on localhost port 8081. Port 8080 is reserved for the future NGWI Simulator.

## Start the service

From the repository root, run:

```sh
cd mock-bank
uv run --locked --no-dev uvicorn app.main:app --host 127.0.0.1 --port 8081
```

Open `http://127.0.0.1:8081/login` to view the login page. Use synthetic credentials only. Form submission returns HTTP 405 at this stage.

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
