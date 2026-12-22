"""Assert the real emitted C19 telemetry without invoking agents or bank operations."""
import json
from pathlib import Path
import re
import time
from urllib.parse import urlencode
from urllib.request import ProxyHandler, Request, build_opener

import observability


def get(url):
    with build_opener(ProxyHandler({})).open(url, timeout=4) as response:
        return json.loads(response.read(2_000_000))


def wait(check, seconds=25):
    deadline = time.monotonic() + seconds
    last = None
    while time.monotonic() < deadline:
        try:
            value = check()
            if value:
                return value
        except (OSError, ValueError, KeyError) as error:
            last = type(error).__name__
        time.sleep(.5)
    raise RuntimeError("Expected observability signal unavailable: " + (last or "no matching data"))


def query(base, expression):
    result = get(base + "/api/v1/query?" + urlencode({"query": expression}))
    return result["data"]["result"]


def service_spans(jaeger, service, operation):
    data = get(jaeger + "/api/traces?" + urlencode({"service": service, "operation": operation,
                                                  "lookback": "1h", "limit": "15"}))
    return [span for record in data.get("data", []) for span in record["spans"]
            if span["operationName"] == operation]


def verify_demo(stack, incident, run, report_path):
    config = stack.observability_ports
    jaeger = observability.endpoint(config, "jaeger")
    prometheus = observability.endpoint(config, "prometheus")
    grafana = observability.endpoint(config, "grafana")
    trace = run.replace("-", "")
    dashboard_ids = {"c19-" + name for name in ("system", "pipeline", "agents", "budget", "rag", "infra")}
    wait(lambda: dashboard_ids <= {item["uid"] for item in get(grafana + "/api/search")})
    root = wait(lambda: get(jaeger + "/api/traces/" + trace)["data"])
    if not any(span["operationName"] == "script.execute" for span in root[0]["spans"]):
        raise RuntimeError("The NGWI execution root span is absent")
    linked = wait(lambda: [span for span in service_spans(jaeger,"ngwi","kafka.publish")
                           if any(ref["traceID"] == trace for ref in span["references"])])
    producer = linked[0]["traceID"]
    consumer = wait(lambda: [span for span in service_spans(jaeger, "snapshot", "kafka.evidence.consume")
                             if any(ref["traceID"] == producer for ref in span["references"])])
    wait(lambda: service_spans(jaeger, "incident", "kafka.failure.consume"))
    agent = wait(lambda: service_spans(jaeger, "offline-demo", "coding.run"))
    agent_trace = agent[0]["traceID"]
    wait(lambda: [span for span in service_spans(jaeger, "incident", "http.accounting")
                  if span["traceID"] == agent_trace])
    for operation in ("evidence.collect","coding.package","candidate.create","validation.finish",
                      "review.decision","knowledge.indexed"):
        wait(lambda: service_spans(jaeger, "incident", operation))
    wait(lambda: service_spans(jaeger, "offline-demo", "publisher.run"))
    validation = wait(lambda: service_spans(jaeger, "offline-demo", "validation.run"))
    validation_traces = {item["traceID"] for item in validation}
    wait(lambda: [item for item in service_spans(jaeger, "incident", "http.validation")
                  if item["traceID"] in validation_traces])
    wait(lambda: service_spans(jaeger, "offline-demo", "rag.embedding"))
    budget = wait(lambda: query(prometheus, "repair_budget_available_microdollars"))
    assert float(budget[0]["value"][1]) == 1120000, "Offline instrumentation changed the budget"
    match_metrics = wait(lambda: query(prometheus, 'repair_rag_prompt_matches_total{decision="INCLUDED"}'))
    assert any(float(metric["value"][1]) > 0 for metric in match_metrics)
    spans = wait(lambda: query(prometheus, "repair_workflow_calls_total"))
    assert all(not any(re.search(r"(trace|span)_id|entity|operational_id", key) for key in m["metric"])
               for m in spans)
    log_path = Path(stack.state / "telemetry/ngwi.jsonl")
    logs = [json.loads(line) for line in log_path.read_text().splitlines()]
    matching_log = next(item for item in logs if item["event"] == "script.result" and item.get("entity_uuid") == run)
    assert matching_log["operational_id"].startswith("RUN")
    allowed = {"timestamp","severity","service","environment","trace_id","span_id",
               "event","outcome","duration_ms","operational_id","entity_uuid"}
    for path in (stack.state / "telemetry").glob("*.jsonl"):
        assert path.stat().st_size < 3 * 1024 * 1024
        for line in path.read_text().splitlines():
            assert json.loads(line).keys() <= allowed
            assert not any(secret in line for secret in ("demo_user","demo_password","Bearer ","<form","sk-proj-"))
    probe = stack.url("incident") + "/internal/v1/reports/incidents/" + incident
    credential = stack.workflow["INCIDENT_INVESTIGATION_OPERATOR_TOKEN"]

    def probe_report():
        with build_opener(ProxyHandler({})).open(
                Request(probe, headers={"Authorization":"Bearer " + credential}), timeout=6) as response:
            assert response.status == 200 and json.load(response)["incident"]["id"] == incident
            return response.headers["traceparent"].split("-")[1]


    observability.compose(stack, config, "stop", "collector", timeout=25)
    try:
        probe_report()
    finally:
        observability.compose(stack, config, "start", "collector", timeout=30)
    wait(lambda: [item for item in query(prometheus, 'up{job="collector"}') if item["value"][1] == "1"])
    recovered = probe_report()
    wait(lambda: get(jaeger + "/api/traces/" + recovered)["data"])
    evidence = {"executionTrace": trace, "kafkaProducerTrace": producer, "kafkaConsumerTrace": consumer[0]["traceID"],
                "codingTrace": agent_trace, "incident": incident, "log": matching_log, "grafanaDashboards": 6,
                "collectorRecovery": "passed", "budgetMicrodollars": int(float(budget[0]["value"][1]))}
    evidence["executionTraceSpans"] = root[0]["spans"]
    Path(report_path).write_text(json.dumps(evidence, indent=2) + "\n")
    return evidence
