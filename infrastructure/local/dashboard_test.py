"""Focused gateway authentication, origin, route, and credential-boundary checks."""
import http.cookiejar
import json
import os
from unittest.mock import patch
import sys
import threading
import unittest
from http.server import ThreadingHTTPServer
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import HTTPCookieProcessor, Request, build_opener

sys.path.insert(0,str(Path(__file__).resolve().parents[2]/"dashboard"))
import gateway

class GatewayTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        gateway.USERS={"operator":("op-secret-test","operator"),"reviewer":("review-secret-test","reviewer")}
        gateway.OPERATOR="operator-backend-secret"; gateway.REVIEWER="reviewer-backend-secret"
        cls.backend_calls=[]
        def fake_backend(method,base,path,token,body=None,accept="application/json",ca=None,timeout=8):
            cls.backend_calls.append((method,path,token,accept,timeout))
            return 503,b'{"error":"service_unavailable"}',"application/json"
        gateway.backend=fake_backend
        gateway.SESSIONS.clear()
        cls.server=ThreadingHTTPServer(("127.0.0.1",0),gateway.Handler)
        cls.thread=threading.Thread(target=cls.server.serve_forever,daemon=True);cls.thread.start()
        cls.base=f"http://127.0.0.1:{cls.server.server_port}"
    @classmethod
    def tearDownClass(cls):cls.server.shutdown();cls.server.server_close()
    def setUp(self):
        self.opener=build_opener(HTTPCookieProcessor(http.cookiejar.CookieJar()))
    def request(self,path,method="GET",body=None,headers=None):
        outgoing={"Origin":self.base,"Sec-Fetch-Site":"same-origin","Content-Type":"application/json"} if method!="GET" else {}
        outgoing.update(headers or {})
        req=Request(self.base+path,data=None if body is None else json.dumps(body).encode(),method=method,headers=outgoing)
        try:
            with self.opener.open(req,timeout=2) as r:return r.status,r.read(),r.headers
        except HTTPError as e:return e.code,e.read(),e.headers
    def test_publication_configuration_exposes_only_public_settings(self):
        self.assertEqual(401, self.request("/api/runtime")[0])
        self.request("/api/login", "POST", {"username":"reviewer", "password":"review-secret-test"})
        with patch.dict(os.environ, {"DASHBOARD_EXECUTION_MODE":"offline",
                                     "DASHBOARD_PUBLICATION_MODE":"GITHUB",
                                     "DASHBOARD_PUBLICATION_REPOSITORY":"test-owner/repairs",
                                     "DEV_GITHUB_TOKEN_FILE":"/private/github-publisher.token"}):
            status, body, _ = self.request("/api/runtime")
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(body), {"executionMode":"offline", "publication":"GITHUB",
                                           "publicationRepository":"test-owner/repairs"})

    def test_routes_are_explicit_and_patch_is_allowlisted(self):
        self.assertEqual(gateway.route("GET","/api/bank/layout"),(gateway.BANK,"/admin/layout",None,"operator"))
        self.assertEqual(gateway.route("PUT","/api/bank/layout"),(gateway.BANK,"/admin/layout",None,"operator"))
        self.assertIsNone(gateway.route("POST","/api/bank/layout"))
        self.assertIsNotNone(gateway.route("GET","/api/review/123e4567-e89b-12d3-a456-426614174000/patch"))
        self.assertEqual(gateway.route("GET","/api/review/123e4567-e89b-12d3-a456-426614174000/source","path=Example.java")[1],
                         "/internal/v1/review/123e4567-e89b-12d3-a456-426614174000/source?path=Example.java")
        self.assertEqual(gateway.route("GET","/api/reports/incidents/123e4567-e89b-12d3-a456-426614174000/timeline")[1],
                         "/internal/v1/reports/incidents/123e4567-e89b-12d3-a456-426614174000/timeline")
        self.assertEqual(gateway.route("POST","/api/investigations/123e4567-e89b-12d3-a456-426614174000/retry"),
                         (gateway.INCIDENT,"/internal/v1/investigation/retry/123e4567-e89b-12d3-a456-426614174000",
                          gateway.OPERATOR,"operator"))
        self.assertEqual(gateway.route("POST","/api/investigations/coding/123e4567-e89b-12d3-a456-426614174000/retry"),
                         (gateway.INCIDENT,"/internal/v1/investigation/java-repair/retry/123e4567-e89b-12d3-a456-426614174000",
                          gateway.OPERATOR,"operator"))
        for action in ("revalidate","decision","revision","publication/retry"):
            target=gateway.route("POST",f"/api/review/123e4567-e89b-12d3-a456-426614174000/{action}")
            self.assertEqual(target,(gateway.INCIDENT,f"/internal/v1/review/123e4567-e89b-12d3-a456-426614174000/{action}",
                                     gateway.REVIEWER,"reviewer"))
        self.assertIsNone(gateway.route("GET","/api/../etc/passwd"))
        self.assertEqual(gateway.route("GET","/api/runs/RUN000000001"),
                         (gateway.SNAPSHOT,"/internal/v1/snapshots/runs/RUN000000001/identity",gateway.EVIDENCE,"operator"))
        self.assertEqual(gateway.route("GET","/api/review/REP000000001/patch")[3],"reviewer")
        self.assertIsNone(gateway.route("POST","/api/review/REP000000001/decision"))
        self.assertEqual(gateway.route("GET","/api/reports/incidents/INC000000001/timeline")[3],"reports")
        self.assertIsNone(gateway.route("POST","/api/reports/incidents"))
        self.assertIsNone(gateway.route("GET","/api/proxy?url=http://127.0.0.1"))
    def test_login_cookie_role_and_csrf_protect_state_change(self):
        code,body,headers=self.request("/api/login","POST",{"username":"reviewer","password":"review-secret-test"})
        self.assertEqual(code,200); csrf=json.loads(body)["csrf"]
        self.assertIn("HttpOnly",headers["Set-Cookie"]);self.assertIn("SameSite=Strict",headers["Set-Cookie"])
        self.assertEqual(self.request("/api/review")[0],503) # authenticated reviewer reached the explicit backend route
        self.assertEqual(self.request("/api/review/123e4567-e89b-12d3-a456-426614174000/source?path=Example.java")[0],503)
        self.assertEqual(self.backend_calls[-1][3],"text/plain")
        self.assertEqual(self.request("/api/runs","POST",{})[0],401) # reviewer cannot operate NGWI
        self.assertEqual(self.request("/api/bank/layout")[0],401) # reviewer cannot change the synthetic bank
        self.assertEqual(self.request("/api/review/123e4567-e89b-12d3-a456-426614174000/decision","POST",{})[0],403)
        h={"Origin":self.base,"Sec-Fetch-Site":"same-origin","X-CSRF-Token":csrf,"Content-Type":"application/json"}
        self.assertNotEqual(self.request("/api/review/123e4567-e89b-12d3-a456-426614174000/decision","POST",{},h)[0],403)
        self.assertIn("reviewer-backend-secret",[call[2] for call in self.backend_calls])
    def test_operator_and_reviewer_roles_cannot_cross_mutation_boundaries(self):
        operator=build_opener(HTTPCookieProcessor(http.cookiejar.CookieJar()))
        reviewer=build_opener(HTTPCookieProcessor(http.cookiejar.CookieJar()))
        def request(client,path,method="GET",body=None):
            headers={"Origin":self.base,"Sec-Fetch-Site":"same-origin","Content-Type":"application/json"}
            req=Request(self.base+path,data=None if body is None else json.dumps(body).encode(),method=method,headers=headers)
            try:
                with client.open(req,timeout=2) as response:return response.status
            except HTTPError as error:return error.code
        self.assertEqual(request(operator,"/api/login","POST",{"username":"operator","password":"op-secret-test"}),200)
        self.assertEqual(request(operator,"/api/review"),401)
        self.assertEqual(request(reviewer,"/api/login","POST",{"username":"reviewer","password":"review-secret-test"}),200)
        self.assertEqual(request(reviewer,"/api/runs","POST",{}),401)
    def test_ngwi_run_uses_bounded_long_timeout_without_browser_credentials(self):
        _,body,_=self.request("/api/login","POST",{"username":"operator","password":"op-secret-test"})
        csrf=json.loads(body)["csrf"]
        headers={"Origin":self.base,"Sec-Fetch-Site":"same-origin","X-CSRF-Token":csrf,"Content-Type":"application/json"}
        self.assertEqual(self.request("/api/runs","POST",{"bankId":"synthetic","scriptVersion":"v1"},headers)[0],503)
        call=self.backend_calls[-1]
        self.assertIsNone(call[2]) # NGWI does not use a bearer token; dashboard operator auth stays at the gateway.
        self.assertEqual(call[4],60)
    def test_investigation_retry_is_an_operator_only_backend_action(self):
        _,body,_=self.request("/api/login","POST",{"username":"operator","password":"op-secret-test"})
        csrf=json.loads(body)["csrf"]
        path="/api/investigations/123e4567-e89b-12d3-a456-426614174000/retry"
        headers={"Origin":self.base,"Sec-Fetch-Site":"same-origin","X-CSRF-Token":csrf,"Content-Type":"application/json"}
        self.assertEqual(self.request(path,"POST",{"requestId":"223e4567-e89b-12d3-a456-426614174000"},headers)[0],503)
        self.assertEqual(self.backend_calls[-1][1],"/internal/v1/investigation/retry/123e4567-e89b-12d3-a456-426614174000")
        self.assertEqual(self.backend_calls[-1][2],"operator-backend-secret")
        self.assertEqual(self.backend_calls[-1][3],"application/json")
        reviewer=build_opener(HTTPCookieProcessor(http.cookiejar.CookieJar()))
        with reviewer.open(Request(self.base+"/api/login",data=b'{"username":"reviewer","password":"review-secret-test"}',
                                   method="POST",headers={"Origin":self.base,"Sec-Fetch-Site":"same-origin",
                                                          "Content-Type":"application/json"}),timeout=2) as response:
            reviewer_csrf=json.loads(response.read())["csrf"]
        req=Request(self.base+path,data=b'{"requestId":"223e4567-e89b-12d3-a456-426614174000"}',method="POST",
                    headers={"Origin":self.base,"Sec-Fetch-Site":"same-origin","X-CSRF-Token":reviewer_csrf,
                             "Content-Type":"application/json"})
        with self.assertRaises(HTTPError) as denied: reviewer.open(req,timeout=2)
        self.assertEqual(denied.exception.code,401)

    def test_coding_retry_is_operator_only_and_uses_the_existing_worker_boundary(self):
        _,body,_=self.request("/api/login","POST",{"username":"operator","password":"op-secret-test"})
        csrf=json.loads(body)["csrf"]
        path="/api/investigations/coding/123e4567-e89b-12d3-a456-426614174000/retry"
        headers={"Origin":self.base,"Sec-Fetch-Site":"same-origin","X-CSRF-Token":csrf,"Content-Type":"application/json"}
        self.assertEqual(self.request(path,"POST",{"requestId":"223e4567-e89b-12d3-a456-426614174000"},headers)[0],503)
        self.assertEqual(self.backend_calls[-1][1],"/internal/v1/investigation/java-repair/retry/123e4567-e89b-12d3-a456-426614174000")
        self.assertEqual(self.backend_calls[-1][2],"operator-backend-secret")
    def test_only_metrics_accept_the_local_docker_scrape_host(self):
        host = {"Host": f"host.docker.internal:{self.server.server_port}"}
        metrics = "/internal/v1/telemetry/metrics"
        self.assertEqual(self.request(metrics,headers=host)[0],403)
        with patch.dict(os.environ, {"C19_ENDPOINT":"http://127.0.0.1:4318"}):
            status, body, _ = self.request(metrics,headers=host)
            self.assertEqual(status,200)
            self.assertIn(b"repair_process_alive 1",body)
            self.assertNotIn(b"backend-secret",body)
            self.assertEqual(self.request(metrics,headers={**host,"Origin":"https://other.example"})[0],403)
            self.assertEqual(self.request("/api/session",headers=host)[0],403)

    def test_wrong_origin_and_unknown_api_are_rejected(self):
        self.assertEqual(self.request("/api/health")[0],401)
        self.request("/api/login","POST",{"username":"operator","password":"op-secret-test"})
        self.assertEqual(self.request("/api/not-allowed")[0],404)
        status,payload,_=self.request("/api/health")
        self.assertEqual(status,200)
        self.assertEqual(json.loads(payload)["Snapshot Service"]["status"],"UNKNOWN")
        headers={"Origin":"http://evil.example"}
        self.assertEqual(self.request("/api/session",headers=headers)[0],403)
    def test_static_page_does_not_contain_backend_credentials(self):
        code,body,_=self.request("/")
        self.assertEqual(code,200)
        self.assertNotIn(b"operator-backend-secret",body);self.assertNotIn(b"reviewer-backend-secret",body)
        for asset in gateway.DIST.rglob("*"):
            if asset.is_file():
                content=asset.read_bytes()
                self.assertNotIn(b"operator-backend-secret",content)
                self.assertNotIn(b"reviewer-backend-secret",content)

if __name__=="__main__":unittest.main(verbosity=2)
