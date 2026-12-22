"""Instrument the managed Mock Bank without changing the pinned application source."""
from app.accounts_server import app as bank
from repair_worker import telemetry


async def app(scope, receive, send):
    if scope["type"] != "http":
        return await bank(scope, receive, send)
    trace = next((value.decode("ascii", "ignore") for name,value in scope.get("headers", ())
                  if name == b"traceparent" and len(value) == 55), None)
    with telemetry.span("http.mock_bank", remote_parent=telemetry.parent_from_header(trace)) as event:
        async def response(message):
            if message["type"] == "http.response.start":
                status = message["status"]
                event.outcome = "error" if status >= 500 else "rejected" if status >= 400 else "ok"
            await send(message)
        return await bank(scope, receive, response)
