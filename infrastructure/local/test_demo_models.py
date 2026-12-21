import asyncio
import json
import unittest

from demo_models import CompactRepairFixture, InvestigationFixture, restore_compacted_history
from repair_worker.java_repair import parse_decision as parse_compact_coding_decision

TRUSTED_V2_IDS = [
    {"token": "signin", "tag": "form", "attribute": "id", "provenance": "TRUSTED_LITERAL"},
    {"token": "sign-in-username", "tag": "input", "attribute": "id", "provenance": "TRUSTED_LITERAL"},
    {"token": "sign-in-password", "tag": "input", "attribute": "id", "provenance": "TRUSTED_LITERAL"},
    {"token": "submit-login", "tag": "button", "attribute": "id", "provenance": "TRUSTED_LITERAL"},
]


class DemoModelsTest(unittest.TestCase):
    def test_compact_demo_fixture_requires_login_source_and_edits_only_application(self):
        fixture = CompactRepairFixture()
        context = {"codingTask": {"forms": {
            "currentForms": [{"trustedId": "sign-in-form"}], "baselineForms": [{"trustedId": "loginForm"}]}},
            "evidence": [{"kind": "RUNTIME", "evidence": "c1"}], "sourceRanges": []}

        def decide():
            reply = asyncio.run(fixture.complete("gpt-6.2-sol", "instructions", json.dumps(context), None, 1600))
            result, error = parse_compact_coding_decision(reply.text)
            self.assertIsNone(error)
            return result["arguments"]

        self.assertEqual("ABSTAIN", decide()["disposition"])
        context["sourceRanges"] = [{"file": "f0", "first": 124, "last": 128, "evidence": "p1", "lines": [
            "            Locator form = reader.read(page.locator(V1Selectors.LOGIN_FORM), V1Selectors.LOGIN_FORM, Function.identity());",
            "            Locator submit = reader.read(form.locator(V1Selectors.LOGIN_BUTTON), V1Selectors.LOGIN_BUTTON,",
            "                    Function.identity());",
            "            reader.fill(form.locator(V1Selectors.USERNAME), V1Selectors.USERNAME, config.username());",
            "            reader.fill(form.locator(V1Selectors.PASSWORD), V1Selectors.PASSWORD, config.password());",
        ]}]
        result = decide()
        self.assertEqual("PATCH", result["disposition"])
        self.assertEqual({"f0"}, {edit["file"] for edit in result["edits"]})
        self.assertIn("#sign-in-form", result["edits"][0]["lines"][0])
        self.assertIn("input[type=password]", "\n".join(result["edits"][1]["lines"]))

    def test_investigation_fixture_assesses_complete_collector_packet_without_fetch_turns(self):
        context = {"untrustedToolHistory": [], "evidenceOverview": {
            "collectedEvidenceProvenance": {"sourceFiles": {"f0": {"id": "f0", "path":
                "bank/src/main/java/Login.java", "digest": "d" * 64, "editable": True, "sdk": False}}},
            "collectedEvidence": [
                {"evidence": "c1", "kind": "RUNTIME", "status": "OK", "runtime": {"frames": [],
                 "events": [{"kind": "LOCATOR_ZERO", "count": 0}]}},
                {"evidence": "c2", "kind": "SOURCE", "status": "OK", "file": "f0", "first": 12,
                 "last": 12, "role": "ENTRY", "lines": ["page.locator(V1Selectors.LOGIN_FORM);"]},
                {"evidence": "c3", "kind": "SNAPSHOT", "status": "OK", "selectorTokens": [
                    {"token": "signin", "tag": "form", "attribute": "id", "provenance": "TRUSTED_LITERAL"}],
                 "sanitizedHtml": "<form id=signin>"},
            ]}}
        response = asyncio.run(InvestigationFixture().complete(
            "offline", "instructions", json.dumps(context), None, 1600))
        action = json.loads(response.text)["action"]
        self.assertEqual("SUBMIT_FINDINGS", action["tool"])
        self.assertEqual({"c2", "c3"}, set(action["arguments"]["hypotheses"][0]["evidence"]))

    def test_investigation_fixture_does_not_recall_an_unrelated_omitted_source(self):
        context = {
            "untrustedToolHistory": [
                {"step": 1, "tool": "INCIDENT", "evidence": "e1"},
                {"step": 2, "tool": "RUN_EVIDENCE", "evidence": "e2"},
                {"step": 3, "tool": "READ_SOURCE", "evidence": "e3",
                 "arguments": {"file": "f0", "first": 10, "last": 11}},
            ],
            "evidenceOverview": {"incident": {"classification": {"category": "LAYOUT"}},
                                 "sourceFileFields": ["id", "path", "digest", "sdk", "editable"],
                                 "sourceFiles": [["f0", "bank/src/main/java/Login.java", "d" * 64, False, True]],
                                 "runSignals": [{"evidence": "e2", "events": [], "failureFrames": []}],
                                 "sourceExcerpts": [{"evidence": "e3", "file": "f0", "first": 10, "last": 11,
                                                    "sourceRefs": [{"evidence": "e3", "first": 10, "last": 11}],
                                                    "excerptOmittedForContext": True}]},
        }
        response = asyncio.run(InvestigationFixture().complete(
            "offline", "instructions", json.dumps(context), None, 1600))
        self.assertEqual("SEARCH_SOURCE", json.loads(response.text)["action"]["tool"])

    def test_investigation_fixture_handles_compacted_missing_failure_frames(self):
        context = {
            "untrustedToolHistory": [
                {"step": 1, "tool": "INCIDENT", "evidence": "e1"},
                {"step": 2, "tool": "RUN_EVIDENCE", "evidence": "e2"},
            ],
            "evidenceOverview": {"incident": {"classification": {"category": "SELECTOR_MISMATCH"}},
                                 "runSignals": [{"evidence": "e2", "events": []}],
                                 "sourceFiles": [], "sourceFileFields": ["id", "path", "digest", "sdk", "editable"],
                                 "sourceHits": []},
        }
        response = asyncio.run(InvestigationFixture().complete(
            "offline", "instructions", json.dumps(context), None, 1600))
        self.assertEqual("SEARCH_SOURCE", json.loads(response.text)["action"]["tool"])

    def test_repeated_snapshot_aliases_restore_one_verified_snapshot_for_each_receipt(self):
        context = {
            "untrustedToolHistory": [
                {"step": 1, "tool": "SNAPSHOT", "evidence": "e1", "arguments": {"id": "anchor", "offset": 0}},
                {"step": 2, "tool": "SNAPSHOT", "evidence": "e2", "arguments": {"id": "anchor", "offset": 0}},
            ],
            "evidenceOverview": {
                "snapshots": [{"evidence": "e1", "alsoReturnedBy": ["e2"], "tagSequence": ["main", "/main"]}],
                "trustedSelectorTokens": [{"evidence": "e1", "token": "login", "tag": "form",
                                           "attribute": "id", "provenance": "TRUSTED_LITERAL"}],
            },
        }
        restored = restore_compacted_history(context)
        self.assertEqual(["e1", "e2"], [turn["receipt"]["id"] for turn in restored])
        self.assertEqual(restored[0]["receipt"]["data"], restored[1]["receipt"]["data"])
        self.assertEqual("TRUSTED_LITERAL", restored[1]["receipt"]["data"]["selectorTokens"][0]["provenance"])

    def test_investigation_fixture_uses_compacted_evidence_history(self):
        compact_history = [
            {"tool": "INCIDENT", "evidence": "e1"},
            {"tool": "RUN_EVIDENCE", "evidence": "e2"},
            {"tool": "READ_SOURCE", "evidence": "e3"},
            {"tool": "SEARCH_SOURCE", "evidence": "e4"},
            {"tool": "READ_SOURCE", "evidence": "e5"},
        ]
        source_files = [
            {"id": "f0", "path": "bank/MockBankV1Script.java", "sdk": False},
            {"id": "f1", "path": "bank/MockBankV1Login.java", "sdk": False},
        ]
        context = {
            "untrustedToolHistory": compact_history,
            "evidenceOverview": {
                "incident": {"classification": {"category": "SELECTOR_MISMATCH"}},
                "sourceFileFields": ["id", "path", "digest", "sdk", "editable"],
                "sourceFiles": [[file["id"], file["path"], "d" * 64, file["sdk"], True]
                                for file in source_files],
                "runSignals": [{"failureFrames": [{"site": "SCRIPT_ENTRY", "line": 12}], "events": []}],
                "sourceHits": [],
                "sourceExcerpts": [
                    {"evidence": "e3", "file": "f0", "first": 12, "last": 12,
                     "excerpt": "runLogin();"},
                    {"evidence": "e5", "file": "f1", "first": 20, "last": 20,
                     "excerpt": "page.locator(V1Selectors.LOGIN_FORM);"},
                ],
            },
        }
        response = asyncio.run(InvestigationFixture().complete(
            "offline", "instructions", json.dumps(context), None, 1600))
        self.assertEqual("SUCCESS", response.outcome)
        self.assertEqual({"action": {"tool": "SNAPSHOT", "arguments": {"id": "anchor", "offset": 0}}},
                         json.loads(response.text))

    def test_investigation_fixture_continues_when_inventory_is_compacted_but_reads_survive(self):
        context = {
            "untrustedToolHistory": [
                {"step": 1, "tool": "INCIDENT", "evidence": "e1"},
                {"step": 2, "tool": "RUN_EVIDENCE", "evidence": "e2"},
                {"step": 3, "tool": "READ_SOURCE", "evidence": "e3",
                 "arguments": {"file": "f-entry", "first": 12, "last": 12}},
                {"step": 4, "tool": "SEARCH_SOURCE", "evidence": "e4", "arguments": {"text": "login"}},
                {"step": 5, "tool": "READ_SOURCE", "evidence": "e5",
                 "arguments": {"file": "f-login", "first": 20, "last": 20}},
                {"step": 6, "tool": "READ_SOURCE", "evidence": "e6",
                 "arguments": {"file": "f-unrelated", "first": 800, "last": 810}},
            ],
            "evidenceOverview": {
                "incident": {"classification": {"category": "SELECTOR_MISMATCH"}},
                "sourceFileFields": ["id", "path", "digest", "sdk", "editable"],
                "sourceFiles": [],
                "runSignals": [{"evidence": "e2", "events": [],
                                "failureFrames": [{"site": "SCRIPT_ENTRY", "line": 12}]}],
                "sourceHits": [],
                "sourceExcerpts": [
                    {"evidence": "e3", "file": "f-entry", "digest": "a" * 64,
                     "first": 12, "last": 12, "excerpt": "runLogin();"},
                    {"evidence": "e5", "file": "f-login", "digest": "b" * 64,
                     "first": 20, "last": 20, "excerpt": "page.locator(V1Selectors.LOGIN_FORM);"},
                ],
            },
        }
        response = asyncio.run(InvestigationFixture().complete(
            "offline", "instructions", json.dumps(context), None, 1600))
        self.assertEqual("SNAPSHOT", json.loads(response.text)["action"]["tool"])

    def test_investigation_fixture_recalls_stored_snapshot_when_literal_metadata_was_compacted(self):
        context = {
            "untrustedToolHistory": [
                {"step": 1, "tool": "INCIDENT", "evidence": "e1"},
                {"step": 2, "tool": "RUN_EVIDENCE", "evidence": "e2"},
                {"step": 3, "tool": "SEARCH_SOURCE", "evidence": "e3"},
                {"step": 4, "tool": "READ_SOURCE", "evidence": "e4",
                 "arguments": {"file": "f-login", "first": 20, "last": 20}},
                {"step": 5, "tool": "SNAPSHOT", "evidence": "r-e5",
                 "arguments": {"id": "anchor", "offset": 0}},
            ],
            "evidenceOverview": {
                "incident": {"classification": {"category": "SELECTOR_MISMATCH"}},
                "sourceFileFields": ["id", "path", "digest", "sdk", "editable"], "sourceFiles": [],
                "runSignals": [{"evidence": "e2", "events": [],
                                "failureFrames": [{"site": "SCRIPT_ENTRY", "line": 20}]}],
                "sourceHits": [],
                "sourceExcerpts": [{"evidence": "e4", "file": "f-login", "digest": "b" * 64,
                                    "first": 20, "last": 20,
                                    "excerpt": "page.locator(V1Selectors.LOGIN_FORM);"}],
                "snapshots": [{"evidence": "r-e5", "tagSequence": ["form", "/form"]}],
                "trustedSelectorTokens": [],
            },
        }
        response = asyncio.run(InvestigationFixture().complete(
            "offline", "instructions", json.dumps(context), None, 1600))
        self.assertEqual("RECALL_EVIDENCE", json.loads(response.text)["action"]["tool"])
        self.assertEqual("r-e5", json.loads(response.text)["action"]["arguments"]["evidence"])
        context["untrustedToolHistory"].append({"step": 6, "tool": "RECALL_EVIDENCE", "evidence": "e6",
                                                "arguments": {"evidence": "e5"}})
        context["evidenceOverview"]["recalledEvidence"] = [{
            "evidence": "e5", "tool": "SNAPSHOT", "status": "OK",
            "data": {"selectorTokens": [{"token": "signin", "tag": "form", "attribute": "id",
                                          "provenance": "TRUSTED_LITERAL"}]},
        }]
        response = asyncio.run(InvestigationFixture().complete(
            "offline", "instructions", json.dumps(context), None, 1600))
        self.assertEqual("SUBMIT_FINDINGS", json.loads(response.text)["action"]["tool"])

    def test_investigation_fixture_recalls_target_source_receipt_without_rereading_file(self):
        context = {
            "untrustedToolHistory": [
                {"step": 1, "tool": "INCIDENT", "evidence": "e1"},
                {"step": 2, "tool": "RUN_EVIDENCE", "evidence": "e2"},
                {"step": 3, "tool": "SEARCH_SOURCE", "evidence": "e3"},
                {"step": 4, "tool": "READ_SOURCE", "evidence": "r-e4",
                 "arguments": {"file": "f-login", "first": 20, "last": 20}},
            ],
            "evidenceOverview": {
                "incident": {"classification": {"category": "SELECTOR_MISMATCH"}},
                "sourceFileFields": ["id", "path", "digest", "sdk", "editable"], "sourceFiles": [],
                "runSignals": [{"evidence": "e2", "events": [],
                                "failureFrames": [{"site": "SCRIPT_ENTRY", "line": 20}]}],
                "sourceHits": [{"file": "f-login", "first": 20, "last": 20}],
                "sourceExcerpts": [],
            },
        }
        first = asyncio.run(InvestigationFixture().complete(
            "offline", "instructions", json.dumps(context), None, 1600))
        self.assertEqual("RECALL_EVIDENCE", json.loads(first.text)["action"]["tool"])
        self.assertEqual("r-e4", json.loads(first.text)["action"]["arguments"]["evidence"])
        context["untrustedToolHistory"].append({"step": 5, "tool": "RECALL_EVIDENCE", "evidence": "e5",
                                                "arguments": {"evidence": "r-e4"}})
        context["evidenceOverview"]["recalledEvidence"] = [{
            "evidence": "e4", "tool": "READ_SOURCE", "status": "OK",
            "data": {},
        }]
        context["evidenceOverview"]["sourceExcerpts"] = [{
            "evidence": "r-e4", "file": "f-login", "digest": "b" * 64,
            "first": 20, "last": 20, "excerpt": "static final String LOGIN_FORM = \"signin\";",
        }]
        second = asyncio.run(InvestigationFixture().complete(
            "offline", "instructions", json.dumps(context), None, 1600))
        self.assertEqual("SNAPSHOT", json.loads(second.text)["action"]["tool"])


if __name__ == "__main__":
    unittest.main()
