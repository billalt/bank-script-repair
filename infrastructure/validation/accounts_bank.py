"""Isolated accounts validation fixtures with unchanged baseline authentication."""

import os
import secrets
import signal
import subprocess
import sys

import uvicorn
from jinja2 import ChoiceLoader, DictLoader

from app.accounts_server import app, templates
from app.layout_manager import LayoutVersion

mode = sys.argv[1]
if mode == "suite":
    signal.alarm(360)
    children = [subprocess.Popen([sys.executable, "-B", __file__, mode, str(port)])
                for mode, port in (("baseline", 8081), ("accounts", 8082), ("expanded", 8083),
                                   ("transactions", 8084), ("ambiguous", 8085))]
    try:
        sys.exit(children[0].wait())
    finally:
        for child in children:
            child.terminate()

if mode in {"accounts", "expanded", "ambiguous"}:
    app.state.layout_manager.set_version(LayoutVersion.ACCOUNTS)
if mode == "expanded":
    app.state.fixture_mode = "expanded"
if mode == "transactions":
    app.state.fixture_mode = "evidence-intermediate"
if mode == "ambiguous":
    original = templates.env.loader
    markup, _, _ = original.get_source(templates.env, "accounts/accounts.html")
    markup = markup.replace("</ul>", '</ul><ul id="account-overview"></ul>', 1)
    templates.env.loader = ChoiceLoader([DictLoader({"accounts/accounts.html": markup}), original])

os.environ["MOCK_BANK_SESSION_SECRET"] = secrets.token_urlsafe(32)
uvicorn.run(app, host="127.0.0.1", port=int(sys.argv[2]), access_log=False, log_level="warning")
