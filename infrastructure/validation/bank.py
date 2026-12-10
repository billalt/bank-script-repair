"""Trusted Mock Bank launcher for the disposable validation namespace."""

import os
import secrets
import signal
import subprocess
import sys

from jinja2 import ChoiceLoader, DictLoader
import uvicorn

from app.main import create_app, templates

profile = sys.argv[1]
if profile == "suite":
    signal.alarm(360)
    children = [
        subprocess.Popen([sys.executable, "-B", __file__, variant, str(port)])
        for variant, port in (("integration", 8081), (sys.argv[2], 8082), ("expanded", 8083), ("broken", 8084))
    ]
    try:
        sys.exit(children[0].wait())
    finally:
        for child in children:
            child.terminate()

app = create_app()
if profile != "integration":
    if profile == "pagination":
        app.state.fixture_mode = "evidence-paginated"
    if profile == "expanded":
        app.state.fixture_mode = "expanded"
    if profile == "broken":
        app.state.fixture_mode = "evidence-intermediate"
    if profile in {"selector", "multi"}:
        env = templates.env
        original = env.loader
        login, _, _ = original.get_source(env, "v1/login.html")
        login = login.replace('id="loginForm"', 'id="validationLogin"')
        overrides = {"v1/login.html": login}
        if profile == "multi":
            accounts, _, _ = original.get_source(env, "v1/accounts.html")
            overrides["v1/accounts.html"] = accounts.replace('id="accountsList"', 'id="validationAccounts"')
        env.loader = ChoiceLoader([DictLoader(overrides), original])
async def suite_app(scope, receive, send):
    if scope["type"] == "http" and profile != "integration" and scope["path"].startswith("/admin/"):
        await send({"type": "http.response.start", "status": 404, "headers": []})
        await send({"type": "http.response.body", "body": b""})
    else:
        await app(scope, receive, send)


os.environ["MOCK_BANK_SESSION_SECRET"] = secrets.token_urlsafe(32)
uvicorn.run(suite_app, host="127.0.0.1", port=int(sys.argv[2]), access_log=False, log_level="warning")
