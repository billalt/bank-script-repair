"""Fetch a persisted Incident Manager report with the existing operator credential."""

import argparse
import json
import os
import re
import stat
import sys
import urllib.error
import urllib.request
import uuid
from pathlib import Path
from urllib.parse import urlsplit


ROOT = Path(__file__).resolve().parents[2]
OPERATOR_TOKEN = "INCIDENT_INVESTIGATION_OPERATOR_TOKEN"


def managed_settings():
    state = Path(os.environ.get("DEV_STATE_DIR", ROOT / ".local" / "dev")).resolve()
    config = state / "environment.json"
    if config.is_symlink() or not config.is_file():
        return {}
    metadata = config.stat()
    if metadata.st_uid != os.getuid() or stat.S_IMODE(metadata.st_mode) != 0o600:
        raise ValueError("Managed local credentials must be owned by you and have mode 0600")
    try:
        settings = json.loads(config.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        raise ValueError("Managed local reporting credential is unavailable") from None
    if not isinstance(settings, dict):
        raise ValueError("Managed local reporting configuration is invalid")
    return settings


def operator_token():
    return os.environ.get(OPERATOR_TOKEN) or managed_settings().get(OPERATOR_TOKEN, "")


def fetch(incident, markdown=False, *, base=None, token=None):
    identifier = incident.upper() if re.fullmatch(r"INC[0-9]{9,19}", incident, re.I) else str(uuid.UUID(incident))
    if base is None:
        base = os.environ.get("INCIDENT_REPORT_URL")
    if base is None:
        settings = managed_settings()
        ports = settings.get("ports", {})
        if not isinstance(ports, dict):
            raise ValueError("Managed local reporting configuration is invalid")
        port = ports.get("incident", 18083)
        if not isinstance(port, int) or isinstance(port, bool) or not 1 <= port <= 65535:
            raise ValueError("Managed Incident Manager port is invalid")
        base = f"http://127.0.0.1:{port}/internal/v1/reports"
    base = base.rstrip("/")
    parsed = urlsplit(base)
    if (parsed.scheme not in ("http", "https") or not parsed.hostname or parsed.username or parsed.password
            or (parsed.scheme == "http" and parsed.hostname not in ("127.0.0.1", "localhost", "::1"))
            or parsed.query or parsed.fragment):
        raise ValueError("Report API URL must use HTTPS or loopback HTTP")
    token = operator_token() if token is None else token
    if not re.fullmatch(r"[A-Za-z0-9_-]{32,256}", token):
        raise ValueError("Set the existing Incident Manager operator token")
    endpoint = f"{base}/incidents/{identifier}" + ("/markdown" if markdown else "")
    request = urllib.request.Request(endpoint, headers={"Authorization": "Bearer " + token,
                                     "Accept": "text/markdown" if markdown else "application/json"})
    try:
        with urllib.request.urlopen(request, timeout=5) as response:
            body = response.read(1024 * 1024 + 1)
            if len(body) > 1024 * 1024:
                raise ValueError("Report exceeds the 1 MiB client limit")
            return body.decode("utf-8")
    except urllib.error.HTTPError as error:
        raise RuntimeError(f"Incident Manager returned HTTP {error.code}") from None
    except (urllib.error.URLError, TimeoutError):
        raise RuntimeError("Incident Manager reporting API is unavailable") from None


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("incident", help="Incident operational ID or UUID")
    parser.add_argument("--markdown", action="store_true", help="Export the downloadable Markdown report")
    args = parser.parse_args(argv)
    try:
        result = fetch(args.incident, args.markdown)
        if args.markdown:
            sys.stdout.write(result)
        else:
            parsed = json.loads(result)
            sys.stdout.write(json.dumps(parsed, indent=2, sort_keys=True) + "\n")
        return 0
    except (ValueError, RuntimeError) as error:
        print(str(error), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
