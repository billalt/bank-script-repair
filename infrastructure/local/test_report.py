import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from unittest.mock import patch
import uuid

import report


class ReportingCliTest(unittest.TestCase):
    def test_fetch_uses_managed_loopback_port_and_operator_token(self):
        class Response:
            def __enter__(self): return self
            def __exit__(self, *args): pass
            def read(self, limit): return b'{"incident":{}}'

        with tempfile.TemporaryDirectory() as directory:
            state=Path(directory); config=state/"environment.json"
            config.write_text(json.dumps({report.OPERATOR_TOKEN:"s"*64,"ports":{"incident":19083}}))
            config.chmod(0o600)
            with patch.dict(os.environ,{"DEV_STATE_DIR":str(state)},clear=True), \
                 patch.object(report.urllib.request,"urlopen",return_value=Response()) as send:
                report.fetch(str(uuid.UUID(int=9)))
            request=send.call_args.args[0]
            self.assertEqual("http://127.0.0.1:19083/internal/v1/reports/incidents/00000000-0000-0000-0000-000000000009",
                             request.full_url)
            self.assertEqual("Bearer "+"s"*64,request.get_header("Authorization"))

    def test_operator_token_uses_managed_private_state(self):
        with tempfile.TemporaryDirectory() as directory:
            state = Path(directory)
            config = state / "environment.json"
            config.write_text(json.dumps({report.OPERATOR_TOKEN: "s" * 64}))
            config.chmod(0o600)
            with patch.dict(os.environ, {"DEV_STATE_DIR": str(state)}, clear=True):
                self.assertEqual("s" * 64, report.operator_token())
            config.chmod(0o644)
            with patch.dict(os.environ, {"DEV_STATE_DIR": str(state)}, clear=True):
                with self.assertRaisesRegex(ValueError, "mode 0600"):
                    report.operator_token()

    def test_fetch_uses_authorized_api_and_bounded_json(self):
        class Response:
            def __enter__(self): return self
            def __exit__(self, *args): pass
            def read(self, limit): return b'{"incident":{}}'

        with patch.object(report.urllib.request, "urlopen", return_value=Response()) as send:
            value = report.fetch(str(uuid.UUID(int=1)), base="http://127.0.0.1:8083/internal/v1/reports",
                                 token="t" * 40)
        self.assertEqual({"incident": {}}, json.loads(value))
        request = send.call_args.args[0]
        self.assertEqual("Bearer " + "t" * 40, request.get_header("Authorization"))
        self.assertIn("/incidents/00000000-0000-0000-0000-000000000001", request.full_url)

    def test_fetch_rejects_missing_authorization_and_invalid_incident(self):
        with patch.object(report.urllib.request, "urlopen") as send:
            with self.assertRaisesRegex(ValueError, "operator token"):
                report.fetch(str(uuid.UUID(int=2)), base="http://127.0.0.1/reports", token="")
            send.assert_not_called()
        with self.assertRaises(ValueError):
            report.fetch("not-a-uuid", base="http://127.0.0.1/reports", token="t" * 40)

    def test_fetch_does_not_echo_http_error_body(self):
        from urllib.error import HTTPError
        error = HTTPError("http://127.0.0.1", 401, "unauthorized", {}, None)
        with patch.object(report.urllib.request, "urlopen", side_effect=error):
            with self.assertRaisesRegex(RuntimeError, "HTTP 401") as caught:
                report.fetch(str(uuid.UUID(int=3)), base="http://127.0.0.1/reports", token="t" * 40)
        self.assertNotIn("unauthorized", str(caught.exception))


if __name__ == "__main__":
    unittest.main()
