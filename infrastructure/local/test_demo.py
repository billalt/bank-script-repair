import asyncio
import json
from pathlib import Path
import re
import tempfile
import unittest
from urllib.error import HTTPError
from unittest.mock import patch

import demo
from demo_models import (AFFECTED_TEST_LOOKUP, RELATED_LAYOUT_TEST_LOOKUP, InvestigationFixture,
                         LOGIN_LOOKUP, RepairFixture)
from repair_worker.provider import Reply
from repair_worker.investigation import EvidenceDecision, InvestigationDecision, evidence_overview, parse_decision
from repair_worker.java_repair import RepairDecision
from repair_worker.java_repair import parse_decision as parse_coding_decision

LOGIN_BLOCK = [
    '            Locator form = reader.read(page.locator(V1Selectors.LOGIN_FORM), V1Selectors.LOGIN_FORM, Function.identity());',
    '            if (!"post".equalsIgnoreCase(form.getAttribute("method"))',
    '                    || !matchesTarget(form.getAttribute("action"), loginUrl, loginUrl)) {',
    '                throw failure(FailureReason.SELECTOR_MISMATCH, V1Selectors.LOGIN_FORM, LOGIN_PATH);',
    '            }',
    '            Locator submit = reader.read(form.locator(V1Selectors.LOGIN_BUTTON), V1Selectors.LOGIN_BUTTON,',
    '                    Function.identity());',
    '            reader.fill(form.locator(V1Selectors.USERNAME), V1Selectors.USERNAME, config.username());',
    '            reader.fill(form.locator(V1Selectors.PASSWORD), V1Selectors.PASSWORD, config.password());',
]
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
            "untrustedHistoricalRepairs": [{"id": "historical-candidate", "similarity": 0.8}],
        }
        report = {}
        meter = demo.Meter(Provider(), report, False)
        reply = asyncio.run(meter.complete(
            "fake", demo.HISTORICAL_GUIDANCE, json.dumps(context), None, 100))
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
                           "INVESTIGATION_DUPLICATE_REQUEST", "REPAIR_DUPLICATE_REQUEST"):
            with self.subTest(diagnostic=diagnostic):
                self.assertTrue(any(diagnostic in path.read_text() for path in python_sources), diagnostic)
                self.assertIn(diagnostic, accepted, f"Incident Manager must accept and report {diagnostic}")

    def test_pinned_inventory_includes_test_updated_by_offline_selector_repair(self):
        self.assertIn(
            demo.SCRIPT + "/src/test/java/local/bankscriptrepair/mockbank/v1/MockBankV1LoginIT.java",
            demo.INVENTORY,
        )

    def test_offline_repair_updates_verified_affected_v2_test_expectation(self):
        source = {"id": "f0", "path": "bank/MockBankV1Login.java", "sdk": False}
        test = {"id": "f1", "path": "bank/MockBankV1LoginIT.java", "sdk": False}
        snapshot = {"id": "r-e1", "status": "OK", "data": {"sanitizedHtml": '<form method="post" id="sign-in-form"></form>',
            "selectorTokens": TRUSTED_V2_LOGIN_TOKENS}}
        source_read = {"id": "r-e2", "status": "OK", "sourceRanges": [{"file": "f0", "first": 73, "last": 73}],
                       "data": {"excerpt": "OMITTED_FOR_CONTEXT_LIMIT"}}
        history = [
            {"step": 1, "choice": {"tool": "SNAPSHOT", "arguments": {}}, "receipt": snapshot},
            {"step": 2, "choice": {"tool": "READ_SOURCE", "arguments": {}}, "receipt": source_read},
        ]
        context = {"untrustedEvidence": history, "stagedEdits": [],
                   "evidenceOverview": {"sourceFiles": [source, test],
                       "trustedSelectorTokens": [{"evidence": "r-e1", **item}
                                                   for item in TRUSTED_V2_LOGIN_TOKENS]}}
        allowed = {"SNAPSHOT", "EDIT_SOURCE", "SEARCH_SOURCE", "READ_SOURCE", "RECALL_EVIDENCE", "SUBMIT_PATCH"}
        def decision():
            reply = asyncio.run(RepairFixture().complete("fake", "", json.dumps(context), RepairDecision, 1400))
            self.assertEqual("SUCCESS", reply.outcome, reply.diagnostic)
            value, error = parse_coding_decision(reply.text, allow_legacy_fixture=True)
            self.assertIsNone(error, reply.text)
            return value

        search_source = decision()
        self.assertEqual("SEARCH_SOURCE", search_source["tool"])
        self.assertEqual(LOGIN_LOOKUP, search_source["arguments"]["text"])
        history.append({"step": 3, "choice": {"tool": "SEARCH_SOURCE", "arguments": search_source["arguments"]},
                        "receipt": {"id": "r-e3", "status": "OK", "data": {"hits": [
                            {"file": "f0", "first": 73, "last": 73}]}}})
        reread = decision()
        self.assertEqual("READ_SOURCE", reread["tool"])
        self.assertEqual({"file": "f0", "first": 67, "last": 86}, reread["arguments"])
        source_lines = ["// pinned source context"] * 6 + LOGIN_BLOCK
        history.append({"step": 4, "choice": {"tool": "READ_SOURCE", "arguments": reread["arguments"]},
                        "receipt": {"id": "r-e4", "status": "OK", "sourceRanges": [
                            {"file": "f0", "first": 67, "last": 81}],
                            "data": {"lines": source_lines}}})
        first = decision()
        self.assertEqual("EDIT_SOURCE", first["tool"])
        self.assertEqual(("f0", 67, 81), (first["arguments"]["file"], first["arguments"]["first"],
                                           first["arguments"]["last"]))
        edited = "\n".join(first["arguments"]["lines"])
        self.assertEqual(len(source_lines), len(first["arguments"]["lines"]))
        self.assertIn('page.locator(V1Selectors.LOGIN_FORM + ", #sign-in-form")', edited)
        self.assertIn('form.locator(V1Selectors.LOGIN_BUTTON + ", #submit-login")', edited)
        self.assertIn('form.locator(V1Selectors.USERNAME + ", #sign-in-username")', edited)
        self.assertIn('form.locator(V1Selectors.PASSWORD + ", #sign-in-password")', edited)
        self.assertNotIn("ngwi-alias-", edited)
        context["stagedEdits"] = [first["arguments"]]
        history.append({"step": 5, "choice": {"tool": "EDIT_SOURCE", "arguments": first["arguments"]},
                        "receipt": {"id": "r-e5", "status": "OK", "data": {}}})
        context["stagedEdits"] = []  # Simulate a compacted prompt; successful tool history remains durable.
        search = decision()
        self.assertEqual("SEARCH_SOURCE", search["tool"])
        history.append({"step": 6, "choice": {"tool": "SEARCH_SOURCE", "arguments": search["arguments"]},
                        "receipt": {"id": "r-e6", "status": "OK", "data": {"hits": [
                            {"file": "f1", "first": 93, "last": 93}]}}})
        read = decision()
        self.assertEqual("READ_SOURCE", read["tool"])
        test_lines = [
            "    void v2ReportsMissingV1LoginForm() throws Exception {", '        setLayout("v2");', "",
            "        BankScriptException failure = assertThrows(BankScriptException.class,",
            "                () -> login.login(config(DEMO_PASSWORD)));", "",
            '        assertFailure(failure, FailureReason.SELECTOR_MISMATCH, "#loginForm");', "    }",
        ]
        history.append({"step": 7, "choice": {"tool": "READ_SOURCE", "arguments": read["arguments"]},
                        "receipt": {"id": "r-e7", "status": "OK", "sourceRanges": [
                            {"file": "f1", "first": 93, "last": 100}],
                            "data": {"file": test, "lines": test_lines}}})
        updated = decision()
        self.assertEqual("EDIT_SOURCE", updated["tool"])
        self.assertEqual((93, 100), (updated["arguments"]["first"], updated["arguments"]["last"]))
        self.assertIn("v2SupportsVerifiedReplacementLoginForm", "\n".join(updated["arguments"]["lines"]))
        self.assertIn("assertEquals", "\n".join(updated["arguments"]["lines"]))
        # Compaction may express one complete receipt as adjacent one-line
        # citations. Merge only when every source line is visible and contiguous.
        history[-1]["receipt"]["sourceRanges"] = [
            {"file": "f1", "first": line, "last": line} for line in range(93, 101)]
        updated = decision()
        self.assertEqual("EDIT_SOURCE", updated["tool"])
        self.assertEqual((93, 100), (updated["arguments"]["first"], updated["arguments"]["last"]))
        history[-1]["receipt"]["sourceRanges"] = [{"file": "f1", "first": 93, "last": 93}]
        incomplete = decision()
        self.assertEqual("RECALL_EVIDENCE", incomplete["tool"])
        self.assertEqual("r-e7", incomplete["arguments"]["evidence"])
        context["evidenceOverview"]["recalledEvidence"] = [{"evidence": "r-e7", "tool": "READ_SOURCE",
            "status": "OK", "sourceRanges": [{"file": "f1", "first": 93, "last": 100}],
            "data": {"lines": test_lines}}]
        history.append({"step": 9, "choice": {"tool": "RECALL_EVIDENCE", "arguments": {"evidence": "r-e7"}},
                        "receipt": {"id": "r-e9", "status": "OK", "data": {"recalledEvidence": "r-e7"}}})
        updated = decision()
        self.assertEqual("EDIT_SOURCE", updated["tool"])
        self.assertEqual((93, 100), (updated["arguments"]["first"], updated["arguments"]["last"]))
        context["stagedEdits"].append(updated["arguments"])
        history.append({"step": 8, "choice": {"tool": "EDIT_SOURCE", "arguments": updated["arguments"]},
                        "receipt": {"id": "r-e8", "status": "OK", "data": {}}})
        related_search = decision()
        self.assertEqual("SEARCH_SOURCE", related_search["tool"])
        self.assertEqual(RELATED_LAYOUT_TEST_LOOKUP, related_search["arguments"]["text"])
        history.append({"step": 10, "choice": {"tool": "SEARCH_SOURCE", "arguments": related_search["arguments"]},
                        "receipt": {"id": "c13", "status": "OK", "data": {"hits": [
                            {"file": "f1", "first": 230, "last": 230}]}}})
        related_read = decision()
        self.assertEqual("READ_SOURCE", related_read["tool"])
        related_lines = ["public void standaloneProcessKeepsOutputSafeWithInheritedDebugSettings() {"]
        related_lines.extend(["    // bounded source context"] * 13)
        related_lines.append('        if (layout.equals("v1")) {')
        related_lines.extend(["    // continued bounded source context"] * 5)
        history.append({"step": 11, "choice": {"tool": "READ_SOURCE", "arguments": related_read["arguments"]},
                        "receipt": {"id": "c14", "status": "OK", "sourceRanges": [
                            {"file": "f1", "first": 228, "last": 247}],
                            "data": {"file": test, "range": {"file": "f1", "first": 228, "last": 247},
                                     "lines": related_lines}}})
        # Search arguments may be compacted after its cited source excerpt has
        # been read. The visible read must prevent a duplicate search request.
        history[-2]["choice"]["arguments"] = {}
        related_edit = decision()
        self.assertEqual("EDIT_SOURCE", related_edit["tool"])
        self.assertEqual((242, 242), (related_edit["arguments"]["first"], related_edit["arguments"]["last"]))
        self.assertIn('layout.equals("v1") || layout.equals("v2")', related_edit["arguments"]["lines"][0])
        context["stagedEdits"].append(related_edit["arguments"])
        history.append({"step": 12, "choice": {"tool": "EDIT_SOURCE", "arguments": related_edit["arguments"]},
                        "receipt": {"id": "c15", "status": "OK", "data": {}}})
        # Edit arguments are represented by the compact staged pointer after
        # prompt allocation; the fixture must not depend on full turn history.
        history[-1]["choice"]["arguments"] = {}
        final = decision()
        self.assertEqual("SUBMIT_PATCH", final["tool"])
        self.assertIn("c14", final["arguments"]["evidence"])

    def test_offline_selector_repair_does_not_require_test_inventory_before_source_edit(self):
        form_only = TRUSTED_V2_LOGIN_TOKENS[:1]
        context = {"untrustedEvidence": [
            {"step": 1, "choice": {"tool": "SNAPSHOT", "arguments": {}}, "receipt": {
                "id": "r-e1", "status": "OK", "data": {"sanitizedHtml": '<form method="post" id="sign-in-form"></form>',
                    "selectorTokens": form_only}}},
            {"step": 2, "choice": {"tool": "READ_SOURCE", "arguments": {}}, "receipt": {
                "id": "r-e2", "status": "OK", "sourceRanges": [{"file": "f0", "first": 73, "last": 81}],
                "data": {"lines": LOGIN_BLOCK}}}],
            "stagedEdits": [], "evidenceOverview": {"sourceFiles": [], "trustedSelectorTokens": [
                {"evidence": "r-e1", **item} for item in form_only]}}
        allowed = {"SNAPSHOT", "EDIT_SOURCE", "SEARCH_SOURCE", "READ_SOURCE", "RECALL_EVIDENCE", "SUBMIT_PATCH"}
        reply = asyncio.run(RepairFixture().complete("fake", "", json.dumps(context), RepairDecision, 1400))
        decision, error = parse_coding_decision(reply.text, allow_legacy_fixture=True)
        self.assertIsNone(error)
        self.assertEqual("EDIT_SOURCE", decision["tool"])
        changed = "\n".join(decision["arguments"]["lines"])
        self.assertIn('page.locator(V1Selectors.LOGIN_FORM + ", #sign-in-form")', changed)
        self.assertIn('form.locator(V1Selectors.LOGIN_BUTTON), V1Selectors.LOGIN_BUTTON', changed)
        self.assertIn('form.locator(V1Selectors.USERNAME), V1Selectors.USERNAME', changed)
        self.assertIn('form.locator(V1Selectors.PASSWORD), V1Selectors.PASSWORD', changed)
        self.assertNotIn("sign-in-username", changed)
        self.assertNotIn("sign-in-password", changed)
        self.assertNotIn("submit-login", changed)

    def test_offline_coding_discovers_authorized_source_when_packet_has_no_inventory(self):
        snapshot = {"id": "r-e1", "status": "OK", "data": {
            "sanitizedHtml": '<form method="post" id="replacement-form"></form>',
            "selectorTokens": [{"tag": "form", "attribute": "id", "token": "replacement-form",
                                "provenance": "TRUSTED_LITERAL"}]}}
        context = {"untrustedEvidence": [
            {"step": 1, "choice": {"tool": "SNAPSHOT", "arguments": {"id": "anchor"}},
             "receipt": snapshot}],
            "stagedEdits": [], "evidenceOverview": {"sourceFiles": [], "collectedEvidence": []}}
        allowed = {"SNAPSHOT", "EDIT_SOURCE", "SEARCH_SOURCE", "READ_SOURCE", "RECALL_EVIDENCE", "SUBMIT_PATCH"}

        def decide():
            reply = asyncio.run(RepairFixture().complete("fake", "", json.dumps(context), RepairDecision, 1400))
            self.assertEqual("SUCCESS", reply.outcome, reply.diagnostic)
            value, error = parse_coding_decision(reply.text, allow_legacy_fixture=True)
            self.assertIsNone(error, reply.text)
            return value

        search = decide()
        self.assertEqual("SEARCH_SOURCE", search["tool"])
        context["untrustedEvidence"].append({"step": 2,
            "choice": {"tool": "SEARCH_SOURCE", "arguments": search["arguments"]},
            "receipt": {"id": "r-e2", "status": "OK", "data": {"hits": [
                {"file": "f0", "first": 124, "last": 124}]}}})
        read = decide()
        self.assertEqual("READ_SOURCE", read["tool"])
        self.assertEqual({"file": "f0", "first": 118, "last": 137}, read["arguments"])
        context["untrustedEvidence"].append({"step": 3,
            "choice": {"tool": "READ_SOURCE", "arguments": read["arguments"]},
            "receipt": {"id": "r-e3", "status": "OK", "sourceRanges": [
                {"file": "f0", "first": 118, "last": 126}], "data": {"lines": LOGIN_BLOCK}}})
        edit = decide()
        self.assertEqual("EDIT_SOURCE", edit["tool"])
        context["stagedEdits"] = [edit["arguments"]]
        context["untrustedEvidence"].append({"step": 4,
            "choice": {"tool": "EDIT_SOURCE", "arguments": edit["arguments"]},
            "receipt": {"id": "r-e4", "status": "OK", "data": {}}})
        test_search = decide()
        self.assertEqual("SEARCH_SOURCE", test_search["tool"])
        self.assertEqual(AFFECTED_TEST_LOOKUP, test_search["arguments"]["text"])
        context["untrustedEvidence"].append({"step": 5,
            "choice": {"tool": "SEARCH_SOURCE", "arguments": {"offset": 0}},
            "receipt": {"id": "r-e5", "status": "OK", "data": {"excerpt": "OMITTED_FOR_CONTEXT_LIMIT"}}})
        context["evidenceOverview"]["recalledEvidence"] = [{"evidence": "r-e5", "tool": "SEARCH_SOURCE",
            "status": "OK", "data": {"hits": [{"file": "f1", "first": 93, "last": 93}]}}]
        context["untrustedEvidence"].append({"step": 6,
            "choice": {"tool": "RECALL_EVIDENCE", "arguments": {"evidence": "r-e5"}},
            "receipt": {"id": "r-e6", "status": "OK", "data": {"recalledEvidence": "r-e5"}}})
        context["untrustedEvidence"].append({"step": 7,
            "choice": {"tool": "SEARCH_SOURCE", "arguments": {"offset": 0}},
            "receipt": {"id": "r-e7", "status": "OK", "data": {"hits": []}}})
        test_read = decide()
        self.assertEqual("READ_SOURCE", test_read["tool"])
        self.assertEqual({"file": "f1", "first": 92, "last": 101}, test_read["arguments"])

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
