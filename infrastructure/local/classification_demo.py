"""Negative admission controls against the disposable demo's persisted diagnosis."""

import json
from urllib.error import HTTPError
from uuid import UUID


def verify_classification(stack, incident, diagnosis, operator, parse, require):
    if not stack.isolated:
        raise RuntimeError("Classification controls require the disposable demonstration")
    diagnosis = UUID(diagnosis)
    base = stack.url("incident") + "/internal/v1/"
    query = f"""
        SELECT jsonb_build_object('context',failure_context,'finding',result,
            'preparation',preparation_status,'input',diagnosis_input,'reference',failure_ref)
        FROM diagnosis_job WHERE job_id='{diagnosis}'
    """
    fixture = json.loads(stack.db(query))

    def write(context, finding, preparation, reference):
        result = {**fixture["finding"], "finding": finding}
        payload = json.dumps(dict(context=context, finding=result, preparation=preparation,
                                  reference=reference, input=fixture["input"] if preparation == "READY" else None))
        stack.db(f"""
            UPDATE diagnosis_job SET failure_context=NULLIF(x.doc->'context','null'::jsonb), result=x.doc->'finding',
                preparation_status=x.doc->>'preparation', diagnosis_input=NULLIF(x.doc->'input','null'::jsonb),
                failure_ref=x.doc->'reference'
            FROM (SELECT $fixture${payload}$fixture$::jsonb AS doc) x WHERE job_id='{diagnosis}'
        """)

    auth = dict(operation="LOGIN", reason="AUTHENTICATION_FAILED",
                step="policy.login.authentication-failed", category="AUTHENTICATION")
    infra = dict(operation="START_BROWSER", reason="BROWSER_START_FAILED",
                 step="policy.start-browser.browser-start-failed", category="INFRASTRUCTURE")
    layout = fixture["context"]
    reference = fixture["reference"]
    scenarios = (
        ("authentication", auth, "STRUCTURE_CHANGED", "INELIGIBLE", reference, "AUTHENTICATION"),
        ("infrastructure", infra, "STRUCTURE_CHANGED", "INELIGIBLE",
         {**reference, "operation": "START_BROWSER"}, "INFRASTRUCTURE"),
        ("unknown", None, "STRUCTURE_CHANGED", "INELIGIBLE", reference, "UNCLASSIFIED"),
        ("missing", layout, "NO_BASELINE", "NO_BASELINE", reference, "EVIDENCE_INSUFFICIENT"),
        ("conflicting", layout, "EVIDENCE_CORRUPT", "EVIDENCE_CORRUPT", reference, "EVIDENCE_CONFLICT"),
        ("inconsistent-pins", layout, "STRUCTURE_CHANGED", "READY",
         {**reference, "contentSha256": "0" * 64}, "EVIDENCE_CONFLICT"),
        ("ambiguous", layout, "NORMALIZATION_UNKNOWN", "INELIGIBLE", reference, "AMBIGUOUS_LAYOUT"),
        ("unchanged", layout, "STRUCTURE_UNCHANGED", "INELIGIBLE", reference, "NO_LAYOUT_CHANGE"),
    )
    results = {}
    try:
        for name, context, finding, preparation, ref, reason in scenarios:
            write(context, finding, preparation, ref)
            try:
                parse(base + f"investigation/admit/{diagnosis}", token=operator, method="POST")
            except HTTPError as error:
                require(error.code == 409, f"{name} returned unexpected status {error.code}")
            else:
                raise RuntimeError(f"{name} incorrectly admitted an investigation")
            report = parse(base + "reports/incidents/" + incident, token=operator)
            triage = report["diagnosis"]["triage"]
            require(not triage["repairEligible"] and triage["reason"] == reason,
                    f"{name} returned unexpected triage {triage}")
            results[name] = reason
    finally:
        write(layout, fixture["finding"]["finding"], fixture["preparation"], reference)

    for table in ("investigation_job", "investigation_turn", "repair_send", "java_repair_candidate",
                  "patch_validation", "patch_review", "repair_knowledge"):
        require(stack.db(f"SELECT count(*) FROM {table}") == "0", f"Unexpected negative scenario rows in {table}")
    return {"negativeScenarios": results, "negativeModelCalls": 0, "negativeReservations": 0}
