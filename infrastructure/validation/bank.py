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
        for variant, port in (("integration", 8081), (sys.argv[2], 8082), ("expanded", 8083), ("broken", 8084),
                              ("native", 8085))
    ]
    try:
        sys.exit(children[0].wait())
    finally:
        for child in children:
            child.terminate()

app = create_app()
if profile == "integration" and len(sys.argv) > 3:
    configure_selector_profile(templates.env, sys.argv[3])
elif profile not in {"integration", "native"}:
    if profile == "pagination":
        app.state.fixture_mode = "evidence-paginated"
    if profile == "expanded":
        app.state.fixture_mode = "expanded"
    if profile == "broken":
        app.state.fixture_mode = "evidence-intermediate"
    if profile in {"selector", "multi"}:
        configure_selector_profile(templates.env, profile)


# The isolation-only native fixture can substitute known malformed cases. The
# application and the positive native templates always come from the pinned bank.
native_variant = "normal"


async def suite_app(scope, receive, send):
    global native_variant
    if profile == "native" and scope["type"] == "http":
        path = scope["path"]
        variants = {"normal", "wrong-method", "wrong-action", "two-forms", "two-controls", "missing-form"}
        variant = path.removeprefix("/__validation/login/")
        if path.startswith("/__validation/login/") and variant in variants and scope["method"] == "PUT":
            native_variant = variant
            await send({"type": "http.response.start", "status": 204, "headers": []})
            await send({"type": "http.response.body", "body": b""})
            return
        if path == "/login" and scope["method"] == "GET" and native_variant != "normal":
            form = '<form id="sign-in-form" method="post" action="/login"><input type="text" name="username"><input type="password" name="password"><button type="submit">Sign in</button></form>'
            if native_variant == "wrong-method":
                form = form.replace('method="post"', 'method="get"')
            elif native_variant == "wrong-action":
                form = form.replace('action="/login"', 'action="/untrusted"')
            elif native_variant == "two-forms":
                form += form.replace('id="sign-in-form"', 'id="loginForm"')
            elif native_variant == "two-controls":
                form = form.replace('</form>', '<input type="text" name="other"></form>')
            elif native_variant == "missing-form":
                form = ""
            await send({"type": "http.response.start", "status": 200,
                        "headers": [(b"content-type", b"text/html; charset=utf-8")]})
            await send({"type": "http.response.body", "body": ("<html><body>" + form + "</body></html>").encode()})
            return
    if scope["type"] == "http" and profile not in {"integration", "native"} and scope["path"].startswith("/admin/"):
        await send({"type": "http.response.start", "status": 404, "headers": []})
        await send({"type": "http.response.body", "body": b""})
    else:
        await app(scope, receive, send)


os.environ["MOCK_BANK_SESSION_SECRET"] = secrets.token_urlsafe(32)
uvicorn.run(suite_app, host="127.0.0.1", port=int(sys.argv[2]), access_log=False, log_level="warning")
