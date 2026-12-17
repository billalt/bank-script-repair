import asyncio
import json
import unittest

from demo_models import InvestigationFixture, RepairFixture, restore_compacted_history

TRUSTED_V2_IDS = [
    {"token": "signin", "tag": "form", "attribute": "id", "provenance": "TRUSTED_LITERAL"},
    {"token": "sign-in-username", "tag": "input", "attribute": "id", "provenance": "TRUSTED_LITERAL"},
    {"token": "sign-in-password", "tag": "input", "attribute": "id", "provenance": "TRUSTED_LITERAL"},
    {"token": "submit-login", "tag": "button", "attribute": "id", "provenance": "TRUSTED_LITERAL"},
]


class DemoModelsTest(unittest.TestCase):
    def test_coding_fixture_recalls_snapshot_when_selector_provenance_was_compacted(self):
        context = {
            "untrustedEvidence": [{"step": 1, "tool": "SNAPSHOT", "evidence": "r-e1",
                                   "arguments": {"id": "anchor", "offset": 0}}],
            "evidenceOverview": {"snapshots": [{"evidence": "e1", "tagSequence": ["form", "/form"]}],
                                 "trustedSelectorTokens": []},
            "stagedEdits": [],
        }
        response = asyncio.run(RepairFixture().complete(
            "offline", "instructions", json.dumps(context), None, 1600))
        self.assertEqual("RECALL_EVIDENCE", json.loads(response.text)["action"]["tool"])
        self.assertEqual("r-e1", json.loads(response.text)["action"]["arguments"]["evidence"])

    def test_coding_fixture_reuses_verified_parent_anchor_literal(self):
        context = {
            "untrustedEvidence": [
                {"step": 0, "choice": {"tool": "SNAPSHOT", "arguments": {"id": "anchor"}},
                 "receipt": {"id": "r-e1", "status": "OK", "data": {"selectorTokens": []}}},
                {"step": 1, "choice": {"tool": "SNAPSHOT", "arguments": {"id": "anchor"}},
                 "receipt": {"id": "r-e2", "status": "OK", "data": {"selectorTokens": []}}},
                {"step": 2, "choice": {"tool": "READ_SOURCE", "arguments": {"file": "f-login", "first": 20}},
                 "receipt": {"id": "r-e3", "status": "OK", "sourceRanges": [{"file": "f-login", "first": 20, "last": 23}],
                             "data": {"lines": [
                                 "Locator form = reader.read(page.locator(V1Selectors.LOGIN_FORM), V1Selectors.LOGIN_FORM, Function.identity());",
                                 "Locator submit = reader.read(form.locator(V1Selectors.LOGIN_BUTTON), V1Selectors.LOGIN_BUTTON, Function.identity());",
                                 "reader.fill(form.locator(V1Selectors.USERNAME), V1Selectors.USERNAME, config.username());",
                                 "reader.fill(form.locator(V1Selectors.PASSWORD), V1Selectors.PASSWORD, config.password());"]}}},
            ],
            "evidenceOverview": {
                "snapshots": [{"evidence": "e1", "observation": "LOGIN_FORM", "alsoReturnedBy": ["r-e2"]}],
                "trustedSelectorTokens": [],
                "recalledEvidence": [{"evidence": "e1", "tool": "SNAPSHOT", "status": "OK",
                                      "data": {"selectorTokens": TRUSTED_V2_IDS}}],
                "sourceFiles": [{"id": "f-login", "path": "bank/MockBankV1Login.java"}],
            },
            "stagedEdits": [],
        }
        response = asyncio.run(RepairFixture().complete(
            "offline", "instructions", json.dumps(context), None, 1600))
        decision = json.loads(response.text)["action"]
        self.assertEqual("EDIT_SOURCE", decision["tool"])
        self.assertTrue(any("#signin" in line for line in decision["arguments"]["lines"]))

    def test_coding_fixture_recalls_parent_anchor_when_literal_is_compacted(self):
        context = {
            "untrustedEvidence": [
                {"step": 1, "choice": {"tool": "SNAPSHOT", "arguments": {"id": "anchor"}},
                 "receipt": {"id": "r-e1", "status": "OK", "data": {"selectorTokens": []}}},
                {"step": 2, "choice": {"tool": "SNAPSHOT", "arguments": {"id": "anchor"}},
                 "receipt": {"id": "r-e2", "status": "OK", "data": {"selectorTokens": []}}},
            ],
            "evidenceOverview": {"snapshots": [{"evidence": "e1", "alsoReturnedBy": ["r-e2"]}],
                                 "trustedSelectorTokens": []},
            "stagedEdits": [],
        }
        fixture = RepairFixture()
        first = json.loads(asyncio.run(fixture.complete(
            "offline", "instructions", json.dumps(context), None, 1600)).text)["action"]
        self.assertEqual("RECALL_EVIDENCE", first["tool"])
        self.assertEqual("r-e2", first["arguments"]["evidence"])
        context["untrustedEvidence"].append({"step": 3,
            "choice": {"tool": "RECALL_EVIDENCE", "arguments": {"evidence": "r-e2"}},
            "receipt": {"id": "r-e3", "status": "OK", "data": {"recalledEvidence": "e2"}}})
        second = json.loads(asyncio.run(fixture.complete(
            "offline", "instructions", json.dumps(context), None, 1600)).text)["action"]
        self.assertEqual("RECALL_EVIDENCE", second["tool"])
        self.assertEqual("r-e1", second["arguments"]["evidence"])

    def test_coding_fixture_discovers_affected_test_when_inventory_was_compacted(self):
        context = {
            "untrustedEvidence": [
                {"step": 1, "choice": {"tool": "SNAPSHOT", "arguments": {"id": "anchor"}},
                 "receipt": {"id": "r-e1", "status": "OK", "data": {"selectorTokens": TRUSTED_V2_IDS}}},
                {"step": 2, "choice": {"tool": "READ_SOURCE", "arguments": {"file": "f-login", "first": 20}},
                 "receipt": {"id": "r-e2", "status": "OK", "sourceRanges": [{"file": "f-login", "first": 20, "last": 20}],
                             "data": {"file": {}, "lines": ["Locator form = page.locator(V1Selectors.LOGIN_FORM); V1Selectors.LOGIN_BUTTON V1Selectors.USERNAME V1Selectors.PASSWORD"]}}},
                {"step": 3, "choice": {"tool": "EDIT_SOURCE", "arguments": {"file": "f-login", "first": 20, "last": 20, "lines": ["updated"]}},
                 "receipt": {"id": "r-e3", "status": "OK"}},
                {"step": 4, "choice": {"tool": "SEARCH_SOURCE", "arguments": {"text": "v2ReportsMissingV1LoginForm", "offset": 0}},
                 "receipt": {"id": "r-e4", "status": "OK", "data": {"hits": []}}},
            ],
            "evidenceOverview": {
                "snapshots": [{"evidence": "e1", "alsoReturnedBy": ["r-e1"]}],
                "trustedSelectorTokens": [{"evidence": "e1", **item} for item in TRUSTED_V2_IDS],
                "sourceFiles": [],
                "sourceHits": [{"file": "f-test", "first": 27, "last": 27}],
            },
            "stagedEdits": [],
        }
        response = asyncio.run(RepairFixture().complete(
            "offline", "instructions", json.dumps(context), None, 1600))
        decision = json.loads(response.text)["action"]
        self.assertEqual("READ_SOURCE", decision["tool"])
        self.assertEqual("f-test", decision["arguments"]["file"])

    def test_coding_fixture_recalls_compacted_search_hit_before_reading_test(self):
        context = {
            "untrustedEvidence": [
                {"step": 1, "choice": {"tool": "SNAPSHOT", "arguments": {"id": "anchor"}},
                 "receipt": {"id": "r-e1", "status": "OK", "data": {"selectorTokens": TRUSTED_V2_IDS}}},
                {"step": 2, "choice": {"tool": "READ_SOURCE", "arguments": {"file": "f-login", "first": 20}},
                 "receipt": {"id": "r-e2", "status": "OK", "sourceRanges": [{"file": "f-login", "first": 20, "last": 20}],
                             "data": {"file": {}, "lines": ["Locator form = page.locator(V1Selectors.LOGIN_FORM); V1Selectors.LOGIN_BUTTON V1Selectors.USERNAME V1Selectors.PASSWORD"]}}},
                {"step": 3, "choice": {"tool": "EDIT_SOURCE", "arguments": {"file": "f-login", "first": 20, "last": 20, "lines": ["updated"]}},
                 "receipt": {"id": "r-e3", "status": "OK"}},
                {"step": 4, "choice": {"tool": "SEARCH_SOURCE", "arguments": {"text": "v2ReportsMissingV1LoginForm", "offset": 0}},
                 "receipt": {"id": "r-e4", "status": "OK", "data": {"hits": []}}},
            ],
            "evidenceOverview": {
                "snapshots": [{"evidence": "e1", "alsoReturnedBy": ["r-e1"]}],
                "trustedSelectorTokens": [],
                "sourceFiles": [{"id": "f-login", "path": "bank/MockBankV1Login.java"},
                                {"id": "f-test", "path": "bank/MockBankV1LoginIT.java"}],
                "sourceHits": [{"file": "f-other", "first": 5, "last": 5}],
            },
            "stagedEdits": [],
        }
        fixture = RepairFixture()
        first = json.loads(asyncio.run(fixture.complete(
            "offline", "instructions", json.dumps(context), None, 1600)).text)["action"]
        self.assertEqual("RECALL_EVIDENCE", first["tool"])
        self.assertEqual("r-e4", first["arguments"]["evidence"])
        context["untrustedEvidence"].append({"step": 5,
            "choice": {"tool": "RECALL_EVIDENCE", "arguments": {"evidence": "r-e4"}},
            "receipt": {"id": "r-e5", "status": "OK", "data": {"recalledEvidence": "e4"}}})
        context["evidenceOverview"]["recalledEvidence"] = [{"evidence": "e4", "tool": "SEARCH_SOURCE",
            "status": "OK", "data": {"hits": [{"file": "f-test", "first": 27, "last": 27}]}}]
        second = json.loads(asyncio.run(fixture.complete(
            "offline", "instructions", json.dumps(context), None, 1600)).text)["action"]
        self.assertEqual("READ_SOURCE", second["tool"])
        self.assertEqual("f-test", second["arguments"]["file"])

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

    def test_repair_fixture_context_can_restore_source_excerpt_removed_from_receipt(self):
        context = {
            "untrustedEvidence": [{"step": 1, "choice": {"tool": "READ_SOURCE", "arguments": {}},
                                   "receipt": {"id": "r-e3", "status": "OK",
                                               "sourceRanges": [{"file": "f1", "first": 20, "last": 20}],
                                               "data": {"excerpt": "OMITTED_FOR_CONTEXT_LIMIT"}}}],
            "evidenceOverview": {"sourceFiles": [{"id": "f1", "path": "bank/MockBankV1Login.java"}],
                                 "sourceExcerpts": [{"evidence": "r-e3", "file": "f1", "first": 20,
                                                     "last": 20, "excerpt": "page.locator(V1Selectors.LOGIN_FORM);"}]},
        }
        restored = restore_compacted_history(context, "untrustedEvidence")
        self.assertEqual(["page.locator(V1Selectors.LOGIN_FORM);"], restored[0]["receipt"]["data"]["lines"])
        self.assertEqual("r-e3", restored[0]["receipt"]["id"])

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
