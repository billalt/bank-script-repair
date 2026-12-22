import json
import os
from pathlib import Path
import socket
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from tempfile import TemporaryDirectory
from threading import Thread
import time
import unittest
from unittest.mock import patch

from repair_worker import telemetry


class TelemetryTest(unittest.TestCase):
    def test_trace_and_log_export_contains_only_allowed_data_and_recovers(self):
        with TemporaryDirectory() as directory:
            seen = []

            class Receiver(BaseHTTPRequestHandler):
                def do_POST(self):
                    payload = self.rfile.read(int(self.headers["Content-Length"]))
                    seen.append((self.path, json.loads(payload)))
                    self.send_response(200)
                    self.end_headers()

                def log_message(self, *_):
                    pass

            with socket.socket() as slot:
                slot.bind(("127.0.0.1", 0))
                port = slot.getsockname()[1]
            with patch.dict(os.environ, {"C19_ENDPOINT": f"http://127.0.0.1:{port}",
                                        "C19_SERVICE": "test-worker", "C19_LOG_DIR": directory}):
                telemetry.configure()
                with telemetry.span("outage.probe"):
                    self.assertIn("traceparent", telemetry.headers())
                server = ThreadingHTTPServer(("127.0.0.1", port), Receiver)
                thread = Thread(target=server.serve_forever, daemon=True)
                thread.start()
                try:
                    raw = "Bearer secret-value"
                    with telemetry.span("ignored " + raw, operational_id=raw, entity=raw):
                        self.assertEqual({}, telemetry.headers())
                    with telemetry.span("coding.run", operational_id="COD000000001",
                                        entity="6c47b21f-13ac-46cd-8bec-39477454ab3e"):
                        parent = telemetry.headers()["traceparent"]
                        with telemetry.span("nested", operational_id=raw, entity=raw):
                            pass
                    deadline = time.monotonic() + 5
                    while time.monotonic() < deadline:
                        payloads = [span for _, body in seen for record in body["resourceSpans"]
                                    for scope in record["scopeSpans"] for span in scope["spans"]]
                        subjects = {span["name"]: span for span in payloads}
                        if "coding.run" in subjects and "nested" in subjects:
                            break
                        time.sleep(.02)
                    self.assertEqual(subjects["coding.run"]["traceId"], parent.split("-")[1])
                    self.assertEqual(subjects["nested"]["parentSpanId"], parent.split("-")[2])
                    self.assertNotIn(raw, json.dumps(seen))
                    log = (Path(directory) / "test-worker.jsonl").read_text()
                    self.assertIn("COD000000001", log)
                    self.assertNotIn(raw, log)
                finally:
                    server.shutdown()
                    server.server_close()
            telemetry.configure()


if __name__ == "__main__":
    unittest.main()
