"""Bounded, local OTLP tracing. Never pass inputs, responses, URLs, or exception messages."""
from contextlib import contextmanager
from contextvars import ContextVar
from datetime import datetime, timezone
from hashlib import md5
import json
import logging
from logging.handlers import RotatingFileHandler
import os
from pathlib import Path
from queue import Empty, Full, Queue
import re
from threading import Lock, Thread
from time import monotonic_ns, time_ns
from urllib.request import ProxyHandler, Request, build_opener
from uuid import UUID, uuid4


ENDPOINT = os.environ.get("C19_ENDPOINT", "")
ENABLED = bool(re.fullmatch(r"http://127\.0\.0\.1:[0-9]{1,5}", ENDPOINT))
CURRENT = ContextVar("repair_telemetry", default=None)
EVENTS = Queue(maxsize=256)
START_LOCK = Lock()
started = False
DISPLAY_ID = re.compile(r"(?:INC|INV|COD|PKG|REP|VAL|RUN)[0-9]{9,19}")
OUTCOMES = frozenset(("ok", "error", "rejected", "failed", "retry", "blocked", "abstained", "empty"))


def configure():
    """Enable telemetry for an already-imported inline offline demo worker."""
    global ENDPOINT, ENABLED
    ENDPOINT = os.environ.get("C19_ENDPOINT", "")
    ENABLED = bool(re.fullmatch(r"http://127\.0\.0\.1:[0-9]{1,5}", ENDPOINT))


def label(name, fallback):
    value = os.environ.get(name, fallback)
    return value if re.fullmatch(r"[a-z][a-z0-9-]{0,31}", value) else fallback


def anchor(kind, value):
    if not ENABLED or not value:
        return None
    try:
        identity = UUID(str(value))
    except (TypeError, ValueError):
        return None
    # Match the Java UUID.nameUUIDFromBytes anchor for this already-public identifier.
    digest = bytearray(md5(f"{kind}:{identity}".encode("ascii"), usedforsecurity=False).digest())
    digest[6] = (digest[6] & 15) | 48
    digest[8] = (digest[8] & 63) | 128
    return identity.hex, digest.hex()[:16]


def parent_from_header(value):
    if not isinstance(value, str) or not re.fullmatch(r"00-[a-f0-9]{32}-[a-f0-9]{16}-0[01]", value):
        return None
    _, trace, identity, _ = value.split("-")
    return None if trace == "0"*32 or identity == "0"*16 else (trace,identity)


def headers():
    active = CURRENT.get()
    return {} if active is None else {"traceparent": f"00-{active[0]}-{active[1]}-01"}


class Event:
    outcome = "ok"
    operational_id = None


@contextmanager
def span(name, *, link=None, remote_parent=None, operational_id=None, entity=None):
    event = Event()
    if not ENABLED or not re.fullmatch(r"[a-z][a-z0-9_.-]{0,63}", name):
        yield event
        return
    active = CURRENT.get()
    parent = None if link else remote_parent or active
    if active is not None:
        operational_id = operational_id if operational_id is not None else active[2]
        entity = entity if entity is not None else active[3]
    trace, identity = parent[0] if parent else uuid4().hex, uuid4().hex[:16]
    token = CURRENT.set((trace, identity, operational_id, entity))
    wall, tick = time_ns(), monotonic_ns()
    try:
        yield event
    except BaseException:
        event.outcome = "error"
        raise
    finally:
        CURRENT.reset(token)
        outcome = event.outcome if event.outcome in OUTCOMES else "ok"
        if outcome != "empty":
            duration = monotonic_ns() - tick
            attributes = {"repair.outcome": outcome}
            operational_id = event.operational_id or operational_id
            if isinstance(operational_id, str) and DISPLAY_ID.fullmatch(operational_id):
                attributes["repair.operational_id"] = operational_id
            if entity is not None:
                try:
                    attributes["repair.entity_uuid"] = str(UUID(str(entity)))
                except (ValueError, TypeError):
                    pass
            item = {"traceId": trace, "spanId": identity, "name": name, "kind": 1,
                    "startTimeUnixNano": str(wall), "endTimeUnixNano": str(wall + duration),
                    "status": {"code": 1 if outcome == "ok" else 2},
                    "attributes": otlp_attributes(attributes)}
            if link:
                item["links"] = [{"traceId": link[0], "spanId": link[1]}]
            if parent:
                item["parentSpanId"] = parent[1]
            log = {"timestamp": datetime.now(timezone.utc).isoformat(), "service": label("C19_SERVICE", "worker"),
                   "environment": label("C19_ENVIRONMENT", "local"), "trace_id": trace, "span_id": identity,
                   "severity": "INFO" if outcome == "ok" else "WARN", "event": name, "outcome": outcome,
                   "duration_ms": duration // 1_000_000, **{k[7:]: v for k, v in attributes.items() if k != "repair.outcome"}}
            enqueue(item, log)


def otlp_attributes(attributes):
    return [{"key": name, "value": {"stringValue": value}} for name, value in attributes.items()]


def enqueue(item, log):
    global started
    try:
        EVENTS.put_nowait((item, log))
        if not started:
            with START_LOCK:
                if not started:
                    Thread(target=export, name="repair-telemetry", daemon=True).start()
                    started = True
    except (Full, RuntimeError):
        pass


def export():
    service, environment = label("C19_SERVICE", "worker"), label("C19_ENVIRONMENT", "local")
    resource = {"attributes": otlp_attributes({"service.name": service, "deployment.environment.name": environment})}
    directory = os.environ.get("C19_LOG_DIR")
    handler = None
    if directory:
        try:
            handler = RotatingFileHandler(Path(directory) / f"{service}.jsonl", maxBytes=2 * 1024 * 1024,
                                          backupCount=2, encoding="utf-8")
        except OSError:
            pass
    opener = build_opener(ProxyHandler({}))
    while True:
        batch = [EVENTS.get()]
        while len(batch) < 32:
            try:
                batch.append(EVENTS.get_nowait())
            except Empty:
                break
        if handler:
            for _, log in batch:
                handler.emit(logging.LogRecord(service, logging.INFO, "", 0, json.dumps(log), (), None))
        data = {"resourceSpans": [{"resource": resource, "scopeSpans": [
            {"scope": {"name": "bank-repair"}, "spans": [item for item, _ in batch]}]}]}
        try:
            with opener.open(Request(ENDPOINT + "/v1/traces", data=json.dumps(data).encode(),
                                     headers={"Content-Type": "application/json"}), timeout=1):
                pass
        except OSError:
            pass
