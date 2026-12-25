"""Loopback-only same-origin dashboard gateway with a strict API allowlist."""
import http.cookies
import json
import os
from pathlib import Path
import re
import secrets
import socket
import ssl
import stat
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.error import HTTPError, URLError
from urllib.parse import parse_qs, quote, urlsplit
from urllib.request import HTTPRedirectHandler, HTTPSHandler, Request, build_opener

ROOT = Path(__file__).resolve().parent
DIST = ROOT / "dist"
INCIDENT = os.environ.get("DASHBOARD_INCIDENT_URL", "http://127.0.0.1:18083").rstrip("/")
BCR = os.environ.get("DASHBOARD_BCR_URL", os.environ.get("DASHBOARD_NGWI_URL", "http://127.0.0.1:18080")).rstrip("/")
SNAPSHOT = os.environ.get("DASHBOARD_SNAPSHOT_URL", "http://127.0.0.1:18082").rstrip("/")
BANK = os.environ.get("DASHBOARD_BANK_URL", "http://127.0.0.1:18081").rstrip("/")
BANK_CA = os.environ.get("DASHBOARD_BANK_CA")
OPERATOR = os.environ.get("DASHBOARD_OPERATOR_TOKEN", "")
REVIEWER = os.environ.get("DASHBOARD_REVIEWER_TOKEN", "")
EVIDENCE = os.environ.get("DASHBOARD_EVIDENCE_TOKEN", "")
USERS = {"operator": (os.environ.get("DASHBOARD_OPERATOR_PASSWORD", ""), "operator"),
         "reviewer": (os.environ.get("DASHBOARD_REVIEWER_PASSWORD", ""), "reviewer")}
SESSIONS = {}
MAX_BODY = 65536

def managed_process(name):
    """Confirm a local owner socket without exposing launch credentials or control commands."""
    state = os.environ.get("DASHBOARD_MANAGED_STATE", "")
    if not state or name not in ("investigation", "coding", "validation", "publisher", "knowledge"):
        return None
    root = Path(state)
    try:
        if root.is_symlink() or not root.is_dir() or root.stat().st_uid != os.getuid() or stat.S_IMODE(root.stat().st_mode) != 0o700:
            return False
        launch = root / (name + ".launch")
        endpoint = root / (name + ".sock")
        if launch.is_symlink() or endpoint.is_symlink() or stat.S_IMODE(launch.stat().st_mode) != 0o600:
            return False
        identity = json.loads(launch.read_text()).get("identity", "")
        if not re.fullmatch(r"[a-f0-9]{48}", identity):
            return False
        with socket.socket(socket.AF_UNIX) as client:
            client.settimeout(.5)
            client.connect(str(endpoint))
            client.sendall(b"status\n")
            response = client.recv(64).decode("ascii", errors="ignore").strip()
        return secrets.compare_digest(response, identity)
    except (OSError, ValueError, TypeError):
        return False

def backend(method, base, path, token, body=None, accept="application/json", ca=None, timeout=8):
    if os.environ.get("C19_ENDPOINT"):
        from repair_worker import telemetry
        with telemetry.span("http.dashboard_backend") as event:
            result = request_backend(method, base, path, token, body, accept, ca, timeout, telemetry.headers())
            event.outcome = "error" if result[0] >= 500 else "rejected" if result[0] >= 400 else "ok"
            return result
    return request_backend(method, base, path, token, body, accept, ca, timeout, {})


def request_backend(method, base, path, token, body, accept, ca, timeout, trace_headers):
    data = None if body is None else json.dumps(body, separators=(",", ":")).encode()
    headers = {"Accept": accept, **trace_headers}
    if token: headers["Authorization"] = "Bearer " + token
    if data is not None: headers["Content-Type"] = "application/json"
    try:
        class NoRedirect(HTTPRedirectHandler):
            def redirect_request(self, request, fp, code, message, response_headers, newurl): return None
        handlers=[NoRedirect()]
        if base.startswith("https://") and ca:handlers.append(HTTPSHandler(context=ssl.create_default_context(cafile=ca)))
        with build_opener(*handlers).open(Request(base + path, data=data, headers=headers, method=method), timeout=timeout) as response:
            return response.status, response.read(2_000_000), response.headers.get_content_type()
    except HTTPError as e:
        return e.code, e.read(65536), e.headers.get_content_type()
    except (URLError, TimeoutError, OSError):
        return 503, b'{"error":"service_unavailable"}', "application/json"

def route(method, path, query=""):
    """Fixed route map; no caller-controlled upstream URL or arbitrary proxy."""
    if method == "GET" and path == "/api/scripts": return BCR, "/api/v1/scripts", None, "operator"
    if method == "POST" and path == "/api/runs": return BCR, "/api/v1/runs", None, "operator"
    if method == "GET" and path == "/api/bank/layout": return BANK, "/admin/layout", None, "operator"
    if method == "PUT" and path == "/api/bank/layout": return BANK, "/admin/layout", None, "operator"
    fixed = {
        ("GET", "/api/reports/incidents"): (INCIDENT, "/internal/v1/reports/incidents", OPERATOR, "reports"),
        ("GET", "/api/reports/usage"): (INCIDENT, "/internal/v1/reports/usage", OPERATOR, "reports"),
        ("GET", "/api/review"): (INCIDENT, "/internal/v1/review", REVIEWER, "reviewer"),
    }
    if (method, path) in fixed: return fixed[(method, path)]
    patterns = [
        ("GET", r"/api/runs/([0-9a-fA-F-]{36}|RUN[0-9]{9,19})", SNAPSHOT, "/internal/v1/snapshots/runs/{0}/identity", EVIDENCE, "operator"),
        ("POST", r"/api/investigations/([0-9a-fA-F-]{36})/retry", INCIDENT, "/internal/v1/investigation/retry/{0}", OPERATOR, "operator"),
        ("POST", r"/api/investigations/coding/([0-9a-fA-F-]{36})/retry", INCIDENT, "/internal/v1/investigation/java-repair/retry/{0}", OPERATOR, "operator"),
        ("GET", r"/api/reports/incidents/([0-9a-fA-F-]{36}|INC[0-9]{9,19})(/timeline|/markdown)?", INCIDENT, "/internal/v1/reports/incidents/{0}{1}", OPERATOR, "reports"),
        ("GET", r"/api/review/([0-9a-fA-F-]{36}|REP[0-9]{9,19})(/patch|/source)?", INCIDENT, "/internal/v1/review/{0}{1}", REVIEWER, "reviewer"),
        ("POST", r"/api/review/([0-9a-fA-F-]{36})/(revalidate|decision|revision|publication/retry)", INCIDENT, "/internal/v1/review/{0}/{1}", REVIEWER, "reviewer"),
    ]
    for verb, pattern, base, target, token, role in patterns:
        match = re.fullmatch(pattern, path)
        if method == verb and match:
            # Optional regex groups retain their leading slash; preserve that path exactly.
            suffix = "".join(x for x in match.groups()[1:] if x)
            upstream_path = target.format(match.group(1), suffix if "{1}" in target else "")
            if path.endswith("/patch"): upstream_path = "/internal/v1/review/" + match.group(1) + "/patch"
            if path.endswith("/source"):
                values = parse_qs(query)
                upstream_path += "?path=" + quote(values.get("path", [""])[0], safe="")
            return base, upstream_path, token, role
    return None

class Handler(BaseHTTPRequestHandler):
    server_version = "LocalDashboard/1"
    def log_message(self, *_): pass
    def headers_out(self, status=200, content="application/json", extra=None):
        self.send_response(status); self.send_header("Content-Type", content); self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff"); self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("Content-Security-Policy", "default-src 'self'; style-src 'self' 'unsafe-inline'; script-src 'self'; img-src 'self' data:")
        for k,v in (extra or {}).items(): self.send_header(k,v)
    def output(self, status, payload, content="application/json", extra=None):
        self.headers_out(status,content,extra); self.send_header("Content-Length",str(len(payload))); self.end_headers(); self.wfile.write(payload)
    def session(self):
        cookie = http.cookies.SimpleCookie(self.headers.get("Cookie", "")); morsel = cookie.get("bsr_session")
        if not morsel:return None
        session=SESSIONS.get(morsel.value)
        if session and time.monotonic()-session["created"]>28800:
            SESSIONS.pop(morsel.value,None);return None
        return session
    def valid_origin(self):
        host = self.headers.get("Host", "")
        if host not in ("127.0.0.1:" + str(self.server.server_port), "localhost:" + str(self.server.server_port)):
            return False
        origin = self.headers.get("Origin")
        return not origin or origin in ("http://" + host,)
    def do_GET(self): self.serve_request()
    def do_POST(self): self.serve_request()
    def do_DELETE(self): self.serve_request()
    def do_PUT(self): self.serve_request()
    def do_PATCH(self): self.serve_request()
    def do_OPTIONS(self): self.serve_request()
    def do_HEAD(self): self.serve_request()
    def serve_request(self):
        parsed = urlsplit(self.path); path = parsed.path
        scrape = (path == "/internal/v1/telemetry/metrics" and self.command == "GET"
                  and not self.headers.get("Origin") and os.environ.get("C19_ENDPOINT")
                  and self.client_address[0] in ("127.0.0.1", "::1")
                  and (self.valid_origin() or self.headers.get("Host") == f"host.docker.internal:{self.server.server_port}"))
        if not scrape and not self.valid_origin(): return self.output(403,b'{"error":"origin_rejected"}')
        if scrape:
            values = ["repair_process_alive 1"]
            for name in ("investigation", "coding", "validation", "publisher", "knowledge"):
                state = os.environ.get("DASHBOARD_MANAGED_STATE")
                if not state or not (Path(state) / (name + ".launch")).is_file():
                    continue
                status = managed_process(name)
                if status is not None:
                    values.append(f'repair_worker_owner_present{{worker="{name}"}} {int(status)}')
            for name in ("postgres", "kafka", "redis", "minio"):
                port = os.environ.get(f"DASHBOARD_{name.upper()}_PORT")
                if port:
                    try:
                        with socket.create_connection(("127.0.0.1", int(port)), timeout=.35):
                            reachable = 1
                    except (OSError, ValueError):
                        reachable = 0
                    values.append(f'repair_local_tcp_reachable{{service="{name}"}} {reachable}')
            return self.output(200, ("\n".join(values) + "\n").encode(), "text/plain")
        if path == "/api/session" and self.command == "GET":
            session=self.session(); return self.output(200,json.dumps({"authenticated":bool(session),"role":session["role"] if session else None,"csrf":session["csrf"] if session else None}).encode())
        if path == "/api/runtime" and self.command == "GET":
            if not self.session(): return self.output(401,b'{"error":"unauthorized"}')
            return self.output(200,json.dumps({"executionMode":os.environ.get("DASHBOARD_EXECUTION_MODE","unknown"),
                                               "publication":os.environ.get("DASHBOARD_PUBLICATION_MODE", "SIMULATED"),
                                               "publicationRepository":os.environ.get("DASHBOARD_PUBLICATION_REPOSITORY") or None}).encode())
        if path == "/api/health" and self.command == "GET":
            if not self.session(): return self.output(401,b'{"error":"unauthorized"}')
            probes={"Dashboard gateway":{"status":"UP","kind":"process"}}
            for name,base in (("Bank Connectivity Runtime",BCR),("Incident Manager",INCIDENT)):
                status,payload,_content=backend("GET",base,"/actuator/health",None)
                try:ready=status==200 and json.loads(payload)["status"]=="UP"
                except (ValueError,KeyError,TypeError):ready=False
                probes[name]={"status":"UP" if ready else "UNAVAILABLE","kind":"HTTP readiness"}
            # Snapshot Service has no public actuator endpoint. Its managed startup
            # check uses a separate protected storage API and must not be reported down.
            probes["Snapshot Service"]={"status":"UNKNOWN","kind":"No public health endpoint"}
            bank=os.environ.get("DASHBOARD_BANK_URL","").rstrip("/");ca=os.environ.get("DASHBOARD_BANK_CA")
            if bank:
                status,payload,_=backend("GET",bank,"/health",None,ca=ca)
                try:ready=status==200 and json.loads(payload).get("status")=="UP"
                except (ValueError,TypeError):ready=False
                probes["Mock Bank"]={"status":"UP" if ready else "UNAVAILABLE","kind":"HTTP readiness"}
            else:probes["Mock Bank"]={"status":"UNKNOWN","kind":"Health endpoint is not configured"}
            for name,key in (("PostgreSQL","DASHBOARD_POSTGRES_PORT"),("Kafka","DASHBOARD_KAFKA_PORT"),("Redis","DASHBOARD_REDIS_PORT"),("MinIO","DASHBOARD_MINIO_PORT")):
                port=os.environ.get(key)
                if not port:
                    probes[name]={"status":"UNKNOWN","kind":"Port is not configured"}
                    continue
                try:
                    with socket.create_connection(("127.0.0.1",int(port)),timeout=.4):reachable=True
                except (OSError,ValueError,TypeError):reachable=False
                probes[name]={"status":"REACHABLE" if reachable else "UNAVAILABLE","kind":"TCP reachability only; readiness not verified"}
            for label,service in (("Investigation worker","investigation"),("Coding worker","coding"),
                                  ("Validation worker","validation"),("Git publisher","publisher")):
                live=managed_process(service)
                probes[label]={"status":"UNKNOWN" if live is None else "UP" if live else "UNAVAILABLE",
                               "kind":"managed process owner"}
            return self.output(200,json.dumps(probes).encode())
        if path == "/api/overview" and self.command == "GET":
            session=self.session()
            if not session:return self.output(401,b'{"error":"unauthorized"}')
            items=[]; total=None
            for offset in range(0,2000,100):
                status,payload,_=backend("GET",INCIDENT,f"/internal/v1/reports/incidents?limit=100&offset={offset}",OPERATOR)
                if status!=200:return self.output(503,b'{"error":"reporting_unavailable"}')
                try:page=json.loads(payload)
                except ValueError:return self.output(502,b'{"error":"invalid_service_response"}')
                total=int(page.get("total",0));items.extend(page.get("items",[]))
                if len(items)>=total:break
            complete=total is not None and total<=2000 and len(items)==total
            counts={}
            if complete:
                for item in items:counts[item.get("status","UNKNOWN")]=counts.get(item.get("status","UNKNOWN"),0)+1
            return self.output(200,json.dumps({"total":total,"complete":complete,"byStatus":counts}).encode())
        evidence_match=re.fullmatch(r"/api/incidents/([0-9a-fA-F-]{36})/evidence/([0-9a-fA-F-]{36})/([0-9]{1,4})(/html)?",path)
        if evidence_match and self.command == "GET":
            session=self.session()
            if not session: return self.output(401,b'{"error":"unauthorized"}')
            incident_id,run_id,observation,html=evidence_match.groups()
            code,data,_=backend("GET",INCIDENT,"/internal/v1/reports/incidents/"+incident_id,OPERATOR)
            try:
                report=json.loads(data); evidence=report["incident"]["evidence"]
                allowed=any(str(item["runId"]).lower()==run_id.lower() and int(item["observation"])==int(observation) for item in evidence)
            except (ValueError,KeyError,TypeError): allowed=False
            if code!=200 or not allowed: return self.output(404,b'{"error":"evidence_unavailable"}')
            endpoint=f"/internal/v1/snapshots/{run_id}/{observation}"+("/html" if html else "")
            status,payload,content=backend("GET",SNAPSHOT,endpoint,EVIDENCE)
            if status>=400:return self.output(status,b'{"error":"evidence_unavailable"}')
            return self.output(status,payload,"text/plain;charset=UTF-8" if html and status==200 else content)
        if path == "/api/login" and self.command == "POST":
            if (self.headers.get("Origin") != "http://" + self.headers.get("Host", "")
                    or self.headers.get("Sec-Fetch-Site") != "same-origin"
                    or "application/json" not in self.headers.get("Content-Type", "")):
                return self.output(403,b'{"error":"origin_rejected"}')
            body=self.read_body()
            if body is None: return self.output(400,b'{"error":"invalid_request"}')
            try: value=json.loads(body)
            except ValueError: return self.output(400,b'{"error":"invalid_request"}')
            username=value.get("username",""); password=value.get("password","")
            expected=USERS.get(username)
            if not expected or not secrets.compare_digest(str(password), expected[0]): return self.output(401,b'{"error":"unauthorized"}')
            sid=secrets.token_urlsafe(32); csrf=secrets.token_urlsafe(24); SESSIONS[sid]={"role":expected[1],"csrf":csrf,"created":time.monotonic()}
            return self.output(200,json.dumps({"role":expected[1],"csrf":csrf}).encode(),extra={"Set-Cookie":f"bsr_session={sid}; HttpOnly; SameSite=Strict; Path=/; Max-Age=28800"})
        if path == "/api/logout" and self.command == "POST":
            session=self.session()
            if not self.mutating(session): return self.output(403,b'{"error":"csrf_rejected"}')
            cookie=http.cookies.SimpleCookie(self.headers.get("Cookie","")); SESSIONS.pop(cookie["bsr_session"].value,None)
            return self.output(204,b"",extra={"Set-Cookie":"bsr_session=; HttpOnly; SameSite=Strict; Path=/; Max-Age=0"})
        if path.startswith("/api/"):
            session=self.session(); match=route(self.command,path,parsed.query)
            if not match: return self.output(404,b'{"error":"route_not_allowed"}')
            base,target,token,role=match
            if not session or (role == "reviewer" and session["role"] != "reviewer") or (role == "operator" and session["role"] != "operator"):
                return self.output(401,b'{"error":"unauthorized"}')
            body=None
            if self.command not in ("GET","HEAD"):
                if not self.mutating(session): return self.output(403,b'{"error":"csrf_rejected"}')
                raw=self.read_body()
                if raw is None: return self.output(413,b'{"error":"request_too_large"}')
                try: body=json.loads(raw) if raw else {}
                except ValueError: return self.output(400,b'{"error":"invalid_request"}')
            query=("?"+parsed.query) if parsed.query and "?" not in target else ""
            accept = ("text/markdown" if path.endswith("/markdown") else
                      "text/plain" if path.endswith("/source") else
                      "application/octet-stream" if path.endswith("/patch") else "application/json")
            timeout=60 if self.command=="POST" and path=="/api/runs" else 8
            status,data,content=backend(self.command,base,target+query,token,body,accept,
                                        ca=BANK_CA if base == BANK else None,timeout=timeout)
            if status>=400:
                code={400:"invalid_request",401:"backend_authorization_failed",403:"forbidden",404:"not_found",
                      409:"stale_state",422:"invalid_request",429:"rate_limited"}.get(status,"service_unavailable" if status>=500 else "request_rejected")
                data=json.dumps({"error":code}).encode();content="application/json"
            extra={}
            review_match=re.fullmatch(r"/api/review/([0-9a-fA-F-]{36}|REP[0-9]{9,19})/patch",path)
            markdown_match=re.fullmatch(r"/api/reports/incidents/([0-9a-fA-F-]{36}|INC[0-9]{9,19})/markdown",path)
            if status==200 and review_match:extra["Content-Disposition"]=f'attachment; filename="repair-{review_match.group(1)}.patch"'
            if status==200 and markdown_match:extra["Content-Disposition"]=f'attachment; filename="incident-{markdown_match.group(1)}.md"'
            return self.output(status,data,content,extra)
        if self.command != "GET": return self.output(405,b'{"error":"method_not_allowed"}')
        name="index.html" if path == "/" else path.lstrip("/")
        file=(DIST/name).resolve()
        if not file.is_relative_to(DIST.resolve()) or not file.is_file(): return self.output(404,b"Not found","text/plain")
        typ="text/html" if file.suffix==".html" else "text/javascript" if file.suffix==".js" else "text/css" if file.suffix==".css" else "application/octet-stream"
        return self.output(200,file.read_bytes(),typ)
    def read_body(self):
        if self.headers.get("Transfer-Encoding"):
            self.close_connection=True;return None
        try: size=int(self.headers.get("Content-Length","0"))
        except ValueError:self.close_connection=True;return None
        if size<0 or size>MAX_BODY:self.close_connection=True;return None
        return self.rfile.read(size)
    def mutating(self,session):
        return bool(session and self.headers.get("X-CSRF-Token") and secrets.compare_digest(session["csrf"],self.headers["X-CSRF-Token"])
                    and self.headers.get("Origin") == "http://"+self.headers.get("Host","")
                    and self.headers.get("Sec-Fetch-Site") in ("same-origin","none"))

def main():
    if not all(USERS[x][0] for x in USERS) or not OPERATOR:
        raise SystemExit("Dashboard credentials are not configured")
    port=int(os.environ.get("DASHBOARD_PORT","18084")); server=ThreadingHTTPServer(("127.0.0.1",port),Handler)
    server.daemon_threads=True; server.serve_forever()

if __name__ == "__main__": main()
