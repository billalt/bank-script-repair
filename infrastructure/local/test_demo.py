import asyncio
import json
from pathlib import Path
import re
import tempfile
import unittest
from urllib.error import HTTPError
from unittest.mock import patch

import demo
from demo_models import InvestigationFixture, LOGIN_LOOKUP
from repair_worker.provider import Reply
from repair_worker.investigation import EvidenceDecision, InvestigationDecision, evidence_overview, parse_decision

TRUSTED_V2_LOGIN_TOKENS = [
    {"tag": "form", "attribute": "id", "token": "sign-in-form", "provenance": "TRUSTED_LITERAL"},
    {"tag": "input", "attribute": "id", "token": "sign-in-username", "provenance": "TRUSTED_LITERAL"},
    {"tag": "input", "attribute": "id", "token": "sign-in-password", "provenance": "TRUSTED_LITERAL"},
    {"tag": "button", "attribute": "id", "token": "submit-login", "provenance": "TRUSTED_LITERAL"},
]


class DemoTest(unittest.TestCase):
    def test_demo_http_error_reports_only_status_and_sanitized_route(self):
        failure = HTTPError("https://localhost/internal/v1/reports/incidents/12345678-1234-1234-1234-123456789abc?token=secret",
                            409, "private response", {}, None)
        report = demo.Report(Path("unused"), "synthetic", False)
        with patch.object(report, "append") as append:
            with self.assertRaises(HTTPError):
                with report.stage("probe"):
                    raise failure
        reason = append.call_args.args[3]["reason"]
        self.assertEqual("HTTP 409 /internal/v1/reports/incidents/{id}", reason)
        self.assertNotIn("secret", reason)

    def test_investigation_fixture_uses_precollected_runtime_source_and_snapshot(self):
        context = {
            "evidenceOverview": {"sourceFiles": [], "runSignals": [],
                "collectedEvidenceProvenance": {"sourceFiles": {"f0": {
                    "id": "f0", "path": "bank/Entry.java", "digest": "d" * 64, "editable": True}}},
                "collectedEvidence": [
                {"kind": "RUNTIME", "status": "OK", "evidence": "c1",
                 "runtime": {"frames": [{"site": "SCRIPT_ENTRY", "line": 25}]}},
                {"kind": "SOURCE", "status": "OK", "evidence": "c2", "role": "ENTRY",
                 "file": "f0", "first": 25, "last": 25,
                 "lines": [LOGIN_LOOKUP]},
                {"kind": "SNAPSHOT", "status": "OK", "evidence": "c3",
                 "selectorTokens": [{"tag": "form", "attribute": "id", "token": "sign-in",
                                     "provenance": "TRUSTED_LITERAL"}],
                 "sanitizedHtml": '<form id="sign-in">'},
            ]},
            "untrustedToolHistory": [
                {"step": 1, "choice": {"tool": "INCIDENT", "arguments": {}},
                 "receipt": {"id": "e1", "status": "OK", "data": {}}},
                {"step": 2, "choice": {"tool": "RUN_EVIDENCE", "arguments": {"offset": 0}},
                 "receipt": {"id": "e2", "status": "OK", "data": {}}},
            ],
        }
        reply = asyncio.run(InvestigationFixture().complete("fake", "", json.dumps(context), None, 1400))
        self.assertEqual("SUCCESS", reply.outcome)
        decision = json.loads(reply.text)["action"]
        self.assertEqual("SUBMIT_FINDINGS", decision["tool"])
        self.assertEqual(["c3", "c2"], decision["arguments"]["facts"][0]["evidence"])

    def test_historical_meter_uses_current_evidence_without_duplicate_citation_index(self):
        class Provider:
            async def complete(self, *args):
                return Reply("SUCCESS", "{}", input_tokens=0, output_tokens=0)

        context = {
            "evidenceOverview": {"snapshots": [{"evidence": "current-receipt"}]},
            "untrustedToolHistory": [{"step": 1, "evidence": "current-receipt"}],
            "untrustedHistoricalRepairs": [{"id": "historical-candidate", "similarity": 0.8,
                "change": "Support the observed form.", "validation": "PASSED"}],
        }
        report = {}
        meter = demo.Meter(Provider(), report, False)
        reply = asyncio.run(meter.complete(
            "fake", demo.HISTORICAL_GUIDANCE, json.dumps(context), InvestigationDecision, 100))
        self.assertEqual("SUCCESS", reply.outcome)
        self.assertEqual({"historical-candidate": 0.8}, report["historicalMatches"])

    def test_collector_trusted_selector_metadata_is_visible_to_offline_fixture_without_html_expansion(self):
        class Provider:
            async def complete(self, *args):
                return Reply("SUCCESS", "{}", input_tokens=0, output_tokens=0)

        token = "selector-beyond-preview"
        packet = [{"kind": "RUNTIME", "status": "OK", "evidence": "c1",
                   "runtime": {"frames": [{"site": "SCRIPT_ENTRY", "line": 1}]}},
                  {"kind": "SOURCE", "status": "OK", "evidence": "c2", "file": "f0",
                   "first": 1, "last": 1, "role": "ENTRY", "lines": ["use LOGIN_FORM"]},
                  {"kind": "SNAPSHOT", "status": "OK", "evidence": "c4",
                   "sanitizedHtml": "<main>preview only</main>", "selectorTokens": [
                       {"tag": "form", "attribute": "id", "token": token, "provenance": "TRUSTED_LITERAL"}]}]
        context = {"evidenceOverview": {"collectedEvidence": packet,
                                       "collectedEvidenceProvenance": {"sourceRevision": "a" * 40,
                                                                        "manifestSha256": "b" * 64,
                                                                        "digest": "c" * 64,
                                                                        "sourceFiles": {"f0": {"path": "Bank.java"}}}}}
        report = {}
        meter = demo.Meter(Provider(), report, False, require_collector=True)
        reply = asyncio.run(meter.complete("fake", "instructions", json.dumps(context), None, 100))
        self.assertEqual("SUCCESS", reply.outcome)
        self.assertEqual(["c4"], report["collectorContext"]["trustedSelectorEvidence"])
        self.assertEqual([token], report["collectorContext"]["trustedSelectorTokens"])
        self.assertNotIn(token, report["collectorContext"].get("sanitizedHtml", ""))

    def test_python_emitted_diagnostics_are_in_the_incident_manager_contract(self):
        java_contract = (demo.ROOT / "incident-manager/src/main/java/local/bankscriptrepair/incident/InvestigationContract.java").read_text()
        match = re.search(r"enum Diagnostic\s*\{(.*?)\n\s*boolean correctable", java_contract, re.DOTALL)
        self.assertIsNotNone(match)
        accepted = set(re.findall(r"\b[A-Z][A-Z0-9_]+\b", match.group(1)))
        python_sources = [
            demo.ROOT / "ai-platform/src/repair_worker/investigation.py",
            demo.ROOT / "ai-platform/src/repair_worker/provider.py",
            demo.ROOT / "ai-platform/src/repair_worker/worker.py",
            demo.ROOT / "infrastructure/local/demo_models.py",
        ]
        for diagnostic in ("OFFLINE_FIXTURE_FAILURE", "OFFLINE_SCENARIO_UNSUPPORTED",
                           "PROVIDER_TIMEOUT", "PROVIDER_RATE_LIMIT", "PROVIDER_UNAVAILABLE",
                           "PROVIDER_RESPONSE_PARSE", "PROVIDER_PROTOCOL", "OUTPUT_TOKEN_LIMIT",
                           "OUTPUT_CONTENT_FILTER", "PROVIDER_REFUSAL", "PROVIDER_RESPONSE_STATE",
                           "OUTPUT_USAGE_MISSING", "OUTPUT_NO_FINAL", "OUTPUT_AMBIGUOUS_FINAL",
                           "INVESTIGATION_DUPLICATE_REQUEST"):
            with self.subTest(diagnostic=diagnostic):
                self.assertTrue(any(diagnostic in path.read_text() for path in python_sources), diagnostic)
                self.assertIn(diagnostic, accepted, f"Incident Manager must accept and report {diagnostic}")

    def test_pinned_inventory_includes_test_updated_by_offline_selector_repair(self):
        self.assertIn(
            demo.SCRIPT + "/src/test/java/local/bankscriptrepair/mockbank/v1/MockBankV1LoginIT.java",
            demo.INVENTORY,
        )

    def test_offline_investigation_recalls_the_search_hit_after_bounded_source_window(self):
        source = {"id": "f0", "path": "bank/MockBankV1Login.java", "sdk": False}
        history = [
            {"choice": {"tool": "INCIDENT"}, "receipt": {"id": "e1", "status": "OK", "data": {"sourceFiles": [source]}}},
            {"choice": {"tool": "RUN_EVIDENCE"}, "receipt": {"id": "e2", "status": "OK", "data": {}}},
            {"choice": {"tool": "READ_SOURCE"}, "receipt": {"id": "e3", "status": "OK",
             "sourceRanges": [{"file": "f0", "first": 124, "last": 124}],
             "data": {"excerpt": "OMITTED_FOR_CONTEXT_LIMIT"}}},
            {"choice": {"tool": "SEARCH_SOURCE"}, "receipt": {"id": "e4", "status": "OK",
             "data": {"excerpt": "OMITTED_FOR_CONTEXT_LIMIT"}}},
        ]
        context = {"untrustedToolHistory": history, "evidenceOverview": {"runSignals": [], "sourceFiles": [source],
                                                                            "sourceHits": [{"file": "f0", "first": 124, "last": 124}]}}
        reply = asyncio.run(InvestigationFixture().complete("fake", "", json.dumps(context), EvidenceDecision, 1400))
        self.assertEqual("SUCCESS", reply.outcome)
        self.assertEqual(({"tool": "RECALL_EVIDENCE", "arguments": {"evidence": "e3"}}, None),
                         parse_decision(reply.text, EvidenceDecision))
        history.extend([
            {"choice": {"tool": "RECALL_EVIDENCE", "arguments": {"evidence": "e3"}},
             "receipt": {"id": "e5", "status": "OK", "data": {"recalledEvidence": "e3"}}},
        ])
        context["evidenceOverview"]["recalledEvidence"] = [{"evidence": "e3", "tool": "READ_SOURCE",
            "status": "OK", "data": {"file": source, "range": {"file": "f0", "first": 124, "last": 124},
                                     "lines": ["page.locator(V1Selectors.LOGIN_FORM);"]},
            "sourceRanges": [{"file": "f0", "first": 124, "last": 124}]}]
        reply = asyncio.run(InvestigationFixture().complete("fake", "", json.dumps(context), InvestigationDecision, 1400))
        decision, diagnostic = parse_decision(reply.text, InvestigationDecision)
        self.assertIsNone(diagnostic)
        self.assertEqual("SNAPSHOT", decision["tool"])
        history.extend([
            {"choice": {"tool": "SNAPSHOT"}, "receipt": {"id": "e6", "status": "OK",
             "data": {"sanitizedHtml": '<form method="post" id="sign-in-form"></form>', "selectorTokens": [
                 {"tag": "form", "attribute": "id", "token": "sign-in-form", "provenance": "TRUSTED_LITERAL"}]}}},
        ])
        reply = asyncio.run(InvestigationFixture().complete("fake", "", json.dumps(context), InvestigationDecision, 1400))
        self.assertEqual("SUCCESS", reply.outcome, reply.diagnostic)
        decision, diagnostic = parse_decision(reply.text, InvestigationDecision)
        self.assertIsNone(diagnostic)
        self.assertEqual("SUBMIT_FINDINGS", decision["tool"])

    def test_evidence_overview_preserves_bounded_search_hit_metadata(self):
        overview = evidence_overview([{"choice": {"tool": "SEARCH_SOURCE"}, "receipt": {
            "id": "e4", "status": "OK", "data": {"hits": [{"file": "f0", "first": 124, "last": 124,
                                                                  "excerpt": "untrusted source snippet"}]}}}])
        self.assertEqual([{"evidence": "e4", "file": "f0", "first": 124, "last": 124}],
                         overview["sourceHits"])

    def test_evidence_overview_preserves_only_receipt_bound_trusted_selector_literals(self):
        overview = evidence_overview([{"choice": {"tool": "SNAPSHOT"}, "receipt": {
            "id": "e9", "status": "OK", "data": {"selectorTokens": [
                {"tag": "form", "attribute": "id", "token": "sign-in-form", "provenance": "TRUSTED_LITERAL"},
                {"tag": "form", "attribute": "id", "token": "alias-1", "provenance": "SANITIZED_ALIAS"},
                {"tag": "form", "attribute": "id", "token": "maybe-secret", "provenance": "UNKNOWN"},
            ]}}}])
        self.assertEqual([{"evidence": "e9", "tag": "form", "attribute": "id", "token": "sign-in-form",
                           "provenance": "TRUSTED_LITERAL"}], overview["trustedSelectorTokens"])

    def test_offline_finding_survives_snapshot_payload_compaction_using_bound_overview(self):
        source_range = {"file": "f0", "first": 73, "last": 73}
        snapshot_turn = {"choice": {"tool": "SNAPSHOT"}, "receipt": {"id": "e5", "status": "OK", "data": {
            "sanitizedHtml": '<form method="post" id="sign-in-form"></form>', "selectorTokens": [
                {"tag": "form", "attribute": "id", "token": "sign-in-form", "provenance": "TRUSTED_LITERAL"}]}}}
        overview = evidence_overview([snapshot_turn])
        snapshot_turn["receipt"]["data"] = {"excerpt": "OMITTED_FOR_CONTEXT_LIMIT"}
        history = [
            {"choice": {"tool": "INCIDENT"}, "receipt": {"id": "e1", "status": "OK", "data": {}}},
            {"choice": {"tool": "RUN_EVIDENCE"}, "receipt": {"id": "e2", "status": "OK", "data": {}}},
            {"choice": {"tool": "SEARCH_SOURCE"}, "receipt": {"id": "e3", "status": "OK", "data": {
                "hits": [{"file": "f0", "first": 73, "last": 73}]}}},
            {"choice": {"tool": "READ_SOURCE"}, "receipt": {"id": "e4", "status": "OK",
             "sourceRanges": [source_range], "data": {"lines": ["page.locator(V1Selectors.LOGIN_FORM);"]}}},
            snapshot_turn,
        ]
        reply = asyncio.run(InvestigationFixture().complete("fake", "", json.dumps({
            "untrustedToolHistory": history, "evidenceOverview": overview}), InvestigationDecision, 1400))
        self.assertEqual("SUCCESS", reply.outcome, reply.diagnostic)
        decision, diagnostic = parse_decision(reply.text, InvestigationDecision)
        self.assertIsNone(diagnostic)
        self.assertEqual("SUBMIT_FINDINGS", decision["tool"])

    def test_offline_investigation_reports_unsupported_scenario_with_persistable_code(self):
        history = [
            {"choice": {"tool": "INCIDENT"}, "receipt": {"id": "e1", "status": "OK", "data": {}}},
            {"choice": {"tool": "RUN_EVIDENCE"}, "receipt": {"id": "e2", "status": "OK", "data": {}}},
            {"choice": {"tool": "SEARCH_SOURCE"}, "receipt": {"id": "e3", "status": "OK", "data": {"hits": []}}},
        ]
        reply = asyncio.run(InvestigationFixture().complete("fake", "", json.dumps({
            "untrustedToolHistory": history, "evidenceOverview": {"runSignals": [], "sourceFiles": []}}), EvidenceDecision, 1400))
        self.assertEqual(("PROVIDER_FAILED", "OFFLINE_SCENARIO_UNSUPPORTED"), (reply.outcome, reply.diagnostic))

    def test_offline_investigation_inspects_relevant_pinned_source_after_empty_search(self):
        source = {"id": "f0", "path": "bank/MockBankV1Login.java", "sdk": False}
        history = [
            {"choice": {"tool": "INCIDENT"}, "receipt": {"id": "e1", "status": "OK", "data": {"sourceFiles": [source]}}},
            {"choice": {"tool": "RUN_EVIDENCE"}, "receipt": {"id": "e2", "status": "OK", "data": {}}},
            {"choice": {"tool": "READ_SOURCE"}, "receipt": {"id": "e3", "status": "OK",
             "sourceRanges": [{"file": "f0", "first": 1, "last": 20}], "data": {"excerpt": "OMITTED_FOR_CONTEXT_LIMIT"}}},
            {"choice": {"tool": "SEARCH_SOURCE"}, "receipt": {"id": "e4", "status": "OK", "data": {"excerpt": "OMITTED_FOR_CONTEXT_LIMIT"}}},
        ]
        context = {"untrustedToolHistory": history, "evidenceOverview": {"runSignals": [], "sourceFiles": [source]}}
        reply = asyncio.run(InvestigationFixture().complete("fake", "", json.dumps(context), EvidenceDecision, 1400))
        decision, diagnostic = parse_decision(reply.text, EvidenceDecision)
        self.assertIsNone(diagnostic)
        self.assertEqual({"tool": "RECALL_EVIDENCE", "arguments": {"evidence": "e3"}}, decision)

        source_range = {"file": "f0", "first": 1, "last": 1}
        history.extend([
            {"choice": {"tool": "RECALL_EVIDENCE", "arguments": {"evidence": "e3"}},
             "receipt": {"id": "e5", "status": "OK", "data": {"recalledEvidence": "e3"}}},
        ])
        context["evidenceOverview"]["recalledEvidence"] = [{"evidence": "e3", "tool": "READ_SOURCE",
            "status": "OK", "data": {"file": source, "range": {"file": "f0", "first": 1, "last": 20},
                                     "lines": ["page.locator(V1Selectors.LOGIN_FORM);"]},
            "sourceRanges": [{"file": "f0", "first": 1, "last": 20}]}]
        reply = asyncio.run(InvestigationFixture().complete("fake", "", json.dumps(context), InvestigationDecision, 1400))
        decision, diagnostic = parse_decision(reply.text, EvidenceDecision)
        self.assertIsNone(diagnostic)
        self.assertEqual("SNAPSHOT", decision["tool"])
        history.extend([
            {"choice": {"tool": "SNAPSHOT"}, "receipt": {"id": "e6", "status": "OK",
             "data": {"sanitizedHtml": '<form method="post" id="sign-in-form"></form>', "selectorTokens": [
                 {"tag": "form", "attribute": "id", "token": "sign-in-form", "provenance": "TRUSTED_LITERAL"}]}}},
        ])
        reply = asyncio.run(InvestigationFixture().complete("fake", "", json.dumps(context), InvestigationDecision, 1400))
        self.assertEqual("SUCCESS", reply.outcome, reply.diagnostic)
        decision, diagnostic = parse_decision(reply.text, InvestigationDecision)
        self.assertIsNone(diagnostic)
        self.assertEqual("SUBMIT_FINDINGS", decision["tool"])

    def test_offline_source_read_uses_verified_search_result_and_tool_schema(self):
        evidence = [{"choice": {"tool": tool}, "receipt": {"status": "OK", "data": {}}}
                    for tool in ("INCIDENT", "RUN_EVIDENCE", "SNAPSHOT", "SEARCH_SOURCE")]
        bounds = {"file": "f2", "first": 73, "last": 73}
        evidence[-1]["receipt"]["data"] = {"hits": [bounds]}
        reply = asyncio.run(InvestigationFixture().complete(
            "fake", "", json.dumps({"untrustedToolHistory": evidence}), EvidenceDecision, 1400))
        self.assertEqual(({"tool": "READ_SOURCE", "arguments": bounds}, None),
                         parse_decision(reply.text, EvidenceDecision))

    def test_offline_investigation_submits_grounded_findings_only_for_verified_literal(self):
        source_file = "f0"
        source_range = {"file": source_file, "first": 73, "last": 73}
        history = [
            {"choice": {"tool": "INCIDENT"}, "receipt": {"id": "e1", "status": "OK", "data": {}}},
            {"choice": {"tool": "RUN_EVIDENCE"}, "receipt": {"id": "e2", "status": "OK", "data": {}}},
            {"choice": {"tool": "SEARCH_SOURCE"}, "receipt": {"id": "e3", "status": "OK",
             "data": {"hits": [{"file": source_file, "first": 73, "last": 73}]}}},
            {"choice": {"tool": "READ_SOURCE"}, "receipt": {"id": "e4", "status": "OK",
             "sourceRanges": [source_range], "data": {"lines": ["page.locator(V1Selectors.LOGIN_FORM);"]}}},
            {"choice": {"tool": "SNAPSHOT"}, "receipt": {"id": "e5", "status": "OK",
             "data": {"sanitizedHtml": '<form method="post" id="sign-in-form"></form>', "selectorTokens": [
                 {"tag": "form", "attribute": "id", "token": "sign-in-form", "provenance": "TRUSTED_LITERAL"}]}}},
        ]
        context = {"untrustedToolHistory": history, "evidenceOverview": {"runSignals": [], "sourceFiles": []}}
        reply = asyncio.run(InvestigationFixture().complete("fake", "", json.dumps(context), InvestigationDecision, 1400))
        self.assertEqual("SUCCESS", reply.outcome, reply.diagnostic)
        decision, diagnostic = parse_decision(reply.text, InvestigationDecision)
        self.assertIsNotNone(decision, f"{diagnostic}: {reply.text}")
        self.assertEqual("SUBMIT_FINDINGS", decision["tool"])
        self.assertEqual("FINDINGS", decision["arguments"]["disposition"])
        self.assertIn("e5", decision["arguments"]["facts"][0]["evidence"])

        history[-1]["receipt"]["data"]["selectorTokens"][0]["provenance"] = "UNKNOWN"
        reply = asyncio.run(InvestigationFixture().complete(
            "fake", "", json.dumps(context), InvestigationDecision, 1400))
        self.assertEqual("SUCCESS", reply.outcome)
        decision, diagnostic = parse_decision(reply.text, InvestigationDecision)
        self.assertIsNone(diagnostic)
        self.assertEqual("RECALL_EVIDENCE", decision["tool"])
        history.append({"choice": {"tool": "RECALL_EVIDENCE", "arguments": {"evidence": "e5"}},
                        "receipt": {"id": "e6", "status": "OK", "data": {"recalledEvidence": "e5"}}})
        context["evidenceOverview"]["recalledEvidence"] = [{"evidence": "e5", "tool": "SNAPSHOT", "status": "OK",
            "data": {"selectorTokens": [{"tag": "form", "attribute": "id", "token": "sign-in-form",
                                         "provenance": "UNKNOWN"}]}}]
        reply = asyncio.run(InvestigationFixture().complete(
            "fake", "", json.dumps(context), InvestigationDecision, 1400))
        self.assertEqual(("PROVIDER_FAILED", "OFFLINE_SCENARIO_UNSUPPORTED"), (reply.outcome, reply.diagnostic))

    def test_failure_skips_downstream_stages_and_restores_layout_before_shutdown(self):
        calls = []

        class Stack:
            def __init__(self, state, project, settings):
                pass

            def down(self):
                calls.append("down")

        def fail(stack, report, live, cleanup):
            with report.stage("services"):
                cleanup.update(started=True, layout="v2")
            with report.stage("original failure"):
                raise TimeoutError

        with (tempfile.TemporaryDirectory() as directory,
              patch.object(demo, "ROOT", Path(directory)),
              patch.object(demo, "configuration", return_value={"source": "synthetic"}),
              patch.object(demo, "DemoStack", Stack),
              patch.object(demo, "workflow", side_effect=fail),
              patch.object(demo, "layout", side_effect=lambda _, version: calls.append(version)),
              patch.object(demo.signal, "signal"),
              patch("sys.argv", ["demo"])):
            self.assertEqual(1, demo.main())
            path, = Path(directory).glob(".local/ngwi-test-*/demo-report.json")
            report = json.loads(path.read_text())

        self.assertEqual(["v2", "down"], calls)
        by_name = {stage["name"]: stage for stage in report["stages"]}
        self.assertEqual("TimeoutError", by_name["original failure"]["reason"])
        self.assertEqual("SKIPPED", by_name["coding agent"]["status"])
        self.assertEqual("PASS", by_name["cleanup"]["status"])
        self.assertTrue(by_name["cleanup"]["servicesStopped"])
        self.assertEqual(0, report["paidCalls"])

    def test_skipping_c15_fails_the_demo(self):
        with tempfile.TemporaryDirectory() as directory:
            report = demo.Report(Path(directory) / "report.json", "synthetic", False)
            for name in demo.STAGES:
                if name.startswith(("C15", "C16")):
                    report.skip(name, "Absent")
                else:
                    with report.stage(name):
                        pass
            self.assertTrue(report.finish())

    def test_live_mode_does_not_require_extra_c15_model_turns(self):
        with tempfile.TemporaryDirectory() as directory:
            report = demo.Report(Path(directory) / "report.json", "synthetic", True)
            for name in demo.STAGES:
                if name.startswith(("C15", "C16")):
                    report.skip(name, "Covered offline")
                else:
                    with report.stage(name):
                        pass
            self.assertFalse(report.finish())

    def test_live_preflight_requires_a_bounded_budget_and_credentials(self):
        with patch.object(demo, "git", side_effect=[b"abc", b"abc", b""]):
            with patch.dict(demo.os.environ, {"DEMO_AI_BUDGET_MICRO": "1120001"}, clear=True):
                with self.assertRaisesRegex(RuntimeError, "between 1 and 1120000"):
                    demo.configuration(True)
        with (patch.object(demo, "git", side_effect=[b"abc", b"abc", b""]),
              patch.dict(demo.os.environ, {"DEMO_AI_BUDGET_MICRO": "560000"}, clear=True)):
            with self.assertRaisesRegex(RuntimeError, "requires OPENAI_API_KEY"):
                demo.configuration(True)
