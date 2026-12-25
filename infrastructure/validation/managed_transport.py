"""Managed validation HTTP transport. The trusted validator's bytes remain unchanged."""
import http.client
import json

from repair_worker import telemetry

class ValidationApiError(RuntimeError):
    def __init__(self, status):
        self.status = status
        super().__init__(f"Validation API status {status}")

    @property
    def retryable(self):
        return self.status in (408, 429) or 500 <= self.status <= 599


def request(port, token, path, payload=None):
    trace = telemetry.headers()
    data = None if payload is None else json.dumps(payload)
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=8)
    try:
        connection.request("POST", "/internal/v1/validation/" + path, body=data,
                           headers={"Authorization": "Bearer " + token, "Content-Type": "application/json", **trace})
        response = connection.getresponse()
        if response.status == 204:
            return None
        raw = response.read(80001)
        if response.status != 200:
            raise ValidationApiError(response.status)
        if len(raw) > 80000:
            raise ValidationApiError(413)
        return json.loads(raw)
    except (OSError, http.client.HTTPException) as error:
        raise ValidationApiError(503) from error
    finally:
        connection.close()
