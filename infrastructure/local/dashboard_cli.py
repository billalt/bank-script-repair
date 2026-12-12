"""Small local dashboard URL and credential helper."""
import json
import os
from pathlib import Path
import stat
import sys

ROOT=Path(__file__).resolve().parents[2]
state=Path(os.environ.get("DEV_STATE_DIR",ROOT/".local/dev")).resolve()
config=state/"environment.json"
if len(sys.argv)<2 or sys.argv[1]=="url":
    data=json.loads(config.read_text())
    print("Dashboard: http://127.0.0.1:"+str(data["ports"]["dashboard"]))
    print("Use './run.sh dashboard credentials' to display local sign-in credentials.")
elif sys.argv[1]=="credentials":
    if config.is_symlink() or not config.is_file() or stat.S_IMODE(config.stat().st_mode)!=0o600:
        raise SystemExit("Private managed dashboard credentials are unavailable")
    data=json.loads(config.read_text())
    print("Reviewer username: reviewer")
    print("Reviewer password: "+data["DASHBOARD_REVIEWER_PASSWORD"])
    print("Operator username: operator")
    print("Operator password: "+data["DASHBOARD_OPERATOR_PASSWORD"])
else:
    raise SystemExit("Usage: dashboard_cli.py url|credentials")
