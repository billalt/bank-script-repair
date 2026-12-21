"""Exercise the accounts-only failure and reviewed oracle in an isolated offline stack."""

import asyncio
import fcntl
import json
import secrets
from types import SimpleNamespace
from urllib.parse import urlencode
from datetime import datetime, timezone

from demo import (DemoStack, ROOT, configuration, expected_snapshot, layout, parse, require, run_script,
                  validation_images, validation_request, wait_for)
from demo_models import action
from repair_worker.investigation import InvestigationApi, investigate_once
from repair_worker.knowledge import FakeEmbedding
from repair_worker.provider import Reply, responses_payload
from accounts_validation import validate


class AccountsStack(DemoStack):
    def prepare_classified_smoke_release(self):
        catalogs = super().prepare_classified_smoke_release()
        accounts = self.prepare_accounts_release(self.release, {"repository": "bank-script-repair",
                                                                "commit": self.configured["source"]})
        self.workflow["INCIDENT_INVESTIGATION_ACCOUNTS_CATALOG"] = str(accounts)
        return [*catalogs, accounts]


class Fixture:
    """A reviewer-authored offline control. Managed live workers never import it."""

    def __init__(self, repair):
        self.repair = repair
        self.calls = 0

    async def complete(self, model, system, data, schema, output_cap):
        self.calls += 1
        request = responses_payload(model, system, data, schema, output_cap)
        context = json.loads(request["input"])
        require(not request["tools"] and not context.get("untrustedHistoricalRepairs"), "Unexpected tools or history")
        if self.repair:
            require(context["codingTask"]["validationProfile"]["name"] == "ACCOUNTS", "Expected accounts profile")
            for span in context["sourceRanges"]:
                for index, line in enumerate(span["lines"], span["first"]):
                    if "page.locator(V1Selectors.ACCOUNTS_LIST)" not in line:
                        continue
                    replacement = line.replace("page.locator(V1Selectors.ACCOUNTS_LIST)",
                                               'page.locator(V1Selectors.ACCOUNTS_LIST + ", #account-overview")')
                    result = {"decision": "PATCH", "summary": "Offline accounts layout oracle control.",
                              "evidence": ["c1", "c2", "c3"], "edits": [
                                  {"file": span["file"], "first": index, "last": index, "evidence": span["evidence"],
                                   "lines": [" " * span["indent"] + replacement]}]}
                    return Reply("SUCCESS", json.dumps({"result": result}), input_tokens=0, output_tokens=0)
            raise AssertionError("Missing complete editable accounts call site")

        packet = context["evidenceOverview"]["collectedEvidence"]
        source = next(item for item in packet if item["kind"] == "SOURCE"
                      and any("page.locator(V1Selectors.ACCOUNTS_LIST)" in line for line in item.get("lines", [])))
        ref = {key: source[key] for key in ("evidence", "file", "first", "last")}
        facts = [{"statement": "GET_ACCOUNTS reports a missing selector on the changed accounts page.",
                  "evidence": ["c1", "c2", "c3"]}]
        hypotheses = [{"cause": "The account list selector does not match the newly observed structure.",
                       "impact": "Account collection stops before transaction extraction.",
                       "evidence": ["c1", "c2", "c3"], "counterEvidence": [], "source": [ref]}]
        plan = [{"change": "Support the verified layouts in account lookup.",
                 "test": "Compare the accounts and transactions for both layouts.",
                 "preserve": "Preserve authentication, navigation, record validation and transaction extraction.",
                 "negativeTest": "Reject ambiguous lists.", "source": [ref]}]
        return action("SUBMIT_FINDINGS", disposition="FINDINGS", facts=facts, hypotheses=hypotheses,
                      unresolved=[], plan=plan, requirements=None)


async def agent(stack, repair, job):
    api = InvestigationApi(stack.url("incident"), stack.workflow["INCIDENT_INVESTIGATION_WORKER_TOKEN"], repair=repair)
    fixture = Fixture(repair)
    try:
        result = await asyncio.wait_for(investigate_once(api, fixture, repair=repair, embedding=FakeEmbedding()), 30)
        require(result and result["claim"]["job"] == job and fixture.calls == 1, "Unexpected job or call count")
        require(result.get("retrievedKnowledgeCount", 0) == 0, "Unrelated knowledge entered the accounts test")
    finally:
        await api.close()


def verify(stack):
    stack.activate()
    baseline = run_script(stack)
    require(baseline["status"] == "SUCCESS" and baseline["snapshot"] == expected_snapshot(), "V1 baseline failed")
    query = urlencode({"bankId": "mock-bank", "scriptVersion": "v1", "artifactDigest": stack.revision.name,
                       "operation": "GET_ACCOUNTS", "pageRole": "ACCOUNTS",
                       "before": datetime.now(timezone.utc).isoformat()})
    snapshot = stack.url("snapshot") + "/internal/v1/snapshots/baseline?" + query
    wait_for("accounts baseline evidence", lambda: baseline_ready(stack, snapshot, baseline["runId"]), 30)
    layout(stack, "accounts")
    result = run_script(stack)
    failed = result.get("scriptFailure", {})
    require(result["status"] == "SCRIPT_FAILURE" and failed.get("operation") == "GET_ACCOUNTS"
            and failed.get("failureReason") == "SELECTOR_MISMATCH", "The accounts-only failure did not reproduce")
    run = result["runId"]
    incident, diagnosis = wait_for("accounts diagnosis", lambda: stack.db(f"""
        SELECT i.incident_id,j.job_id FROM incident i JOIN diagnosis_job j USING(incident_id)
        WHERE i.anchor_run_id='{run}' AND i.operation='GET_ACCOUNTS' AND j.state='COMPLETED'
    """), 60).split("|")
    base = stack.url("incident") + "/internal/v1"
    operator = stack.workflow["INCIDENT_INVESTIGATION_OPERATOR_TOKEN"]
    parent = parse(f"{base}/investigation/admit/{diagnosis}", token=operator, method="POST")["job"]
    asyncio.run(agent(stack, False, parent))
    status = parse(f"{base}/investigation/{parent}/status", token=operator)
    require(status["state"] == "COMPLETED", f"Offline investigation state {status['state']} {status['reason']}")
    job = parse(f"{base}/investigation/java-repair/admit/{parent}", token=operator, method="POST")["job"]
    preview = parse(f"{base}/investigation/java-repair/{job}/package-preview", token=operator)
    require(preview["readinessStatus"] == "READY", f"Accounts package blocked: {preview['missingEvidence']}")
    asyncio.run(agent(stack, True, job))
    v = parse(f"{base}/validation/{job}/submit", token=operator, method="POST", data={"profile": "ACCOUNTS"})
    images = validation_images(stack)
    token = stack.workflow["INCIDENT_VALIDATION_WORKER_TOKEN"]
    port = stack.ports["incident"]
    claim = validation_request(port, token, "claim")
    require(claim["candidate"]["job"] == job and len(claim["candidate"]["files"]) == 1
            and "/src/main/java/" in claim["candidate"]["files"][0]["path"], "Unexpected candidate scope")
    options = SimpleNamespace(repo=ROOT, manifests=stack.release, repository="bank-script-repair",
                              bank_image=images[0], java_image=images[1], seconds=240)
    report = validate(claim["candidate"], options)
    final = validation_request(port, token, job + "/finish", {"key": claim["key"], "report": report})
    require(final["approvalEligible"], f"Independent accounts validation failed: {report}")
    print(json.dumps({"offline": True, "incident": incident, "investigation": parent, "candidate": job,
                      "validation": v["run"], "report": report}))


def baseline_ready(stack, endpoint, run):
    from urllib.error import HTTPError
    try:
        return parse(endpoint, token=stack.evidence_read_token())["run"]["runId"] == run
    except HTTPError as error:
        if error.code != 404:
            raise
        return False


def main():
    project = "ngwi-test-" + secrets.token_hex(5)
    state = ROOT / ".local" / project
    state.mkdir(mode=0o700, parents=True)
    with (state.parent / "dev.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        stack = AccountsStack(state, project, configuration(False))
        try:
            stack.up()
            verify(stack)
        finally:
            stack.down()


if __name__ == "__main__":
    main()
