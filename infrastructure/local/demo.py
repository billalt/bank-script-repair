"""Real local POC workflow. Only model responses and GitHub are simulated by default."""

import argparse
import observability
import asyncio
from contextlib import contextmanager
from datetime import datetime, timezone
from decimal import Decimal
import fcntl
import hashlib
import io
import json
import os
from pathlib import Path
import re
import secrets
import signal
import subprocess
import sys
import tarfile
import tempfile
from time import monotonic
from urllib.error import HTTPError
from urllib.parse import urlencode, urlsplit
import uuid

from artifact import digest, provision_release
from classification_demo import verify_classification
from dev import RELEASE_FAILURE_POLICIES, VALIDATION_BANK_OVERLAYS, ROOT, Stack, DockerNetworkPoolExhausted, http, poll, read, save, wait_for

sys.path[:0] = [str(ROOT / "infrastructure" / part) for part in ("review", "validation")]
sys.path.append(str(ROOT / "ai-platform/tests"))
from investigation_comparison import usage_usd
from publisher import LocalPulls, PublishError, git, publish_one
from review import ApiError, Client
from managed_transport import request as validation_request
from worker import reactor_poms, TREE, expected_snapshot
from managed_worker import validate

from demo_models import CompactRepairFixture, InvestigationFixture
from repair_worker.investigation import InvestigationApi, investigate_once
from repair_worker.knowledge import FakeEmbedding, HISTORICAL_GUIDANCE, LocalEmbedding, ingest
from repair_worker.provider import APPROVED_MODELS, OpenAIProvider, responses_payload


SCRIPT = "bank-scripts/mock-bank-v1"
LOGIN = SCRIPT + "/src/main/java/local/bankscriptrepair/mockbank/v1/MockBankV1Login.java"
SOURCE_INPUTS = ("pom.xml", ".mvn", SCRIPT, "bank-scripts/bank-script-api", "hintsdk")
INVENTORY = (
    LOGIN,
    SCRIPT + "/src/test/java/local/bankscriptrepair/mockbank/v1/MockBankV1LoginIT.java",
    SCRIPT + "/src/main/java/local/bankscriptrepair/mockbank/v1/MockBankV1Script.java",
    "bank-scripts/bank-script-api/src/main/java/local/bankscriptrepair/bankscript/api/BankScriptConfig.java",
)
STAGES = (
    "preflight", "services", "synthetic activation", "original extraction", "layout change", "original failure",
    "runtime evidence and HTML", "Kafka delivery and snapshot storage", "incident diagnosis",
    "investigation agent", "coding agent", "candidate persistence", "C12 validator images",
    "C12 independent validation", "C13 review and patch download", "C13 revalidation",
    "synthetic human approval", "local publication and fake pull request",
    "C15 knowledge ingestion and retrieval", "C16 incident reporting", "C17 dashboard browser",
    "C17 operator script browser", "C17 published report browser", "C17 backend review action verification", "cleanup",
)


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


class Report:
    def __init__(self, path, project, live):
        self.path = path
        self.started = monotonic()
        self.results = {"project": project, "mode": "live-ai" if live else "offline", "stages": []}

    def append(self, name, status, started, info):
        stage = {"name": name, "status": status, "seconds": round(monotonic() - started, 3), **info}
        self.results["stages"].append(stage)
        print(f"{status:7} {name} ({stage['seconds']:.3f}s) " +
              (" ".join(f"{k}={v}" for k, v in info.items() if k != "checks")), flush=True)

    @contextmanager
    def stage(self, name):
        started, info = monotonic(), {}
        print(f"START   {name}", flush=True)
        try:
            yield info
        except (Exception, KeyboardInterrupt) as error:
            # Report our own bounded diagnostics; third-party errors can contain response contents.
            if type(error) is RuntimeError and len(str(error)) <= 300:
                info["reason"] = str(error)
            elif isinstance(error, HTTPError):
                path = re.sub(r"/[0-9a-fA-F-]{36}(?=/|$)", "/{id}", urlsplit(error.url).path)
                info["reason"] = f"HTTP {error.code} {path}"
            else:
                info["reason"] = type(error).__name__
            self.append(name, "FAIL", started, info)
            raise
        else:
            self.append(name, "PASS", started, info)

    def skip(self, name, reason):
        self.append(name, "SKIPPED", monotonic(), {"reason": reason})

    def finish(self):
        recorded = {stage["name"] for stage in self.results["stages"]}
        for name in STAGES:
            if name not in recorded:
                self.skip(name, "An earlier required stage failed")
        self.results["seconds"] = round(monotonic() - self.started, 3)
        stages = self.results["stages"]
        meters = [stage for stage in stages if "modelCalls" in stage]
        self.results.update(modelCalls=sum(stage["modelCalls"] for stage in meters),
                            paidCalls=sum(stage["paidCalls"] for stage in meters),
                            reservedMicrodollars=sum(stage.get("reservedMicrodollars", 0) for stage in meters),
                            usageUsd=str(sum(Decimal(stage["usageUsd"] or 0) for stage in meters)),
                            usageFullyReported=all(stage["usageFullyReported"] for stage in meters))
        failed = any(stage["status"] != "PASS" and not (
            self.results["mode"] == "live-ai" and stage["name"] in
            {"C15 knowledge ingestion and retrieval", "C16 incident reporting"}
            and stage["status"] == "SKIPPED") for stage in stages)
        self.results["status"] = "FAIL" if failed else "PASS"
        save(self.path, self.results)
        print(f"{self.results['status']} in {self.results['seconds']:.3f}s. Report: {self.path}", flush=True)
        return self.results["status"] != "PASS"


class DemoStack(Stack):
    failure_policies = (RELEASE_FAILURE_POLICIES[0],)

    def __init__(self, state, project, config):
        super().__init__(state, project, isolated=True)
        self.classified_smoke = True
        self.run_evidence_smoke = True
        self.configured = config
        self.workflow = {}
        self.release = self.state / "release-evidence"

    def start(self, name, command, environment, inputs, cwd=ROOT):
        if name == "bank":
            environment = {**environment, "MOCK_BANK_DEMO_SELECTOR_LAYOUT": "true"}
        if name == "dashboard":
            environment = {**environment,
                "DASHBOARD_OPERATOR_TOKEN": self.workflow["INCIDENT_INVESTIGATION_OPERATOR_TOKEN"],
                "DASHBOARD_REVIEWER_TOKEN": self.workflow["INCIDENT_REVIEW_REVIEWERS"].split(":", 1)[1],
                "DASHBOARD_EVIDENCE_TOKEN": self.evidence_read_token(),
            }
        super().start(name, command, environment, inputs, cwd)

    def prepare_classified_smoke_release(self):
        pin = self.configured["source"]
        inventory = [{"path": path, "sha256": digest(ROOT / path), "bytes": (ROOT / path).stat().st_size}
                     for path in INVENTORY]
        path = provision_release(self.revision, self.release, self.revision.name, self.failure_policies,
                                 source={"repository": "bank-script-repair", "commit": pin, "files": inventory},
                                 repository=ROOT, retain_source=True)
        self.workflow = {
            "FAILURE_SOURCE_MANIFESTS": str(self.release),
            "INCIDENT_INVESTIGATION_ENABLED": "true",
            "INCIDENT_INVESTIGATION_SYNTHETIC_SCOPE": f"mock-bank:{self.revision.name}",
            "INCIDENT_INVESTIGATION_BLOBS": str(self.release / "blobs"),
            "INCIDENT_INVESTIGATION_WORKER_TOKEN": secrets.token_hex(24),
            "INCIDENT_INVESTIGATION_OPERATOR_TOKEN": secrets.token_hex(24),
            "AI_INVESTIGATION_MODEL": self.configured["investigation_model"],
            "AI_JAVA_REPAIR_MODEL": self.configured["repair_model"],
            "INCIDENT_INVESTIGATION_DAILY_MICRO": str(self.configured["reservation"]),
            "INCIDENT_INVESTIGATION_REQUESTS_PER_MINUTE": "60",
            "INCIDENT_JAVA_REPAIR_ENABLED": "true",
            "INCIDENT_VALIDATION_ENABLED": "true",
            "INCIDENT_VALIDATION_WORKER_TOKEN": secrets.token_hex(24),
            "INCIDENT_REVIEW_ENABLED": "true",
            "INCIDENT_REVIEW_REVIEWERS": "synthetic-demo:" + secrets.token_hex(24),
            "INCIDENT_REVIEW_PUBLISHER_TOKEN": secrets.token_hex(24),
            "INCIDENT_KNOWLEDGE_ENABLED": "true",
            "INCIDENT_KNOWLEDGE_FAKE": "true",
            "INCIDENT_REPORTING_ENABLED": "true",
            "INCIDENT_WORKFLOW_AUTOMATIC": "false",
        }
        return [path]

    def incident_environment(self):
        return {**super().incident_environment(), **self.workflow}

    def db(self, query, database="incidents"):
        user = self.incident_user if database == "incidents" else self.env["SNAPSHOT_DB_USER"]
        output = self.compose("exec", "-T", "postgres", "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
                              "-U", user, "-d", database, input=query.encode(), capture=True)
        return output

    def activate(self):
        scripts = parse(self.url("bcr") + "/api/v1/scripts")
        script, = [value for value in scripts if value["bankId"] == "mock-bank" and value["isDefault"]]
        require(script["artifactDigest"] == self.revision.name, "The installed artifact differs from the pinned build")
        self.activate_synthetic_script(script)
        return script


def parse(url, **options):
    return json.loads(http(url, **options), parse_float=Decimal)


def layout(stack, version=None):
    endpoint = stack.url("bank") + "/admin/layout"
    if version is None:
        return parse(endpoint, ca=stack.ca)["version"]
    response = parse(endpoint, ca=stack.ca, method="PUT", data={"version": version})
    require(response["version"] == version, "Mock Bank did not switch to the requested layout")
    return version


def run_script(stack):
    result = parse(stack.url("bcr") + "/api/v1/runs", data={"bankId": "mock-bank"}, timeout=65)
    result["runId"] = str(uuid.UUID(result["runId"]))
    return result


def lookup_baseline(stack):
    query = urlencode({
        "bankId": "mock-bank", "scriptVersion": "v1", "artifactDigest": stack.revision.name,
        "operation": "LOGIN", "pageRole": "LOGIN_FORM", "before": datetime.now(timezone.utc).isoformat(),
    })
    return parse(stack.url("snapshot") + "/internal/v1/snapshots/baseline?" + query,
                 token=stack.evidence_read_token())


class Meter:
    def __init__(self, provider, report, live, repair=False, require_collector=False):
        self.provider, self.report, self.live = provider, report, live
        self.repair = repair
        self.require_collector = require_collector
        self.report.update(modelCalls=0, paidCalls=0, usageUsd="0" if not live else None,
                           usageFullyReported=True, usageIsEstimate=live)

    @property
    def reasoning_effort(self):
        return getattr(self.provider, "reasoning_effort", None)

    async def complete(self, model, instructions, data, schema, output_cap):
        self.report["modelCalls"] += 1
        try:
            from repair_worker.provider import input_cap
            self.report.setdefault("inputUnitsByTurn", []).append({
                "turn": self.report["modelCalls"],
                "units": input_cap(instructions, data, schema),
                "serializedInputBytes": len(data.encode("ascii")),
            })
        except (AttributeError, TypeError, ValueError):
            self.report.setdefault("inputUnitsByTurn", []).append({
                "turn": self.report["modelCalls"], "units": None,
                "serializedInputBytes": len(data.encode("ascii")),
            })
        if not self.repair and self.require_collector:
            envelope = json.loads(data)
            packet = envelope.get("evidenceOverview", {}).get("collectedEvidence", [])
            sources = [item for item in packet if item.get("kind") == "SOURCE" and item.get("status") == "OK"]
            runtime = next((item.get("runtime", {}) for item in packet if item.get("kind") == "RUNTIME"
                            and item.get("status") == "OK"), {})
            frame_lines = {frame.get("line") for frame in runtime.get("frames", [])
                           if frame.get("site") == "SCRIPT_ENTRY" and type(frame.get("line")) is int}
            entry_sources = [item for item in sources if item.get("role") == "ENTRY"
                             and any(item.get("first", 0) <= line <= item.get("last", -1) for line in frame_lines)]
            selector_sources = [item["evidence"] for item in sources
                                if any("LOGIN_FORM" in line for line in item.get("lines", []))]
            source_file_index = envelope.get("evidenceOverview", {}).get(
                "collectedEvidenceProvenance", {}).get("sourceFiles", {})
            source_ranges = [{"path": source_file_index.get(item.get("file"), {}).get("path"),
                              "first": item.get("first"), "last": item.get("last"),
                              "role": item.get("role"), "lineCount": len(item.get("lines", []))}
                             for item in sources]
            trusted_selector_evidence = [item["evidence"] for item in packet
                                         if item.get("kind") == "SNAPSHOT" and any(
                                             token.get("provenance") == "TRUSTED_LITERAL"
                                             for token in item.get("selectorTokens", []))]
            selector_provenance = [{"evidence": item.get("evidence"), "kind": item.get("kind"),
                                    "status": item.get("status"),
                                    "provenance": sorted({token.get("provenance", "UNKNOWN")
                                                          for token in item.get("selectorTokens", [])
                                                          if isinstance(token, dict)})}
                                   for item in packet if item.get("kind") in {"SNAPSHOT", "BASELINE"}]
            self.report.setdefault("collectorSelectorProvenanceByTurn", []).append({
                "turn": self.report["modelCalls"], "items": selector_provenance})
            if self.report["modelCalls"] == 1:
                provenance = envelope.get("evidenceOverview", {}).get("collectedEvidenceProvenance", {})
                require(packet and sources and provenance.get("sourceRevision")
                        and provenance.get("manifestSha256") and provenance.get("digest"),
                        "The deterministic collector packet was not visible to the first investigation dispatch")
                require(runtime and frame_lines and entry_sources,
                        "The collector context omitted the pinned Java source range covering the runtime entry frame")
            self.report.setdefault("collectorVisibilityByTurn", []).append({
                "turn": self.report["modelCalls"], "items": len(packet),
                "sourceEvidenceIds": [item.get("evidence") for item in sources],
                "selectorSourceEvidence": selector_sources})
            self.report["collectorContext"] = {"items": len(packet), "sourceItems": len(sources),
                                               "sourceEvidenceIds": [item["evidence"] for item in sources],
                                               "sourceRanges": source_ranges,
                                               "selectorSourceEvidence": selector_sources,
                                               "trustedSelectorEvidence": trusted_selector_evidence,
                                               "snapshotEvidenceKinds": [item.get("kind") for item in packet
                                                                          if item.get("kind") in {"SNAPSHOT", "BASELINE"}],
                                               "trustedSelectorTokens": [token.get("token") for item in packet
                                                   if item.get("kind") == "SNAPSHOT" for token in item.get("selectorTokens", [])
                                                   if token.get("provenance") == "TRUSTED_LITERAL"],
                                               "entryFrameEvidence": entry_sources[0]["evidence"],
                                               "entryFrameLines": sorted(frame_lines)}
            require(selector_sources and trusted_selector_evidence,
                    "The collector context omitted source defining a selector supported by trusted snapshot literals")
        if self.live:
            self.report["paidCalls"] += 1
        if "untrustedHistoricalRepairs" in data:
            request = responses_payload(model, instructions, data, schema, output_cap)
            context = json.loads(json.loads(json.dumps(request))["input"])
            matches = context.get("untrustedHistoricalRepairs", [])
            if matches:
                require(HISTORICAL_GUIDANCE in instructions, "Historical guidance is absent from the actual model request")
                require(not request["tools"] and all(item["validation"] == "PASSED" and item["change"] for item in matches),
                        "The serialized request must describe validated historical changes without offering tools")
                current_evidence = current_evidence_ids(context)
                require(all(item["id"] not in current_evidence for item in matches),
                        "A historical identifier appeared in the current citation guide")
                self.report.setdefault("historicalMatches", {item["id"]: item["similarity"] for item in matches})
        try:
            reply = await self.provider.complete(model, instructions, data, schema, output_cap)
        except BaseException:
            if self.live:
                self.report["usageFullyReported"] = False
            raise
        if not self.live:
            try:
                context_value = json.loads(data)
                history = context_value.get("untrustedToolHistory", [])
                history_key = "untrustedEvidence" if self.repair else "untrustedToolHistory"
                history = context_value.get(history_key, history)
                self.report.setdefault("offlineModelContext", []).append([
                    {"tool": item.get("tool"), "status": item.get("status")}
                    for item in history if isinstance(item, dict)])
                decoded = json.loads(reply.text)
                if self.repair and isinstance(decoded.get("result"), dict):
                    result = decoded["result"]
                    self.report.setdefault("offlineCodingDecisions", []).append({
                        "decision": str(result.get("decision", ""))[:48],
                        "editCount": len(result.get("edits", [])) if isinstance(result.get("edits"), list) else 0,
                        "evidenceRequestCount": len(result.get("requests", []))
                        if isinstance(result.get("requests"), list) else 0,
                    })
                else:
                    decision = decoded.get("action", {})
                    tool = decision.get("tool") if isinstance(decision, dict) else None
                    if isinstance(tool, str):
                        arguments = decision.get("arguments", {}) if isinstance(decision, dict) else {}
                        safe_fields = ("file", "first", "last", "lineCount", "evidence", "symbol", "fromFile", "id", "offset")
                        field_name = "offlineCodingDecisions" if self.repair else "offlineInvestigationDecisions"
                        self.report.setdefault(field_name, []).append({
                            "tool": tool[:48], "arguments": {key: arguments[key] for key in safe_fields
                                                               if isinstance(arguments, dict) and key in arguments}})
                if not self.repair:
                    self.report.setdefault("offlineInvestigationContext", []).append([
                        {"tool": item.get("tool"), "status": item.get("status")}
                        for item in history if isinstance(item, dict)])
                if getattr(reply, "diagnostic", None):
                    self.report.setdefault("offlineDiagnostics", []).append(str(reply.diagnostic)[:64])
            except (TypeError, ValueError):
                pass
        if self.live:
            if reply.input_tokens is None or reply.output_tokens is None:
                self.report["usageFullyReported"] = False
            else:
                if model == "gpt-6.2-sol" and reply.cache_write_input_tokens is None:
                    self.report["usageFullyReported"] = False
                price = usage_usd(model, reply.input_tokens, reply.output_tokens, reply.cached_input_tokens or 0,
                                  reply.cache_write_input_tokens or 0)
                self.report["usageUsd"] = str(Decimal(self.report["usageUsd"] or 0) + price)
        return reply


def current_evidence_ids(context):
    """Collect current receipt references without requiring a redundant citation index."""
    identifiers = set()

    def visit(value):
        if isinstance(value, dict):
            for key, child in value.items():
                if key in {"evidence", "evidenceId", "receiptId"}:
                    if isinstance(child, str):
                        identifiers.add(child)
                    elif isinstance(child, list):
                        identifiers.update(item for item in child if isinstance(item, str))
                visit(child)
        elif isinstance(value, list):
            for item in value:
                visit(item)

    for key in ("evidenceOverview", "untrustedToolHistory", "untrustedEvidence", "evidence", "sourceRanges"):
        visit(context.get(key))
    return identifiers


async def agent(stack, repair, job, details, live, embedding=None):
    provider = OpenAIProvider(reasoning_effort="low") if live else (
        CompactRepairFixture() if repair else InvestigationFixture())
    api = InvestigationApi(stack.url("incident"), stack.workflow["INCIDENT_INVESTIGATION_WORKER_TOKEN"],
                           repair=repair)
    try:
        result = await asyncio.wait_for(investigate_once(api, Meter(provider, details, live, repair,
                                                                      require_collector=not repair), repair=repair,
                                                         embedding=embedding), 530)
        require(result is not None and result["claim"]["job"] == job, "The worker did not claim the expected demo job")
        if result.get("knowledgeDiagnostic"):
            details["knowledgeDiagnostic"] = result["knowledgeDiagnostic"]
        if embedding is not None:
            details["retrievedKnowledgeCount"] = result["retrievedKnowledgeCount"]
    finally:
        await api.close()
        if live:
            await provider.close()


def agent_stage(stack, repair, job, details, live, embedding=None):
    try:
        asyncio.run(agent(stack, repair, job, details, live, embedding))
    finally:
        query = f"""SELECT coalesce(sum(cost_micro),0),
            coalesce(string_agg(concat_ws(':', action->>'tool', receipt->>'status'), ',' ORDER BY step)
              FILTER (WHERE action IS NOT NULL),''),
            coalesce(string_agg(diagnostic, ',' ORDER BY step),'')
            FROM investigation_turn WHERE job_id='{uuid.UUID(job)}'"""
        reserved, tools, diagnostics = stack.db(query).split("|")
        details.update(reservedMicrodollars=int(reserved), tools=tools.split(",") if tools else [],
                       diagnostics=diagnostics.split(",") if diagnostics else [])
        if not repair:
            packet = stack.db("SELECT packet->>'status',packet->>'digest',packet_sha256,"
                              "jsonb_array_length(packet->'items') FROM investigation_collected_evidence "
                              f"WHERE job_id='{uuid.UUID(job)}'")
            status, digest, stored_digest, count = packet.split("|")
            require(status in {"READY", "PARTIAL"} and digest == stored_digest and int(count) > 0,
                    "The durable investigation evidence packet is missing or failed its digest check")
            details["collectedEvidencePersistence"] = {"status": status, "items": int(count), "digestVerified": True}


def validation_images(stack):
    # The Java runner uses the verified base image built by the existing local stack.
    build = read(stack.cache_path)
    key = build["groups"]["worker-context"]["output"][:24]
    base = f"bcr-local-worker-base:{stack.project}-{key}"
    bank_tag = "c12-demo-bank:local"
    java_tag = "c12-demo-java:local"
    revision = stack.configured["source"]
    bank = git(ROOT, "archive", revision, "--", "mock-bank/app", "mock-bank/pyproject.toml", "mock-bank/uv.lock")
    # Only pass declared build inputs to Docker. Local environments and reports stay on the host.
    with tempfile.TemporaryDirectory(prefix="demo-bank-image-", dir=stack.state) as folder:
        context = Path(folder)
        with tarfile.open(fileobj=io.BytesIO(bank)) as archive:
            archive.extractall(context, filter="data")
        for file in VALIDATION_BANK_OVERLAYS:
            target = context / file
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes((ROOT / file).read_bytes())
        stack.docker("build", "-f", ROOT / "infrastructure/validation/MockBank.Dockerfile",
                     "-t", bank_tag, context, timeout=300)
    java = git(ROOT, "archive", revision, "--", *reactor_poms(ROOT, revision), *TREE, "infrastructure/validation/Java.Dockerfile")
    stack.docker("build", "-f", "infrastructure/validation/Java.Dockerfile", "--build-arg", f"WORKER_IMAGE={base}",
                 "-t", java_tag, "-", input=java, timeout=400)
    return bank_tag, java_tag


def validate_job(stack, job, images, details):
    from types import SimpleNamespace

    port = stack.ports["incident"]
    token = stack.workflow["INCIDENT_VALIDATION_WORKER_TOKEN"]
    claim = validation_request(port, token, "claim")
    require(claim is not None and claim["candidate"]["job"] == job, "C12 did not claim the expected demo candidate")
    key = claim["key"]
    options = SimpleNamespace(repo=ROOT, manifests=stack.release, repository="bank-script-repair",
                              bank_image=images[0], java_image=images[1], seconds=240)
    from repair_worker import telemetry
    with telemetry.span("validation.run", link=telemetry.anchor("candidate", job), entity=job) as event:
        result = validate(claim["candidate"], claim["profile"], options, progress=lambda stage: validation_request(
            port, token, job + "/progress", {"key": key, "stage": stage}))
        state = validation_request(port, token, job + "/finish", {"key": key, "report": result})
        event.operational_id = state.get("operationalId")
        event.outcome = "ok" if state["state"] == "PASSED" else "failed"
    details.update(candidate=job, validation=state["run"], result=result["code"], checks=result["passed"])
    require(state["approvalEligible"], f"C12 rejected the patch at {result['stage']} with {result['code']}")
    return state


def workflow(stack, report, live, cleanup):
    with report.stage("services"):
        cleanup["started"] = True
        try:
            stack.up()
        except DockerNetworkPoolExhausted:
            if not stack.reclaim_test_networks():
                raise
            stack.up()
        if stack.enable_observability:
            require(stack.observability_ports is not None, "C19 observability did not start")
            from repair_worker import telemetry
            os.environ.update(observability.environment(stack, "offline-demo"))
            telemetry.configure()
    with report.stage("synthetic activation") as info:
        cleanup["layout"] = layout(stack)
        layout(stack, "v1")
        installed = stack.activate()
        info["artifact"] = installed["artifactDigest"]
    with report.stage("original extraction") as info:
        result, baseline = None, None
        available = set()
        for _ in range(3):
            result = run_script(stack)
            require(result["status"] == "SUCCESS" and result["snapshot"] == expected_snapshot(),
                    "The original script did not return the complete expected Mock Bank records")
            available.add(result["runId"])
            baseline = poll(lambda: lookup_baseline(stack), 8)
            if baseline and baseline["run"]["runId"] in available:
                break
        require(baseline is not None and baseline["run"]["runId"] in available, "Missing fresh baseline HTML")
        info.update(run=baseline["run"]["runId"], accounts=len(result["snapshot"]["accounts"]),
                    transactions=sum(len(account["transactions"]) for account in result["snapshot"]["accounts"]))
    with report.stage("layout change") as info:
        info["layout"] = layout(stack, "v2")
    with report.stage("original failure") as info:
        result = run_script(stack)
        failure = result.get("scriptFailure") or {}
        require(result["status"] == "SCRIPT_FAILURE" and failure.get("operation") == "LOGIN"
                and failure.get("failureReason") == "SELECTOR_MISMATCH", "The expected login selector failure did not reproduce")
        run = result["runId"]
        info.update(run=run, operation="LOGIN", reason="SELECTOR_MISMATCH")
    with report.stage("runtime evidence and HTML") as info:
        view = stack.verify_run_evidence(run, "SCRIPT_FAILURE", True)
        endpoint = stack.url("snapshot") + f"/internal/v1/snapshots/{run}"
        token = stack.evidence_read_token()
        for reference in view["references"]:
            if reference["availability"] != "METADATA_MATCHED":
                continue
            number = reference["observation"]["observationNo"]
            raw = http(f"{endpoint}/{number}/html", token=token)
            if b'<form id="sign-in-form"' in raw:
                require(not any(secret in raw for secret in (b"demo_user", b"demo_password")),
                        "The evidence contained a synthetic credential")
                break
        else:
            raise RuntimeError("No persisted run capture contained the expected form")
        info.update(run=run, observation=number, events=len(view["timeline"]), bytes=len(raw))
    with report.stage("Kafka delivery and snapshot storage") as info:
        query = f"""SELECT count(*) FROM snapshot_outbox WHERE
            (run_id='{run}' OR evidence_run_id='{run}') AND sent_at IS NOT NULL
            AND topic IN ('ngwi.snapshot.failure-stored.v3','ngwi.run-evidence.stored.v1')"""
        wait_for("snapshot outbox Kafka acknowledgements", lambda: int(stack.db(query, "snapshots")) >= 2, 45)
        info.update(run=run, acknowledgedEvents=int(stack.db(query, "snapshots")))
    with report.stage("incident diagnosis") as info:
        query = f"""SELECT i.incident_id,j.job_id FROM incident i JOIN diagnosis_job j USING(incident_id)
            WHERE i.anchor_run_id='{run}' AND j.state='COMPLETED' AND j.notified_at IS NOT NULL"""
        row = wait_for("persisted and notified incident diagnosis", lambda: stack.db(query), 55)
        incident, diagnosis = [str(uuid.UUID(value)) for value in row.split("|")]
        info.update(incident=incident, diagnosis=diagnosis)
    base_url = stack.url("incident") + "/internal/v1/investigation/"
    operator = stack.workflow["INCIDENT_INVESTIGATION_OPERATOR_TOKEN"]
    if not live:
        with report.stage("C21 negative scenarios") as info:
            info.update(verify_classification(stack, incident, diagnosis, operator, parse, require))
    with report.stage("investigation agent") as info:
        job = parse(base_url + "admit/" + diagnosis, token=operator, method="POST")["job"]
        info["investigation"] = job
        agent_stage(stack, False, job, info, live)
        findings = parse(base_url + job + "/status", token=operator)
        require(findings["state"] == "COMPLETED" and findings["result"]["disposition"] == "FINDINGS",
                "Investigation did not produce accepted findings")
    with report.stage("coding agent") as info:
        candidate = parse(base_url + "java-repair/admit/" + job, token=operator, method="POST")["job"]
        info["candidate"] = candidate
        agent_stage(stack, True, candidate, info, live)
        package = stack.db("SELECT package_id,package_digest,manifest->>'readinessStatus',"
                           "jsonb_array_length(manifest->'additionalEvidence'),"
                           "manifest->'behavioralScope' IS NOT NULL AND manifest->'behavioralScope' <> 'null'::jsonb,"
                           "jsonb_array_length(manifest->'editScope') FROM coding_task_package "
                           f"WHERE coding_job='{uuid.UUID(candidate)}'")
        package_id, package_digest, readiness, reads, scoped, core_roles = package.split("|")
        require(readiness == "READY" and int(reads) > 0, "Coding did not use a ready enriched task package")
        require(scoped == "t" and int(core_roles) == 1,
                "Coding did not pin a single application method and the selector-only behavioral scope")
        info.update(package=package_id, packageDigest=package_digest, preparedSourceReads=int(reads), editableMethods=int(core_roles))
        if not live:
            require(info["modelCalls"] == 1 and info["diagnostics"] == [] and info["tools"] == ["SUBMIT_PATCH:OK"],
                    "The prepared coding task did not produce an immediate patch")
        coding_status = parse(base_url + candidate + "/status", token=operator)
        info.update(jobState=coding_status["state"], jobReason=coding_status.get("reason"),
                    lastDiagnostic=coding_status.get("diagnostic"))
        require(coding_status["state"] == "COMPLETED",
                f"Coding job ended {coding_status['state']} reason={coding_status.get('reason')} "
                f"diagnostic={coding_status.get('diagnostic')}")
    with report.stage("candidate persistence") as info:
        patch = parse(base_url + "java-repair/" + candidate + "/candidate", token=operator)
        require(patch["job"] == candidate and patch["incident"] == incident and
                patch["source"]["commit"] == stack.configured["source"] and patch["files"],
                "The persisted candidate did not match this demo incident and pinned source")
        info.update(candidate=candidate, files=len(patch["files"]), patchSha256=patch["diffSha256"])
    with report.stage("C12 validator images"):
        images = validation_images(stack)
    with report.stage("C12 independent validation") as info:
        parse(stack.url("incident") + f"/internal/v1/validation/{candidate}/submit",
              token=operator, method="POST", data={"profile": "SELECTOR"})
        original_validation = validate_job(stack, candidate, images, info)
    reviewer = Client(stack.ports["incident"], stack.workflow["INCIDENT_REVIEW_REVIEWERS"].split(":", 1)[1])
    with report.stage("C13 review and patch download") as info:
        eligible = reviewer.call()
        detail = reviewer.call(candidate)
        downloaded = reviewer.call(candidate + "/patch", binary=True)
        require(any(entry["job"] == candidate for entry in eligible) and downloaded == patch["diff"].encode()
                and detail["incident"]["id"] == incident and detail["investigationEvidence"]
                and detail["findings"]["disposition"] == "FINDINGS"
                and detail["validation"] == original_validation,
                "Review did not expose the exact eligible candidate, evidence and report")
        info.update(candidate=candidate, bytes=len(downloaded), validation=original_validation["run"])
    with report.stage("C13 revalidation") as info:
        binding = {"run": original_validation["run"], "candidateHash": detail["candidateHash"]}
        request = str(uuid.uuid4())
        pending = reviewer.call(candidate + "/revalidate", method="POST", data={**binding, "request": request})
        duplicate = reviewer.call(candidate + "/revalidate", method="POST", data={**binding, "request": request})
        require(pending["state"] == "QUEUED" and duplicate["run"] == request,
                "Revalidation was not queued idempotently for its original request identifier")
        latest = validate_job(stack, candidate, images, info)
        detail = reviewer.call(candidate)
        require(latest["run"] == request and detail["previousValidations"][0]["run"] == original_validation["run"]
                and detail["candidate"]["diffSha256"] == patch["diffSha256"],
                "Revalidation did not preserve the prior report and exact patch")
    with report.stage("synthetic human approval") as info:
        require(stack.isolated and stack.project.startswith("bcr-test-") and detail["incident"]["id"] == incident,
                "Automatic demo approval is restricted to its own isolated incident")
        approval = reviewer.call(candidate + "/decision", method="POST", data={
            "candidateHash": detail["candidateHash"], "run": latest["run"], "decision": "APPROVE",
            "comment": "Synthetic demo approval after independent validation",
        })
        require(approval["reviewer"] == "synthetic-demo" and approval["publicationState"] == "QUEUED",
                "Approval did not bind the synthetic reviewer and validated patch")
        info.update(incident=incident, candidate=candidate, validation=latest["run"], reviewer=approval["reviewer"])
    with report.stage("local publication and fake pull request") as info:
        with tempfile.TemporaryDirectory(prefix="demo-publication-", dir=stack.state) as folder:
            root = Path(folder)
            remote = root / "remote.git"
            git(root, "clone", "--bare", "--no-local", "--", str(ROOT), str(remote))
            publisher = Client(stack.ports["incident"], stack.workflow["INCIDENT_REVIEW_PUBLISHER_TOKEN"])
            class FailFirstPull(LocalPulls):
                failed = False
                def open(self, branch, commit, marker, title, body):
                    if not self.failed:
                        self.failed = True
                        raise PublishError("GITHUB_FAILED")
                    return super().open(branch, commit, marker, title, body)
            pulls = FailFirstPull(root / "pulls.json")
            publishing = {"repo": ROOT, "manifests": stack.release, "repository": "bank-script-repair",
                          "remote": str(remote), "pulls": pulls}
            if not live:
                class UnavailableVerification(Client):
                    def call(self, path="", **options):
                        if path.endswith("/verify"):
                            raise ApiError(503)
                        return super().call(path, **options)

                unavailable = UnavailableVerification(stack.ports["incident"],
                                                      stack.workflow["INCIDENT_REVIEW_PUBLISHER_TOKEN"])
                try:
                    publish_one(unavailable, publishing)
                except ApiError as error:
                    require(error.status == 503, "Unexpected publisher API failure")
                else:
                    raise RuntimeError("Publisher did not defer an unavailable approval check")
                require(stack.db(f"SELECT publication_state FROM patch_review WHERE job_id='{uuid.UUID(candidate)}'")
                        == "RUNNING" and not git(remote, "for-each-ref", "refs/heads/repair"),
                        "Transient verification created a repair ref or consumed the approval")
                stack.db(f"UPDATE patch_review SET publication_until=clock_timestamp()-interval '1 second' "
                         f"WHERE job_id='{uuid.UUID(candidate)}' AND publication_state='RUNNING'")
                info["verificationOutage"] = "reclaimed after lease expiry"
            failed_publication = publish_one(publisher, publishing)
            require(failed_publication is not None and failed_publication["publicationState"] == "FAILED",
                    "The controlled fake publication failure was not persisted")
            run_dashboard_browser(stack, "publication-retry", candidate, incident, detail["candidateHash"])
            published = publish_one(publisher, publishing)
            require(published is not None and published["publicationState"] == "PUBLISHED",
                    "The retried local Git publication did not complete")
            commit, branch = published["commit"], published["branch"]
            require(git(remote, "rev-parse", branch).decode().strip() == commit
                    and git(remote, "rev-parse", commit + "^").decode().strip() == stack.configured["source"]
                    and git(remote, "rev-parse", "main").decode().strip() == stack.configured["source"]
                    and len(read(root / "pulls.json")) == 1 and published["prUrl"].startswith("https://example.invalid/"),
                    "The local repair ref, commit parent, main or simulated pull request did not match")
            published_files = git(remote, "diff", "--name-only", commit + "^", commit).decode().splitlines()
            require(set(published_files) == {file["path"] for file in patch["files"]} and all(
                hashlib.sha256(git(remote, "show", f"{commit}:{file['path']}")).hexdigest() == file["candidateSha256"]
                for file in patch["files"]), "The published commit did not contain the exact approved files")
            require(installed in parse(stack.url("bcr") + "/api/v1/scripts"),
                    "The active script changed unexpectedly")
            require(git(ROOT, "rev-parse", "main").decode().strip() == stack.configured["source"]
                    and not git(ROOT, "status", "--porcelain", "--untracked-files=all", "--", *SOURCE_INPUTS),
                    "The source checkout or local main changed during the demonstration")
            info.update(branch=branch, commit=commit, pullRequest=published["prUrl"], candidate=candidate)
    if live:
        report.skip("C15 knowledge ingestion and retrieval", "C15 runs in the offline demo and local model smoke modes")
        report.skip("C16 incident reporting", "The full report gate is exercised by the default offline demo")
    else:
        with report.stage("C15 knowledge ingestion and retrieval") as info:
            c15 = asyncio.run(knowledge_demo(stack, base_url, operator, incident, candidate, info))
        with report.stage("C16 incident reporting") as info:
            c16_reporting_demo(stack, base_url, operator, images, c15, info, report)


async def knowledge_demo(stack, base_url, operator, incident, candidate, info):
    embedding = LocalEmbedding() if stack.configured.get("local_knowledge") else FakeEmbedding()
    api = InvestigationApi(stack.url("incident"), stack.workflow["INCIDENT_INVESTIGATION_WORKER_TOKEN"])
    try:
        require(await ingest(api, embedding) == 1 and await ingest(api, embedding) == 0,
                "Historical ingestion did not reconcile exactly one approved repair")
        require(stack.db("SELECT extversion FROM pg_extension WHERE extname='vector'") == "0.8.2",
                "The managed PostgreSQL did not load the pinned pgvector extension")
        data_url = stack.url("bank") + "/admin/data"
        parse(data_url, method="PUT", data={"mode": "evidence-intermediate"}, ca=stack.ca)
        try:
            failure = run_script(stack)
            require(failure["status"] == "SCRIPT_FAILURE" and
                    failure["scriptFailure"]["failureReason"] == "SELECTOR_MISMATCH",
                    "The second run did not reproduce the separate synthetic failure")
        finally:
            parse(data_url, method="PUT", data={"mode": "default"}, ca=stack.ca)
        row = wait_for("a distinct incident for knowledge retrieval", lambda: stack.db(f"""
            SELECT i.incident_id,j.job_id FROM incident i JOIN diagnosis_job j USING(incident_id)
            WHERE i.anchor_run_id='{uuid.UUID(failure['runId'])}' AND i.incident_id<>'{uuid.UUID(incident)}'
              AND j.state='COMPLETED' AND j.notified_at IS NOT NULL
            """), 45)
        second, diagnosis = row.split("|")
        investigation = parse(base_url + "admit/" + diagnosis, token=operator, method="POST")["job"]
        investigated, repaired = {}, {}
        await agent(stack, False, investigation, investigated, False, embedding)
        findings = parse(base_url + investigation + "/status", token=operator)
        require(findings["state"] == "COMPLETED" and findings["result"]["disposition"] == "FINDINGS",
                "The second investigation did not submit evidence-grounded findings")
        repair = parse(base_url + "java-repair/admit/" + investigation, token=operator, method="POST")["job"]
        await agent(stack, True, repair, repaired, False, embedding)
        repair_status = parse(base_url + repair + "/status", token=operator)
        info.update(repairState=repair_status["state"], repairReason=repair_status.get("reason"),
                    repairDiagnostic=repair_status.get("diagnostic"),
                    repairModelCalls=repaired.get("modelCalls"), repairTools=repaired.get("tools"),
                    repairDiagnostics=repaired.get("diagnostics"))
        require(repair_status["state"] == "COMPLETED",
                f"Historical repair job ended {repair_status['state']} reason={repair_status.get('reason')} "
                f"diagnostic={repair_status.get('diagnostic')}")
        patch = parse(base_url + "java-repair/" + repair + "/candidate", token=operator)
        require(patch["incident"] == second and patch["evidence"] and candidate not in patch["evidence"],
                "The second patch did not cite only current incident evidence")
        info.update(investigationKnowledgeDiagnostic=investigated.get("knowledgeDiagnostic"),
                    repairKnowledgeDiagnostic=repaired.get("knowledgeDiagnostic"),
                    investigationMatches=investigated.get("historicalMatches", {}),
                    repairMatches=repaired.get("historicalMatches", {}),
                    retrievedCounts=[investigated["retrievedKnowledgeCount"], repaired["retrievedKnowledgeCount"]],
                    modelCalls=investigated["modelCalls"] + repaired["modelCalls"], paidCalls=0, usageUsd="0",
                    usageFullyReported=True)
        info["reservedMicrodollars"] = int(stack.db("SELECT coalesce(sum(cost_micro),0) FROM investigation_turn "
            f"WHERE job_id IN ('{uuid.UUID(investigation)}','{uuid.UUID(repair)}')"))
        require(candidate in investigated.get("historicalMatches", {}) and
                candidate in repaired.get("historicalMatches", {}),
                "Both actual model requests must include the eligible prior repair")
        info.update(model=embedding.model, revision=embedding.revision,
                    historicalCandidate=candidate, incident=second, investigation=investigation, candidate=repair,
                    investigationSimilarity=investigated["historicalMatches"][candidate],
                    repairSimilarity=repaired["historicalMatches"][candidate])
        if isinstance(embedding, LocalEmbedding):
            info.update(embeddingColdSeconds=round(embedding.cold_seconds, 3),
                        embeddingPeakRssMiB=round(embedding.peak_rss_bytes / 2**20, 1))
        return {"incident": second, "investigation": investigation, "candidate": repair,
                "historicalCandidate": candidate, "evidence": patch["evidence"]}
    finally:
        await api.close()
        if isinstance(embedding, LocalEmbedding):
            await embedding.close()


def c16_reporting_demo(stack, investigation_base, operator, images, c15, info, report):
    incident, candidate = c15["incident"], c15["candidate"]
    submit = stack.url("incident") + f"/internal/v1/validation/{candidate}/submit"
    parse(submit, token=operator, method="POST", data={"profile": "SELECTOR"})
    with tempfile.TemporaryDirectory(prefix="c16-second-validation-", dir=stack.state) as folder:
        initial = validate_job(stack, candidate, images, {})
        reviewer_token = stack.workflow["INCIDENT_REVIEW_REVIEWERS"].split(":",1)[1]
        reviewer = Client(stack.ports["incident"], reviewer_token)
        detail = reviewer.call(candidate)
        request = str(uuid.uuid4())
        queued = reviewer.call(candidate + "/revalidate", method="POST", data={
            "request": request, "run": initial["run"], "candidateHash": detail["candidateHash"]})
        require(queued["state"] == "QUEUED", "C16 report candidate revalidation was not queued")
        latest = validate_job(stack, candidate, images, {})
        detail = reviewer.call(candidate)
        require(latest["run"] == request and detail["previousValidations"] and
                detail["previousValidations"][-1]["run"] == initial["run"],
                "C16 report candidate did not retain its initial validation history")
        with report.stage("C17 operator script browser") as execution:
            # The dashboard execution check exercises the registered original script's
            # successful path. Restore the failure layout immediately afterward so the
            # remaining report continues to describe the captured incident accurately.
            layout(stack, "v1")
            try:
                run_dashboard_browser(stack, "operator-run", candidate, incident, detail["candidateHash"])
            finally:
                layout(stack, "v2")
            execution.update(incident=incident, candidate=candidate, result="SUCCESS",
                             accounts=2, transactions=10, testedLayout="v1",
                             incidentLayoutRestored="v2", originalScriptPreserved=True)
        with report.stage("C17 dashboard browser") as browser:
            run_dashboard_browser(stack, "review", candidate, incident, detail["candidateHash"])
            approval = reviewer.call(candidate)
            require(approval["review"] and approval["review"]["decision"] == "APPROVE"
                    and approval["review"]["run"] == latest["run"],
                    "Dashboard approval was not persisted against the validated candidate")
            browser.update(candidate=candidate, candidateHash=detail["candidateHash"],
                           approvedRun=approval["review"]["run"], patchDownload="passed",
                           screenshot=str(stack.state/"dashboard"/"review-candidate.png"))
        require(approval["review"]["reviewer"] == "synthetic-demo" and approval["review"]["publicationState"] == "QUEUED",
                "C16 synthetic approval did not bind the candidate validation")
        with tempfile.TemporaryDirectory(prefix="c16-publication-", dir=stack.state) as folder:
            root=Path(folder); remote=root/"remote.git"
            git(root,"clone","--bare","--no-local","--",str(ROOT),str(remote))
            publisher=Client(stack.ports["incident"],stack.workflow["INCIDENT_REVIEW_PUBLISHER_TOKEN"])
            published=publish_one(publisher,{"repo":ROOT,"manifests":stack.release,"repository":"bank-script-repair",
                                             "remote":str(remote),"pulls":LocalPulls(root/"pulls.json")})
            require(published is not None and published["publicationState"]=="PUBLISHED",
                    "C16 candidate simulated publication failed")

    report_base=stack.url("incident")+"/internal/v1/reports"
    report_data=parse(report_base+"/incidents/"+incident,token=operator)
    summaries=parse(report_base+"/incidents?bank=mock-bank&status=NEEDS_REVIEW&limit=10",token=operator)
    timeline=parse(report_base+"/incidents/"+incident+"/timeline",token=operator)
    usage=parse(report_base+"/usage?bank=mock-bank",token=operator)
    markdown=http(report_base+"/incidents/"+incident+"/markdown",token=operator).decode("utf-8")
    incident_data=report_data["incident"]
    require(incident_data["id"]==incident and incident_data["evidence"],
            "C16 report omitted persisted incident or failure evidence")
    require(incident_data["failureOutcome"]=="FAILURE" and incident_data["failureOperation"],
            "C16 report omitted the persisted failed operation: " + str(incident_data["failureObservation"]))
    findings=report_data["diagnosis"]["investigations"]
    root=next((job for job in findings if job.get("findings")),None)
    require(root and root["findings"]["facts"] and root["findings"]["hypotheses"],
            "C16 report omitted persisted investigation findings")
    citation_ids={ref for fact in root["findings"]["facts"] for ref in fact["evidence"]}
    require(citation_ids,"C16 findings did not preserve their current evidence references")
    history=report_data["historicalKnowledge"]["matches"]
    require(any(match["candidate"]==c15["historicalCandidate"] and match["eligible"] for match in history),
            "C16 report omitted the eligible historical retrieval")
    prompts=report_data["historicalKnowledge"]["prompts"]
    for job in (c15["investigation"], c15["candidate"]):
        turns=[item["allocation"] for item in prompts if item["job"] == job]
        require(any(allocation and allocation["decisions"].get(c15["historicalCandidate"])=="INCLUDED"
                    and allocation["currentOnlyUnits"] < allocation["inputUnits"] <= allocation["targetUnits"]
                    for allocation in turns), "C16 report omitted persisted per-turn prompt inclusion or measurements")
    candidate_record=next((item for item in report_data["candidates"] if item["job"]==c15["candidate"]),None)
    require(candidate_record and candidate_record["changedFiles"] and candidate_record["candidateDigest"],
            "C16 report omitted the persisted Java candidate")
    checks=[item for item in report_data["validations"] if item["candidate"]==c15["candidate"]]
    require(len(checks)>=2 and all(item["status"]=="PASSED" for item in checks),
            "C16 report omitted successful validation and revalidation results")
    coding = next(job for job in findings if job["job"] == c15["candidate"])
    references = {
        "INC": incident_data["operationalId"], "INV": root["operationalId"],
        "COD": coding["operationalId"], "PKG": coding["packageOperationalId"],
        "REP": candidate_record["operationalId"], "VAL": checks[0]["operationalId"],
        "RUN": incident_data["failureObservation"]["runOperationalId"],
    }
    for prefix, reference in references.items():
        require(re.fullmatch(prefix + r"[0-9]{9,19}", reference), "Missing operational identifier: " + prefix)
        matches = parse(report_base + "/incidents?q=" + reference, token=operator)
        require(any(item["incident"] == incident for item in matches["items"]), "Operational search missed " + reference)
    require(len({check["operationalId"] for check in checks}) == len(checks),
            "Revalidation reused a validation identifier")
    require(parse(report_base + "/incidents/" + references["INC"], token=operator)["incident"]["id"] == incident,
            "Incident identifier did not resolve to the original UUID")
    review=next((item for item in report_data["reviews"] if item["candidate"]==c15["candidate"]),None)
    require(review and review["decision"]=="APPROVE" and review["publicationStatus"]=="PUBLISHED"
            and review["publicationProvenance"]=="SIMULATED" and review["commit"]==published["commit"],
            "C16 report omitted synthetic approval or simulated publication details")
    ai=report_data["aiUsage"]
    require(ai["dispatches"]>0 and ai["reservedMicrodollars"]==0 and ai["providerProvenance"]=="NOT_RECORDED"
            and ai["estimatedInferenceCostUsd"] is None and ai["actualApiChargesUsd"] is None,
            "C16 report misrepresented zero-cost fixture usage or provider charges")
    require(timeline["events"] and summaries["items"] and "# Incident report" in markdown
            and "Actual API charges: unavailable" in markdown,
            "C16 JSON, timeline, summary or Markdown export was incomplete")
    require("Authorization" not in json.dumps(report_data, default=str) and "rawHtml" not in json.dumps(report_data, default=str),
            "C16 report exposed a secret or raw HTML field")
    (stack.state/"incident-report.json").write_text(json.dumps(report_data,indent=2,sort_keys=True,default=str)+"\n")
    (stack.state/"incident-report.md").write_text(markdown)
    info.update(incident=incident,candidate=c15["candidate"],validation=latest["run"],
                priorValidation=initial["run"],reviewer=review["reviewer"],publication=review["publicationStatus"],
                publicationProvenance=review["publicationProvenance"],commit=review["commit"],
                historicalCandidate=c15["historicalCandidate"],historicalMatches=len(history),
                modelDispatches=ai["dispatches"],reservedMicrodollars=ai["reservedMicrodollars"],
                actualApiChargesUsd=ai["actualApiChargesUsd"],summaryCount=summaries["total"],
                timelineEvents=len(timeline["events"]),markdownBytes=len(markdown.encode()),
                jsonReport=str(stack.state/"incident-report.json"),markdownReport=str(stack.state/"incident-report.md"))
    with report.stage("C17 published report browser") as browser:
        run_dashboard_browser(stack, "published", candidate, incident, detail["candidateHash"])
        browser.update(incident=incident, publication="PUBLISHED_SIMULATED", markdownDownload="passed",
                       screenshot=str(stack.state/"dashboard"/"published-incident.png"))
    with report.stage("C17 backend review action verification") as info:
        reviewer = Client(stack.ports["incident"], stack.workflow["INCIDENT_REVIEW_REVIEWERS"].split(":", 1)[1])
        current = reviewer.call(candidate)
        file = current["candidate"]["files"][0]
        path = file["path"]
        original = reviewer.call(candidate + "/source?path=" + urlencode({"path": path})[5:], binary=True).decode()
        revised_source = original.rstrip() + "\n// Synthetic reviewer-only revision exercise.\n"
        old_lines, new_lines = original.splitlines(), revised_source.splitlines()
        patch = (f"--- a/{path}\n+++ b/{path}\n@@ -1,{len(old_lines)} +1,{len(new_lines)} @@\n" +
                 "".join("-" + line + "\n" for line in old_lines) +
                 "".join("+" + line + "\n" for line in new_lines))
        revision_id = str(uuid.uuid4())
        revision = reviewer.call(candidate + "/revision", method="POST", data={
            "request": revision_id, "candidateHash": current["candidateHash"],
            "summary": "Synthetic manual revision for dashboard review verification",
            "files": [{"path": path, "originalSha256": file["originalSha256"],
                       "candidateSha256": hashlib.sha256(revised_source.encode()).hexdigest()}], "diff": patch})
        require(revision["job"] == revision_id and revision["state"] == "QUEUED",
                "Manual patch revision was not persisted as a fresh validation candidate")
        port, token = stack.ports["incident"], stack.workflow["INCIDENT_VALIDATION_WORKER_TOKEN"]
        claim = validation_request(port, token, "claim")
        require(claim is not None and claim["candidate"]["job"] == revision_id,
                "C12 did not claim the manually revised candidate")
        key = claim["key"]
        options = type("ValidationOptions", (), {"repo": ROOT, "manifests": stack.release,
            "repository": "bank-script-repair", "bank_image": images[0], "java_image": images[1], "seconds": 240})()
        validation_report = validate(claim["candidate"], claim["profile"], options,
            progress=lambda stage: validation_request(port, token, revision_id + "/progress",
                                                        {"key": key, "stage": stage}))
        revision_status = validation_request(port, token, revision_id + "/finish",
                                               {"key": key, "report": validation_report})
        require(not revision_status["approvalEligible"],
                "The unchanged original behavior unexpectedly passed the target failure oracle")
        rejected = reviewer.call(revision_id + "/decision", method="POST", data={
            "decision": "REJECT", "candidateHash": revision_status["candidateHash"],
            "run": revision_status["run"], "comment": "Synthetic revision fails the independent behavior check"})
        require(rejected["decision"] == "REJECT", "Backend did not persist the explicit rejection")
        stale = {"decision": "APPROVE", "candidateHash": "0" * 64,
                 "run": current["validation"]["run"], "comment": "Stale digest probe"}
        try:
            reviewer.call(candidate + "/decision", method="POST", data=stale)
            raise RuntimeError("A stale candidate digest unexpectedly changed the approval")
        except Exception as error:
            from review import ApiError
            require(isinstance(error, ApiError) and error.status == 409,
                    "Stale approval was not rejected with HTTP 409")
        info.update(manualRevision=revision_id, validation=revision_status["state"],
                    rejection=rejected["decision"], staleApproval="HTTP 409", publicationRetry="passed")
        if stack.enable_observability:
            from observability_verify import verify_demo
            evidence = verify_demo(stack, incident, incident_data["failureObservation"]["run"],
                                   stack.state / "observability-report.json")
            info.update(observability=evidence)


def run_dashboard_browser(stack, phase, candidate, incident, candidate_hash):
    env = dict(os.environ, C17_PHASE=phase, C17_BASE_URL=stack.url("dashboard"),
               C17_REVIEWER_PASSWORD=stack.settings["DASHBOARD_REVIEWER_PASSWORD"],
               C17_OPERATOR_PASSWORD=stack.settings["DASHBOARD_OPERATOR_PASSWORD"],
               C17_CANDIDATE=candidate, C17_CANDIDATE_HASH=candidate_hash,
               C17_INCIDENT=incident, C17_SCREENSHOTS=os.environ.get("C17_SCREENSHOTS", str(ROOT / ".local/c17-final-screenshots")))
    # Prefer a locally installed browser when available; otherwise Playwright's pinned browser is used.
    for browser in (Path("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"),
                    Path("/usr/bin/chromium"), Path("/usr/bin/google-chrome")):
        if browser.is_file():
            env["C17_BROWSER_EXECUTABLE"] = str(browser)
            break
    result = subprocess.run(["npm", "run", "e2e", "--", "--config", "playwright.config.ts"],
                            cwd=ROOT / "dashboard", env=env, capture_output=True, text=True, timeout=90)
    if result.returncode:
        diagnostic = (result.stdout + "\n" + result.stderr)[-24000:]
        log = stack.state / ("dashboard-" + phase + ".log")
        descriptor = os.open(log, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(descriptor, "w") as output:
            output.write(diagnostic)
        message = next((line.strip() for line in reversed(diagnostic.splitlines())
                        if "Error:" in line or "Timed out" in line or "failed" in line.lower()),
                       "Playwright assertion failed")
        raise RuntimeError("Playwright " + phase + " failed: " + message[:220])


def configuration(live):
    source = git(ROOT, "rev-parse", "main").decode().strip()
    require(git(ROOT, "rev-parse", "HEAD").decode().strip() == source, "Run the demo from the local main revision")
    require(not git(ROOT, "status", "--porcelain", "--untracked-files=all", "--", *SOURCE_INPUTS),
            "The bank script, SDK, or build inputs differ from the committed source revision")
    if live:
        models = (os.environ.get("AI_INVESTIGATION_MODEL", "gpt-6.2-sol"),
                  os.environ.get("AI_JAVA_REPAIR_MODEL", "gpt-6.2-sol"))
        amount = os.environ.get("DEMO_AI_BUDGET_MICRO", "")
        require(all(model in APPROVED_MODELS for model in models) and amount.isdecimal() and 0 < int(amount) <= 1120000,
                "Live mode requires supported models and DEMO_AI_BUDGET_MICRO between 1 and 1120000")
        print(f"Live AI reservation limit: USD {Decimal(amount) / 1000000:.6f}; at most 10 calls per job", flush=True)
        require(bool(os.environ.get("OPENAI_API_KEY")), "Live mode requires OPENAI_API_KEY")
    else:
        models, amount = ("gpt-6.2-sol", "gpt-6.2-sol"), "1120000"
    return {"source": source, "investigation_model": models[0], "repair_model": models[1], "reservation": int(amount)}


def main():
    parser = argparse.ArgumentParser(prog="./run.sh demo", description=__doc__)
    parser.add_argument("--live-ai", action="store_true")
    parser.add_argument("--observability", action="store_true")
    parser.add_argument("--local-knowledge", action="store_true", help="Use the prepared local embedding model")
    args = parser.parse_args()
    if args.observability and args.live_ai:
        parser.error("The observability demo uses offline fixtures only")
    signal.signal(signal.SIGTERM, lambda *_: signal.raise_signal(signal.SIGINT))
    project = "bcr-test-" + secrets.token_hex(5)
    state = ROOT / ".local" / project
    state.mkdir(mode=0o700, parents=True)
    report = Report(state / "demo-report.json", project, args.live_ai)
    stack, cleanup = None, {}
    locked = False
    with (state.parent / "dev.lock").open("a") as lock:
        try:
            with report.stage("preflight") as info:
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                locked = True
                settings = configuration(args.live_ai)
                settings["local_knowledge"] = args.local_knowledge
                info.update(source=settings["source"], live=args.live_ai)
                stack = DemoStack(state, project, settings)
                stack.enable_observability = args.observability
            workflow(stack, report, args.live_ai, cleanup)
        except (Exception, KeyboardInterrupt):
            pass
        finally:
            try:
                with report.stage("cleanup") as info:
                    if stack and locked and cleanup.get("started"):
                        try:
                            if "layout" in cleanup:
                                layout(stack, cleanup["layout"])
                                info["layoutRestored"] = cleanup["layout"]
                        finally:
                            stack.down()
                            info["servicesStopped"] = True
                    else:
                        info["servicesStarted"] = False
            except (Exception, KeyboardInterrupt):
                pass
            return int(report.finish())


if __name__ == "__main__":
    sys.exit(main())
