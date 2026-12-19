"""Trusted Mock Bank launcher for the disposable validation namespace."""

import os
import secrets
import signal
import subprocess
import sys

import uvicorn

from app.main import create_app, templates
from app.validation_layout import configure_selector_profile

profile = sys.argv[1]
if profile == "suite":
    signal.alarm(360)
    children = [
        subprocess.Popen([sys.executable, "-B", __file__, variant, str(port), sys.argv[2]])
        for variant, port in (("integration", 8081), (sys.argv[2], 8082), ("expanded", 8083), ("broken", 8084))
    ]
    try:
        sys.exit(children[0].wait())
    finally:
        for child in children:
            child.terminate()

app = create_app()
if profile == "integration" and len(sys.argv) > 3:
    configure_selector_profile(templates.env, sys.argv[3])
elif profile != "integration":
    if profile == "pagination":
        app.state.fixture_mode = "evidence-paginated"
    if profile == "expanded":
        app.state.fixture_mode = "expanded"
    if profile == "broken":
        app.state.fixture_mode = "evidence-intermediate"
    if profile in {"selector", "multi"}:
        configure_selector_profile(templates.env, profile)


async def suite_app(scope, receive, send):
    if scope["type"] == "http" and profile != "integration" and scope["path"].startswith("/admin/"):
        await send({"type": "http.response.start", "status": 404, "headers": []})
        await send({"type": "http.response.body", "body": b""})
    else:
        await app(scope, receive, send)


os.environ["MOCK_BANK_SESSION_SECRET"] = secrets.token_urlsafe(32)
uvicorn.run(suite_app, host="127.0.0.1", port=int(sys.argv[2]), access_log=False, log_level="warning")
