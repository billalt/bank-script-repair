import json
import unittest
from unittest.mock import AsyncMock

from repair_worker.investigation import CONTEXT_HEADROOM, INPUT_CAP, build_graph, source_citations
from repair_worker.java_repair import CodingDecision, _repair_core, build_prompt, parse_decision
from repair_worker.provider import strict_json_schema


SOURCE = {"id": "f0", "path": "src/main/java/Login.java", "digest": "a" * 64, "sdk": False, "editable": True}
ABSTAIN = {"decision": "ABSTAIN", "question": "Missing the verified submit control.", "evidence": ["c1"]}
PATCH = {"decision": "PATCH", "summary": "Apply the pinned repair.", "evidence": ["c1"], "edits": [
    {"file": "f0", "first": 5, "last": 5, "evidence": "p1", "lines": ["        return verified;"]}]}


def prepared(first, index):
    span = {"file": "f0", "first": first, "last": first + 2}
    return {"step": 0, "action": {"tool": "READ_SOURCE", "arguments": span},
            "receipt": {"id": f"p{index}", "status": "OK", "sourceRanges": [span],
                        "data": {"file": SOURCE, "range": span, "coreLines": list(range(first, first + 3)),
                                 "lines": [f"        line {n};" for n in range(first, first + 3)]}}}


def repair_input():
    return {
        "findings": {"disposition": "FINDINGS", "facts": [{"statement": "The selector matched zero.", "evidence": ["c1"]}],
                     "plan": [{"change": "Use the verified form."}], "unresolved": []},
        "evidence": [], "sourceFiles": [SOURCE],
        "collectedEvidence": {"items": [{"id": "c1", "kind": "RUNTIME", "status": "OK",
            "data": {"failureKind": "SCRIPT_FAILURE", "events": [{"kind": "MATCH_COUNT", "count": 0}]}}]},
        "taskPackage": {
            "additionalEvidence": [prepared(4, 1), prepared(5, 2)],
            "currentForms": [{"trustedId": "verified-form", "method": "POST", "controls": [{"type": "submit"}]}],
            "baselineForms": [],
            "behavioralScope": {"scope": "Selector-only fixture", "downstream": "Preserve native account extraction"},
            "repairSpecification": {"operation": "LOGIN", "failureClassification": "SELECTOR_MISMATCH",
                "affectedTests": [], "preservedBehavior": ["Preserve authentication."],
                "positiveTests": ["Allow the verified form."], "negativeTests": ["Reject invalid credentials."]},
        },
    }


class CodingPolicyTest(unittest.TestCase):
    def test_core_merges_overlapping_reads_and_preserves_both_citations(self):
        excerpt, = _repair_core([prepared(4, 1), prepared(5, 2)])
        self.assertEqual([[n, f"line {n};"] for n in range(4, 8)], excerpt["visibleLines"])
        self.assertEqual([{"evidence": "p1", "file": "f0", "first": 4, "last": 6},
                          {"evidence": "p2", "file": "f0", "first": 5, "last": 7}], source_citations(excerpt))
        self.assertEqual(SOURCE["digest"], excerpt["digest"])

    def test_mandatory_verified_context_survives_optional_history_pressure(self):
        repair = repair_input()
        content, report = build_prompt(repair, historical=[{"id": str(i), "repair": "x" * 2000} for i in range(20)])
        context = json.loads(content)
        task, view = context["codingTask"], context["evidenceOverview"]
        self.assertEqual(["Use the verified form."], context["acceptedInvestigation"]["changes"])
        self.assertEqual(["Reject invalid credentials."], task["negativeTests"])
        self.assertEqual("Preserve native account extraction", task["behavioralScope"]["downstream"])
        self.assertEqual("submit", task["verifiedFormMetadata"]["currentForms"][0]["controls"][0]["type"])
        self.assertEqual([["f0", "Login.java", SOURCE["digest"], False, True]], view["sourceFiles"])
        self.assertEqual(0, view["collectedEvidence"][0]["runtime"]["events"][0]["count"])
        self.assertEqual(["p1", "p2"], [ref["evidence"] for ref in view["sourceExcerpts"][0]["sourceRefs"]])
        self.assertLessEqual(report.measured, INPUT_CAP - CONTEXT_HEADROOM)

    def test_application_renderer_keeps_complete_source_or_refuses_to_dispatch(self):
        repair = repair_input()
        task = repair["taskPackage"]
        task.update(schemaVersion=3, sourceFiles=[SOURCE], packageDigest="b" * 64, sourceRevision="c" * 40,
                    editScope=[{"file": "f0", "first": 4, "last": 7, "digest": SOURCE["digest"]}])
        rendered, report = build_prompt(repair, historical=[{"id": "prior", "repair": "x" * 6000}])
        context = json.loads(rendered)
        self.assertEqual(task["editScope"], context["codingTask"]["editScope"])
        for span, turn in zip(context["sourceRanges"], task["additionalEvidence"], strict=True):
            self.assertEqual(turn["receipt"]["data"]["lines"], [" " * span["indent"] + text for text in span["lines"]])
        self.assertLessEqual(report.measured, INPUT_CAP - CONTEXT_HEADROOM)
        for turn in task["additionalEvidence"]:
            turn["receipt"]["data"]["lines"] = ["required-" + "A" * 3000] * 3
        blocked, overflow = build_prompt(repair)
        self.assertIsNone(blocked)
        self.assertGreater(overflow.measured, INPUT_CAP - CONTEXT_HEADROOM)

    def test_only_patch_and_abstain_can_be_final_decisions(self):
        schema = strict_json_schema(CodingDecision)
        self.assertEqual({"PatchDecision", "AbstainDecision", "Edit"}, set(schema["$defs"]))
        for value in (PATCH, ABSTAIN):
            action, error = parse_decision(json.dumps({"result": value}))
            self.assertIsNone(error)
            self.assertEqual("SUBMIT_PATCH", action["tool"])
            self.assertEqual(value["decision"], action["arguments"]["disposition"])
        for value in ({"result": {"decision": "NEEDS_MORE_EVIDENCE"}},
                      {"action": {"tool": "READ_SOURCE", "arguments": {}}},
                      {"result": ABSTAIN | {"requests": []}}):
            self.assertEqual((None, "OUTPUT_SCHEMA_INVALID"), parse_decision(json.dumps(value)))

    def test_rejects_unpinned_handles_invalid_ranges_and_unauthorized_citations(self):
        for edit, diagnostic in (
            ({"file": "f8"}, "REPAIR_AUTHORIZATION_DENIED"),
            ({"last": 25}, "REPAIR_EDIT_INVALID"),
            ({"last": 4}, "REPAIR_EDIT_INVALID"),
            ({"evidence": "r-e1"}, "OUTPUT_SCHEMA_INVALID"),
        ):
            result = PATCH | {"edits": [PATCH["edits"][0] | edit]}
            self.assertEqual((None, diagnostic), parse_decision(json.dumps({"result": result})))
        self.assertEqual((None, "OUTPUT_JSON_INVALID"), parse_decision('{"result":{},"result":{}}'))


class CodingRecoveryTest(unittest.IsolatedAsyncioTestCase):
    async def check_recovery(self, turns, operation):
        api = AsyncMock()
        api.call.return_value = {"id": "e1", "status": "OK", "data": {}, "sourceRanges": []}
        provider = AsyncMock()
        graph = build_graph(api, provider, repair=True)
        await graph.ainvoke({"claim": {"repair": repair_input()}, "last_step": 1, "turns": turns, "correction": None})
        provider.complete.assert_not_awaited()
        self.assertEqual([operation], [call.args[0] for call in api.call.await_args_list])

    async def test_restores_a_persisted_final_decision_without_redispatch(self):
        for value in (PATCH, ABSTAIN):
            action, _ = parse_decision(json.dumps({"result": value}))
            await self.check_recovery([{"step": 1, "ticket": "ticket", "action": action, "receipt": None}], "advance")

    async def test_never_reexecutes_legacy_evidence_or_replaces_an_uncertain_send(self):
        await self.check_recovery([], "stop")
        await self.check_recovery([{"step": 1, "ticket": "ticket", "receipt": None,
                                    "action": {"tool": "READ_SOURCE", "arguments": {}}}], "stop")
