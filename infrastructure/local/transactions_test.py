"""Drive transaction repair, approved indexing and retrieval in a disposable offline stack."""

import argparse
import asyncio
import fcntl
import json
import os
import secrets
import sys
import tempfile
import uuid
from dataclasses import replace
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlencode

from accounts_test import baseline_ready
from demo import (Client, DemoStack, LocalPulls, ROOT, configuration, expected_snapshot, git, layout, parse,
                  publish_one, require, run_script, validate_job, validation_images, wait_for)
from demo_models import transaction_findings, transaction_patch
from publisher import GitHubPulls
from review import ApiError
from dev import RELEASE_FAILURE_POLICIES, resolve_embedding_model_dir, save
import observability
import observability_verify
from repair_worker import telemetry
from repair_worker.investigation import InvestigationApi, investigate_once
from repair_worker.knowledge import LocalEmbedding, REVISION, ingest
from repair_worker.provider import responses_payload


class TransactionsStack(DemoStack):
    github_repository = None
    failure_policies = (RELEASE_FAILURE_POLICIES[1],)

    def prepare_classified_smoke_release(self):
        paths = super().prepare_classified_smoke_release()
        catalog = self.prepare_transactions_release(self.release, {"repository": "bank-script-repair",
                                                                  "commit": self.configured["source"]})
        self.workflow["INCIDENT_INVESTIGATION_TRANSACTIONS_CATALOG"] = str(catalog)
        self.workflow["INCIDENT_KNOWLEDGE_FAKE"] = "false"
        return [*paths, catalog]

    def start(self, name, command, environment, inputs, cwd=ROOT):
        if name == "incident" and self.github_repository:
            environment = {**environment, "INCIDENT_REVIEW_PUBLICATION_MODE": "GITHUB",
                           "INCIDENT_REVIEW_PUBLICATION_REPOSITORY": self.github_repository}
        if name == "ngwi":
            environment = {**environment, "NGWI_RUNTIME_EVIDENCE_SUCCESS_INTERVAL": "1s"}
        super().start(name, command, environment, inputs, cwd)


class Fixture:
    """Deterministic model transport that checks the exact serialized request."""

    def __init__(self, repair, historical):
        self.repair = repair
        self.historical = historical
        self.calls = 0

    async def complete(self, model, system, data, schema, output_cap):
        self.calls += 1
        request = responses_payload(model, system, data, schema, output_cap)
        context = json.loads(request["input"])
        require(not request["tools"], "The scoped agents must remain tool-free")
        history = context.get("untrustedHistoricalRepairs", [])
        expected = {self.historical} if self.historical else set()
        require({item["id"] for item in history} == expected, "Unexpected repair advice in the serialized request")
        if self.repair:
            task = context["codingTask"]
            contracts = task["reviewedNegativeContracts"]
            actual = {(row["operation"], row["failureReason"], row["diagnosticSelector"]) for row in contracts}
            require(len(contracts) == 4 and actual == {
                ("GET_TRANSACTIONS", "SELECTOR_MISMATCH", "#transactionsTable"),
                ("GET_TRANSACTIONS", "INVALID_DATA", ".transaction-amount"),
                ("GET_TRANSACTIONS", "INVALID_DATA", ".transaction-id"),
                ("GET_TRANSACTIONS", "INVALID_DATA", "#accountNumber"),
            }, "Serialized coding request omitted exact reviewed diagnostics")
            require("precedence over conflicting investigation suggestions" in task["reviewedNegativeContractRule"],
                    "Serialized coding request omitted reviewed contract precedence")
            return transaction_patch(context)
        reply = transaction_findings(context)
        source = next(item for item in context["evidenceOverview"]["collectedEvidence"]
                      if item["kind"] == "SOURCE" and any('String TRANSACTIONS_TABLE =' in line for line in item["lines"]))
        first = next(number for number, line in enumerate(source["lines"], source["first"])
                     if 'String TRANSACTIONS_TABLE =' in line)
        require(first < source["last"] and 'String TRANSACTIONS_TABLE_ELEMENT =' in source["lines"][first - source["first"] + 1],
                "Expected the old table selector and its alias in the same receipt")
        decision = json.loads(reply.text)
        decision["action"]["arguments"]["hypotheses"][0]["source"].append(
            {"evidence": source["evidence"], "file": source["file"], "first": first, "last": first + 1})
        return replace(reply, text=json.dumps(decision))


def reproduce(stack, mode):
    layout(stack, "v1")
    parse(stack.url("bank") + "/admin/data", method="PUT", data={"mode": mode}, ca=stack.ca)
    baseline = run_script(stack)
    require(baseline["status"] == "SUCCESS" and baseline["snapshot"] == expected_snapshot(),
            "The pinned original failed the V1 transaction baseline")
    query = urlencode({"bankId": "mock-bank", "scriptVersion": "v1", "artifactDigest": stack.revision.name,
                       "operation": "GET_TRANSACTIONS", "pageRole": "TRANSACTIONS",
                       "before": datetime.now(timezone.utc).isoformat()})
    snapshot = stack.url("snapshot") + "/internal/v1/snapshots/baseline?" + query
    wait_for("fresh successful transaction HTML", lambda: baseline_ready(stack, snapshot, baseline["runId"]), 30)
    return record_failure(stack)


def record_failure(stack):
    layout(stack, "transactions")
    failure = run_script(stack)
    detail = failure.get("scriptFailure", {})
    require(failure["status"] == "SCRIPT_FAILURE" and detail.get("operation") == "GET_TRANSACTIONS"
            and detail.get("failureReason") == "SELECTOR_MISMATCH" and detail.get("selector") == "#transactionsTable",
            "The original transaction table mismatch did not reproduce")
    run = str(uuid.UUID(failure["runId"]))
    incident, diagnosis = wait_for("Kafka transaction diagnosis", lambda: stack.db(f"""
        SELECT i.incident_id,d.job_id FROM incident i JOIN diagnosis_job d USING(incident_id)
        WHERE i.anchor_run_id='{run}' AND i.operation='GET_TRANSACTIONS' AND d.state='COMPLETED'
    """), 60).split("|")
    return run, incident, diagnosis


async def agent(stack, embedding, job, repair=False, prior=None):
    api = InvestigationApi(stack.url("incident"), stack.workflow["INCIDENT_INVESTIGATION_WORKER_TOKEN"], repair=repair)
    fixture = Fixture(repair, prior)
    try:
        result = await asyncio.wait_for(investigate_once(api, fixture, repair=repair, embedding=embedding), 55)
        require(result and result["claim"]["job"] == job and fixture.calls == 1, "Expected exactly one deterministic dispatch")
        require(result.get("retrievedKnowledgeCount", 0) == int(prior is not None),
                "Unexpected operation-scoped retrieval count")
    finally:
        await api.close()


async def prepare(stack, embedding, diagnosis, prior=None):
    base = stack.url("incident") + "/internal/v1/investigation/"
    operator = stack.workflow["INCIDENT_INVESTIGATION_OPERATOR_TOKEN"]
    investigation = parse(base + "admit/" + diagnosis, token=operator, method="POST")["job"]
    await agent(stack, embedding, investigation, prior=prior)
    status = parse(base + investigation + "/status", token=operator)
    require(status["state"] == "COMPLETED" and status["result"]["disposition"] == "FINDINGS",
            f"Transaction investigation did not produce accepted findings: {status['state']} {status['reason']}")
    job = parse(base + "java-repair/admit/" + investigation, token=operator, method="POST")["job"]
    preview = parse(base + f"java-repair/{job}/package-preview", token=operator)
    require(preview["readinessStatus"] == "READY", f"Transaction package is blocked: {preview['missingEvidence']}")
    await agent(stack, embedding, job, repair=True, prior=prior)
    status = parse(base + job + "/status", token=operator)
    require(status["state"] == "COMPLETED",
            f"Transaction coding did not complete: {status['state']} {status['reason']} {status.get('diagnostic')}")
    candidate = parse(base + f"java-repair/{job}/candidate", token=operator)
    require(len(candidate["files"]) == 1 and candidate["files"][0]["path"].endswith("/MockBankV1TransactionsExtractor.java")
            and candidate["source"]["bundleDigest"] == stack.revision.name
            and candidate["source"]["commit"] == stack.configured["source"] and candidate["codingPackageDigest"]
            and candidate["validationProfileDigest"] and prior not in candidate["evidence"],
            "Unexpected candidate scope, source pin or citation")
    return investigation, job


def approve_and_publish(stack, incident, candidate, status):
    require(stack.isolated and stack.project.startswith("ngwi-test-"), "Synthetic approval requires an isolated stack")
    port = stack.ports["incident"]
    reviewer = Client(port, stack.workflow["INCIDENT_REVIEW_REVIEWERS"].split(":", 1)[1])
    detail = reviewer.call(candidate)
    require(detail["incident"]["id"] == incident and detail["validation"]["run"] == status["run"]
            and status["approvalEligible"], "Review does not correspond to the validated transaction repair")
    intent = {
        "candidateHash": detail["candidateHash"], "run": status["run"], "decision": "APPROVE",
        "comment": "Synthetic transaction fixture approval after independent validation",
    }
    if stack.github_repository:
        for fields in ({}, {"publicationMode": "GITHUB", "publicationRepository": "another/repository"}):
            try:
                reviewer.call(candidate + "/decision", method="POST", data={**intent, **fields})
            except ApiError as error:
                require(error.status == 409, "Expected a publication-intent conflict")
            else:
                raise AssertionError("GitHub publication accepted missing or mismatched intent")
        intent.update(publicationMode="GITHUB", publicationRepository=stack.github_repository)
    decision = reviewer.call(candidate + "/decision", method="POST", data=intent)
    require(decision["reviewer"] == "synthetic-demo" and decision["publicationState"] == "QUEUED", "Approval mismatch")
    with tempfile.TemporaryDirectory(prefix="transactions-publication-", dir=stack.state) as folder:
        directory = Path(folder)
        remote = directory / "remote.git"
        git(directory, "clone", "--bare", "--no-local", "--", str(ROOT), str(remote))
        publisher = Client(port, stack.workflow["INCIDENT_REVIEW_PUBLISHER_TOKEN"])
        config = {"repo": ROOT, "manifests": stack.release,
                  "repository": "bank-script-repair", "remote": str(remote)}
        if stack.github_repository:
            return publish_with_mock_github(stack, reviewer, publisher, candidate, config, remote, decision)
        published = publish_one(publisher, {**config, "pulls": LocalPulls(directory / "pulls.json")})
        require(published is not None and published["publicationState"] == "PUBLISHED" and
                published["prUrl"].startswith("https://example.invalid/") and
                git(remote, "rev-parse", "main").decode().strip() == stack.configured["source"],
                f"Transaction publication did not satisfy the simulated publisher contract: {published}")
        return published["prUrl"]


def publish_with_mock_github(stack, reviewer, publisher, candidate, config, remote, approval):
    sys.path.insert(0, str(ROOT / "infrastructure/review/tests"))
    from mock_github import MockGitHub

    repo = stack.github_repository
    pin = stack.configured["source"]
    require(approval["publicationMode"] == "GITHUB" and approval["publicationRepository"] == repo,
            "GitHub approval did not bind its repository")
    require(publisher.call("publisher/claim?mode=SIMULATED", method="POST") is None
            and publisher.call("publisher/claim?mode=GITHUB&repository=another/repository", method="POST") is None,
            "A mismatched worker was allowed to claim the approved publication")
    advanced = git(remote, "-c", "user.name=Offline Fixture", "-c", "user.email=fixture@example.invalid",
                   "commit-tree", pin + "^{tree}", "-p", pin, "-m", "Advance disposable main").decode().strip()
    git(remote, "update-ref", "refs/heads/main", advanced)
    mock = MockGitHub(repo, remote, lose_create_response=True)
    config.update(mode="GITHUB", destination=repo, pulls=GitHubPulls(repo, "test_token_" + "x" * 24))
    with mock.transport():
        failed = publish_one(publisher, config)
        require(failed["publicationState"] == "FAILED" and failed["error"] == "GITHUB_FAILED" and failed["commit"],
                "Expected a failed result retaining the repair commit after the lost response")
        queued = reviewer.call(candidate + "/publication/retry", method="POST")
        require(queued["publicationState"] == "QUEUED" and queued["publicationMode"] == "GITHUB",
                "Retry did not preserve GitHub intent")
        result = publish_one(publisher, config)
        require(publish_one(publisher, config) is None, "Published work was dispatched twice")
    require(result["publicationState"] == "PUBLISHED" and result["commit"] == failed["commit"]
            and mock.requests == ["GET", "POST", "GET"], "Expected one GitHub create with idempotent recovery")
    base = "repair-base/" + pin
    require(mock.ref(base)["sha"] == pin and mock.ref("main")["sha"] == advanced
            and git(remote, "rev-parse", result["commit"] + "^").decode().strip() == pin,
            "GitHub publication changed main or used the wrong base")
    return {"mockPullRequest": result["prUrl"], "base": base, "source": pin, "commit": result["commit"]}


async def verify(stack, info):
    installed = stack.activate()
    operator = stack.workflow["INCIDENT_INVESTIGATION_OPERATOR_TOKEN"]
    base = stack.url("incident") + "/internal/v1"
    embedding = LocalEmbedding()
    api = InvestigationApi(stack.url("incident"), stack.workflow["INCIDENT_INVESTIGATION_WORKER_TOKEN"])
    try:
        run, incident, diagnosis = reproduce(stack, "default")
        info.update(run=run, incident=incident)
        _, candidate = await prepare(stack, embedding, diagnosis)
        info["candidate"] = candidate
        parse(base + f"/validation/{candidate}/submit", token=operator, method="POST", data={"profile": "TRANSACTIONS"})
        validation_details = {}
        status = validate_job(stack, candidate, validation_images(stack), validation_details)
        info["validation"] = validation_details
        publication = approve_and_publish(stack, incident, candidate, status)
        info["githubPublication" if stack.github_repository else "simulatedPullRequest"] = publication
        require(await ingest(api, embedding) == 1 and await ingest(api, embedding) == 0,
                "MiniLM ingestion did not index and reconcile the approved repair")
        row = stack.db(f"""
            SELECT model,revision,vector_dims(embedding) FROM repair_knowledge k
            JOIN eligible_repair_knowledge e ON e.job_id=k.candidate_id AND e.run_id=k.approved_run
                AND e.candidate_hash=k.candidate_hash
            WHERE e.job_id='{uuid.UUID(candidate)}' AND e.operation='GET_TRANSACTIONS'
        """)
        require(row == f"{embedding.model}|{embedding.revision}|384", "Missing approved transaction embedding binding")
        info["embedding"] = row.split("|")
        _, second, next_diagnosis = reproduce(stack, "evidence-hierarchy")
        require(second != incident, "Expected a separate transaction incident")
        investigation, coding = await prepare(stack, embedding, next_diagnosis, candidate)
        info.update(retrievalIncident=second, retrievalInvestigation=investigation, retrievalCoding=coding)
        included = stack.db(f"""
            SELECT count(*) FROM investigation_turn
            WHERE job_id IN ('{uuid.UUID(investigation)}','{uuid.UUID(coding)}')
              AND prompt_allocation->'decisions'->>'{uuid.UUID(candidate)}'='INCLUDED'
        """)
        require(included == "2" and stack.db("SELECT coalesce(sum(cost_micro),0) FROM investigation_turn") == "0",
                "Expected advisory allocation on both turns and zero reservations")
        retrieved = parse(base + f"/reports/incidents/{second}", token=operator)["historicalKnowledge"]["matches"]
        matched = [row for row in retrieved if row["candidate"] == candidate]
        expected_url = publication["mockPullRequest"] if stack.github_repository else publication
        require(len(matched) == 2 and all(
            row["eligible"] and row["validationRun"] == status["run"]
            and row["candidateDigest"] == status["candidateHash"]
            and row["provenance"]["validation"] == status["report"]
            and row["provenance"]["reviewer"] == "synthetic-demo"
            and row["provenance"]["publicationState"] == "PUBLISHED"
            and row["provenance"]["pullRequest"] == expected_url for row in matched),
            "Retrieved repair lost its exact approval, validation or publication provenance")
        info["retrievalProvenance"] = "PASS"
        parse(stack.url("bank") + "/admin/data", method="PUT", data={"mode": "expanded"}, ca=stack.ca)
        _, unsupported_incident, unsupported_diagnosis = record_failure(stack)
        unsupported = parse(base + f"/investigation/admit/{unsupported_diagnosis}", token=operator, method="POST")["job"]
        require(await api.call("claim") is None, "A mismatched baseline must not produce a dispatchable claim")
        blocked = parse(base + f"/investigation/{unsupported}/status", token=operator)
        require(unsupported_incident not in {incident, second} and blocked["state"] == "BLOCKED"
                and blocked["reason"] == "INVESTIGATION_EVIDENCE_MISSING"
                and stack.db(f"SELECT count(*) FROM investigation_turn WHERE job_id='{uuid.UUID(unsupported)}'") == "0",
                "The mismatched capture pair did not fail closed before reservation")
        info["incompatibleBaseline"] = blocked["reason"]
        require(installed in parse(stack.url("ngwi") + "/api/v1/scripts"), "The repair unexpectedly changed activation")
        info["observability"] = observability_verify.verify_demo(
            stack, incident, run, stack.state / "observability-report.json")
        ports = stack.observability_ports
        jaeger = observability.endpoint(ports, "jaeger")
        prometheus = observability.endpoint(ports, "prometheus")
        observability_verify.wait(lambda: observability_verify.service_spans(jaeger, "offline-demo", "investigation.run"))
        for expression in (
                'repair_validations_total{profile="TRANSACTIONS",state="PASSED"} > 0',
                'repair_model_dispatches_total{agent="investigation"} >= 2',
                'repair_model_dispatches_total{agent="coding"} >= 2',
                'repair_rag_retrieved_matches_total{agent="coding"} > 0'):
            observability_verify.wait(lambda: observability_verify.query(prometheus, expression))
        info["observability"]["transactionMetrics"] = "PASS"
    finally:
        await api.close()
        await embedding.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mock-github", action="store_true", help="Use fake GitHub HTTP in the isolated stack")
    args = parser.parse_args()
    os.environ["INCIDENT_EMBEDDING_DIR"] = str(resolve_embedding_model_dir(
        os.environ.get("INCIDENT_EMBEDDING_DIR") or ROOT / ".local" / "embedding-models" / REVISION))
    project = "ngwi-test-" + secrets.token_hex(5)
    state = ROOT / ".local" / project
    state.mkdir(mode=0o700, parents=True)
    info = {"status": "FAIL", "mode": "offline", "paidLlmCalls": 0, "paidEmbeddingCalls": 0}
    with (state.parent / "dev.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        stack = TransactionsStack(state, project, configuration(False))
        if args.mock_github:
            stack.github_repository = "fixture-owner/fixture-repairs"
        stack.enable_observability = True
        try:
            stack.up()
            require(stack.observability_ports, "C19 stack did not start")
            os.environ.update(observability.environment(stack, "offline-demo"))
            telemetry.configure()
            asyncio.run(verify(stack, info))
            info["status"] = "PASS"
        finally:
            stack.down()
            save(state / "transactions-report.json", info)
            print(f'{info["status"]}. Transaction report: {state / "transactions-report.json"}', flush=True)


if __name__ == "__main__":
    main()
