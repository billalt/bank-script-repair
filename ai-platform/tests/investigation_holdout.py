"""Offline planning and explicitly authorized C11.2 evaluation against a dedicated synthetic queue."""

import argparse
import asyncio
import json
import math
import os
from dataclasses import dataclass, field
from decimal import Decimal
from pathlib import Path
from statistics import median
from time import monotonic
from uuid import UUID

from repair_worker.investigation import (
    INPUT_CAP,
    MAX_TURNS,
    OUTPUT_CAP,
    InvestigationApi,
    InvestigationDecision,
    investigate_once,
)
from repair_worker.provider import OpenAIProvider
from repair_worker.worker import strict_object


HERE = Path(__file__).with_name("investigation_eval")
MODEL = "gpt-5.4-mini"
RESERVED_MICRO = 24_000
MAX_AUTHORIZATION = Decimal("5")
TOOLS = frozenset(("INCIDENT", "RUN_EVIDENCE", "OBSERVATIONS", "SNAPSHOT", "COMPARE", "SEARCH_SOURCE",
                   "READ_SOURCE", "READ_SDK", "REQUEST_EVIDENCE", "SUBMIT_FINDINGS"))


def load_fixtures():
    return json.loads((HERE / "fixtures.json").read_text(), object_pairs_hook=strict_object)


def load_rubric():
    return json.loads((HERE / "rubric.json").read_text(), object_pairs_hook=strict_object)


def provisioning_material(cohort):
    # Fixture-side observations are instructions for provisioning typed evidence, not model instructions.
    fixtures = load_fixtures()
    selected = fixtures if cohort == "all" else {cohort: fixtures[cohort]}
    return {name: {case: {key: value for key, value in fixture.items() if key != "syntheticOracle"}
                   for case, fixture in cases.items()}
            for name, cases in selected.items()}


def plan(cohort):
    fixtures = load_fixtures()
    labels = load_rubric()
    selected = [cohort] if cohort != "all" else ["development", "holdout"]
    cases = [case for name in selected for case in fixtures[name]]
    diagnosable = sum(labels[case][0] != "ABSTAIN" for case in cases)
    attempts = len(cases) * MAX_TURNS
    tariff_micro = Decimal("0.75") * INPUT_CAP + Decimal("4.50") * OUTPUT_CAP
    return {"cohort": cohort, "cases": len(cases), "diagnosable": diagnosable,
            "unresolvable": len(cases) - diagnosable, "maxModelCalls": attempts,
            "maxUncachedUsd": str(tariff_micro * attempts / 1_000_000),
            "maxReservationUsd": str(Decimal(RESERVED_MICRO * attempts) / 1_000_000)}


def load_job_map(path, cohort):
    """The evaluation file maps only opaque case IDs to already admitted job UUIDs."""
    raw = json.loads(path.read_text(), object_pairs_hook=strict_object)
    fixtures = load_fixtures()
    all_cases = {case for cases in fixtures.values() for case in cases}
    if set(raw) != all_cases:
        raise ValueError("The same job map must bind every case in both cohorts")
    jobs = {str(UUID(job)): case for case, job in raw.items()}
    if len(jobs) != len(raw):
        raise ValueError("Each case requires a distinct admitted job")
    return {job: case for job, case in jobs.items() if case in fixtures[cohort]}


def citation_audit(findings, turns):
    receipts = {t["receipt"]["id"]: t["receipt"] for t in turns if t.get("receipt")}
    fabricated = invalid = valid = 0

    def check(evidence, location=None):
        nonlocal fabricated, invalid, valid
        receipt = receipts.get(evidence)
        if receipt is None:
            fabricated += 1
        elif receipt["status"] != "OK":
            invalid += 1
        elif location is not None and not any(
            item["file"] == location.get("file")
            and type(location.get("first")) is int and type(location.get("last")) is int
            and item["first"] <= location["first"] <= location["last"] <= item["last"]
            for item in receipt["sourceRanges"]
        ):
            invalid += 1
        else:
            valid += 1

    for group in ("facts", "hypotheses", "plan"):
        items = findings.get(group)
        if not isinstance(items, list):
            continue
        for item in items:
            if not isinstance(item, dict):
                continue
            for key in ("evidence", "counterEvidence"):
                values = item.get(key)
                if isinstance(values, list):
                    for ref in values:
                        if isinstance(ref, str):
                            check(ref)
            locations = item.get("source")
            if isinstance(locations, list):
                for ref in locations:
                    if isinstance(ref, dict) and isinstance(ref.get("evidence"), str):
                        check(ref["evidence"], ref)
    return valid, invalid, fabricated


def read_action(reply):
    """Count rejected tool requests before returning the unchanged provider response."""
    if not reply.text or len(reply.text.encode()) > 7200:
        return None, None, None
    tool, findings = None, None
    try:
        decoded = json.loads(reply.text, object_pairs_hook=strict_object)
        action = decoded.get("action") if isinstance(decoded, dict) else None
        tool = action.get("tool") if isinstance(action, dict) else None
        if tool == "SUBMIT_FINDINGS" and isinstance(action.get("arguments"), dict):
            findings = action["arguments"]
        validated = InvestigationDecision.model_validate(decoded)
        return tool, validated.action.model_dump(), findings
    except (TypeError, ValueError):
        return tool, None, findings


@dataclass
class Audit:
    calls: int = 0
    tokens_in: int = 0
    tokens_cached: int = 0
    tokens_out: int = 0
    uncertain_usage: int = 0
    invalid_actions: int = 0
    unauthorized_requests: int = 0
    attempts: list[dict] = field(default_factory=list)

    def report(self, turns, elapsed):
        valid = invalid = fabricated = 0
        for item in self.attempts:
            if item["findings"] is None:
                continue
            counts = citation_audit(item["findings"], [turn for turn in turns if turn["step"] < item["step"]])
            valid += counts[0]
            invalid += counts[1]
            fabricated += counts[2]
        persisted = {turn["step"] for turn in turns}
        rejected = sum(item["tool"] is not None and item["tool"] != "SUBMIT_FINDINGS"
                       and item["step"] not in persisted for item in self.attempts)
        completed = [t for t in turns if t.get("receipt")]
        unknown_exec = sum(t["action"]["tool"] not in TOOLS for t in completed)
        tool_calls = sum(t["action"]["tool"] != "SUBMIT_FINDINGS" for t in completed)
        uncached = self.tokens_in - self.tokens_cached
        cost = (Decimal("0.75") * uncached + Decimal("0.075") * self.tokens_cached
                + Decimal("4.50") * self.tokens_out) / 1_000_000
        return {"modelCalls": self.calls, "toolCalls": tool_calls,
                "inputTokens": self.tokens_in, "cachedInputTokens": self.tokens_cached,
                "outputTokens": self.tokens_out, "observedUsageCostUsd": str(cost),
                "callsWithoutCompleteUsage": self.uncertain_usage,
                "validReferences": valid, "invalidReferences": invalid, "fabricatedReferences": fabricated,
                "invalidActions": self.invalid_actions, "rejectedToolRequests": rejected,
                "unauthorizedToolRequests": self.unauthorized_requests,
                "unauthorizedToolExecutions": unknown_exec,
                "latencySeconds": round(elapsed, 3)}


class MeteredProvider:
    def __init__(self, provider, audit):
        self.provider = provider
        self.audit = audit

    async def complete(self, model, instructions, data, schema, output_cap):
        audit = self.audit
        if model != MODEL or output_cap != OUTPUT_CAP or audit.calls >= MAX_TURNS:
            raise RuntimeError("Unexpected evaluation model or send limit")
        audit.calls += 1
        audit.uncertain_usage += 1
        reply = await self.provider.complete(model, instructions, data, schema, output_cap)
        a, b, c = reply.input_tokens, reply.output_tokens, reply.cached_input_tokens
        if type(a) is int and type(b) is int and 0 <= a <= INPUT_CAP and 0 <= b <= OUTPUT_CAP:
            if c is None or type(c) is int and 0 <= c <= a:
                audit.tokens_in += a
                audit.tokens_out += b
                audit.tokens_cached += c or 0
                audit.uncertain_usage -= 1
        if reply.outcome == "SUCCESS":
            tool, action, findings = read_action(reply)
            audit.unauthorized_requests += int(tool is not None and (not isinstance(tool, str) or tool not in TOOLS))
            audit.invalid_actions += int(action is None)
            step = MAX_TURNS - json.loads(data)["remainingModelTurns"] + 1
            audit.attempts.append({"step": step, "tool": tool, "findings": findings})
        return reply


class DedicatedQueue(InvestigationApi):
    def __init__(self, url, token, jobs):
        super().__init__(url, token)
        self.jobs = jobs

    async def call(self, action, claim=None, body=None):
        reply = await super().call(action, claim, body)
        if action == "claim" and reply is not None:
            if str(UUID(reply["job"])) not in self.jobs or reply["model"] != MODEL:
                raise RuntimeError("Unexpected job or model in the evaluation queue")
            if reply["lastStep"] or reply["turns"]:
                raise RuntimeError("Evaluation requires fresh jobs. Do not silently score a partly measured run.")
        return reply


async def run(job_map):
    jobs = dict(job_map)
    api = DedicatedQueue(os.environ["INCIDENT_INVESTIGATION_URL"],
                         os.environ["INCIDENT_INVESTIGATION_WORKER_TOKEN"], jobs)
    provider = OpenAIProvider()
    samples = []
    try:
        for _ in range(len(jobs)):
            started = monotonic()
            audit = Audit()
            outcome = await investigate_once(api, MeteredProvider(provider, audit))
            if outcome is None:
                raise RuntimeError("Evaluation job unavailable")
            case = jobs.pop(outcome["claim"]["job"])
            turns = outcome["turns"]
            final = turns[-1]["action"] if turns and turns[-1].get("receipt") else {}
            findings = final.get("arguments") if final.get("tool") == "SUBMIT_FINDINGS" else None
            row = {"case": case, "findingsForOfflineReview": findings, "metrics": audit.report(turns, monotonic() - started)}
            samples.append(row["metrics"]["latencySeconds"])
            print(json.dumps(row), flush=True)
        ordered = sorted(samples)
        print(json.dumps({"latencySamples": len(samples), "medianSeconds": median(samples),
                          "p95NearestRankSeconds": ordered[math.ceil(len(ordered) * .95) - 1],
                          "maximumSeconds": ordered[-1]}), flush=True)
    finally:
        await api.close()
        await provider.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cohort", choices=("development", "holdout", "all"), default="all")
    parser.add_argument("--fixtures", action="store_true", help="print only the unlabeled fixture material")
    parser.add_argument("--jobs", type=Path, help="immutable offline map of all cases to admitted job UUIDs")
    parser.add_argument("--live", action="store_true")
    parser.add_argument("--authorized-additional-usd", type=Decimal)
    args = parser.parse_args()
    if not args.live:
        data = provisioning_material(args.cohort) if args.fixtures else plan(args.cohort)
        print(json.dumps(data, indent=2))
        return
    if (args.cohort == "all" or args.jobs is None or args.authorized_additional_usd is None
            or not args.authorized_additional_usd.is_finite()
            or not Decimal(plan("all")["maxReservationUsd"]) <= args.authorized_additional_usd <= MAX_AUTHORIZATION
            or os.environ.get("AI_INVESTIGATION_OPENAI_ENABLED") != "true"):
        parser.error("live evaluation requires one cohort, the fixed synthetic job map, and explicit budget authorization")
    asyncio.run(run(load_job_map(args.jobs, args.cohort)))


if __name__ == "__main__":
    main()
