"""Managed validation HTTP transport. The trusted validator's bytes remain unchanged."""
import http.client
import json

from repair_worker import telemetry
from worker import request as ordinary_request


def request(port, token, path, payload=None):
    trace = telemetry.headers()
    if not trace:
        return ordinary_request(port, token, path, payload)
    data = None if payload is None else json.dumps(payload)
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=8)
    try:
        connection.request("POST", "/internal/v1/validation/" + path, body=data,
                           headers={"Authorization": "Bearer " + token, "Content-Type": "application/json", **trace})
        response = connection.getresponse()
        if response.status == 204:
            return None
        raw = response.read(80001)
        if response.status != 200 or len(raw) > 80000:
            raise RuntimeError(f"Validation API status {response.status}")
        return json.loads(raw)
    finally:
        connection.close()
