import asyncio
import json
import unittest

from demo_models import (AFFECTED_TEST_LOOKUP, CompactRepairFixture, InvestigationFixture, RepairFixture,
                         restore_compacted_history)
from repair_worker.java_repair import parse_decision as parse_compact_coding_decision
from repair_worker.java_repair import build_prompt

TRUSTED_V2_IDS = [
    {"token": "signin", "tag": "form", "attribute": "id", "provenance": "TRUSTED_LITERAL"},
    {"token": "sign-in-username", "tag": "input", "attribute": "id", "provenance": "TRUSTED_LITERAL"},
    {"token": "sign-in-password", "tag": "input", "attribute": "id", "provenance": "TRUSTED_LITERAL"},
    {"token": "submit-login", "tag": "button", "attribute": "id", "provenance": "TRUSTED_LITERAL"},
]


class DemoModelsTest(unittest.TestCase):
    def test_compact_demo_fixture_requests_missing_test_evidence_then_submits_verified_patch(self):
        login_file = {"id": "f0", "path": "bank/src/main/java/local/MockBankV1Login.java",
                      "digest": "a" * 64, "sdk": False, "editable": True}
        test_file = {"id": "f1", "path": "bank/src/test/java/local/MockBankV1LoginIT.java",
                     "digest": "b" * 64, "sdk": False, "editable": True}
        direct_test = ["    @Test", "    void v2ReportsMissingV1LoginForm() throws Exception {",
                       '        setLayout("v2");', "", "        BankScriptException failure = assertThrows(",
                       "                () -> login.login(config(DEMO_PASSWORD)));", "",
                       '        assertFailure(failure, FailureReason.SELECTOR_MISMATCH, "#loginForm");', "    }"]
        source_lines = ["    @ParameterizedTest", "    @CsvSource({\"v1, value\"})",
                        "    void standaloneProcessKeepsOutputSafeWithInheritedDebugSettings(String layout) {",
                        '        if (layout.equals("v1")) {']
        context = {"acceptedInvestigation": {"plan": []}, "stagedEdits": [], "untrustedEvidence": [],
            "evidenceOverview": {"sourceFileFields": ["id", "path", "digest", "sdk", "editable"],
                "sourceFiles": [["f0", login_file["path"], login_file["digest"], False, True],
                                ["f1", test_file["path"], test_file["digest"], False, True]],
                "collectedEvidence": {"status": "COMPLETE", "sourceRevision": "c" * 40,
                    "manifestSha256": "d" * 64, "digest": "e" * 64, "items": [
                        {"evidence": "c1", "kind": "RUNTIME", "status": "OK", "runtime": {"frames": []}},
                        {"evidence": "c2", "kind": "SNAPSHOT", "status": "OK", "selectorTokens": [
                            {"tag": "form", "attribute": "id", "token": "sign-in-form",
                             "provenance": "TRUSTED_LITERAL"}]},
                        {"evidence": "c3", "kind": "SOURCE", "status": "OK", "role": "FAILURE_REFERENCE",
                         "file": "f0", "first": 124, "last": 124,
                         "lines": ['Locator form = reader.read(page.locator(V1Selectors.LOGIN_FORM), '
                                   'V1Selectors.LOGIN_FORM, Function.identity());']},
                        {"evidence": "c4", "kind": "SOURCE", "status": "OK", "role": "RELATED_TEST",
                         "file": "f1", "first": 92, "last": 100, "lines": direct_test},
                    ]}}}
        fixture = CompactRepairFixture()
        context["remainingModelTurns"] = 10
        invalid = asyncio.run(fixture.complete("gpt-6.2-sol", "instructions", json.dumps(context), None, 1600))
        self.assertEqual((None, "REPAIR_EVIDENCE_ARGUMENT_INVALID"), parse_compact_coding_decision(invalid.text))
        context["remainingModelTurns"] = 9
        first = asyncio.run(fixture.complete("gpt-6.2-sol", "instructions", json.dumps(context), None, 1600))
        decision, error = parse_compact_coding_decision(first.text)
        self.assertIsNone(error, first.text)
        self.assertEqual("REQUEST_REPAIR_EVIDENCE", decision["tool"])
        self.assertEqual("READ_SOURCE", decision["arguments"]["requests"][0]["tool"])

        context["untrustedEvidence"] = [{"step": 1,
            "choice": {"tool": "READ_SOURCE", "arguments": {"file": "f1", "first": 240, "last": 240}},
            "receipt": {"id": "r-e1", "status": "OK"}}]
        context["evidenceOverview"]["sourceExcerpts"] = [{"file": "f1", "first": 240, "last": 240,
            "excerpt": '        if (layout.equals("v1")) {', "visibleRanges": [{"first": 240, "last": 240}],
            "sourceRefs": [{"evidence": "r-e1", "first": 240, "last": 240}]}]
        second = asyncio.run(fixture.complete("gpt-6.2-sol", "instructions", json.dumps(context), None, 1600))
        decision, error = parse_compact_coding_decision(second.text)
        self.assertIsNone(error)
        self.assertEqual("SUBMIT_PATCH", decision["tool"])
        edits = decision["arguments"]["edits"]
        self.assertEqual(3, len(edits))
        self.assertIn("#sign-in-form", edits[0]["lines"][0])
        self.assertIn("v2SupportsVerifiedReplacementLoginForm", "\n".join(edits[1]["lines"]))
        self.assertIn("layout.equals(\"v2\")", edits[2]["lines"][0])

    def test_repair_fixture_consumes_complete_collector_selector_provenance(self):
        login = {"id": "f-login", "path": "bank/src/main/java/Login.java", "digest": "d" * 64,
                 "sdk": False, "editable": True}
        test = {"id": "f-test", "path": "bank/src/test/java/LoginIT.java", "digest": "e" * 64,
                "sdk": False, "editable": True}
        selectors = [
            {"token": "sign-in-form", "tag": "form", "attribute": "id", "provenance": "TRUSTED_LITERAL"},
            {"token": "sign-in-username", "tag": "input", "attribute": "id", "provenance": "TRUSTED_LITERAL"},
            {"token": "sign-in-password", "tag": "input", "attribute": "id", "provenance": "TRUSTED_LITERAL"},
            {"token": "submit-login", "tag": "button", "attribute": "id", "provenance": "TRUSTED_LITERAL"},
            {"token": "ngwi-alias-" + "a" * 32, "tag": "input", "attribute": "id",
             "provenance": "SANITIZED_ALIAS"},
        ]
        login_lines = ["Locator form = reader.read(page.locator(V1Selectors.LOGIN_FORM), V1Selectors.LOGIN_FORM);"]
        login_lines += ["Locator submit = form.locator(V1Selectors.LOGIN_BUTTON);"]
        login_lines += ["reader.fill(form.locator(V1Selectors.USERNAME), V1Selectors.USERNAME, config.username());"]
        login_lines += ["reader.fill(form.locator(V1Selectors.PASSWORD), V1Selectors.PASSWORD, config.password());"]
        packet = {"status": "COMPLETE", "sourceRevision": "rev", "manifestSha256": "a" * 64,
                  "digest": "b" * 64, "items": [
            {"id": "c1", "kind": "SNAPSHOT", "status": "OK", "data": {
                "observation": "failure", "selectorTokens": selectors}},
            {"id": "c2", "kind": "SOURCE", "status": "OK", "file": "f-login", "first": 1,
             "last": 4, "digest": "d" * 64, "data": {"role": "FAILURE_REFERENCE", "file": login,
                "range": {"file": "f-login", "first": 1, "last": 4}, "lines": login_lines}},
        ]}
        content, _ = build_prompt({"findings": {"disposition": "FINDINGS"}, "evidence": [],
                                   "sourceFiles": [login, test], "collectedEvidence": packet,
                                   "collectedEvidenceProvenance": {"sourceFiles": {"f-login": login}}}, [], 0, None)
        projected = json.loads(content)
        visible = next(item for item in projected["evidenceOverview"]["collectedEvidence"]
                       if item.get("kind") == "SNAPSHOT")
        visible_tokens = {item["token"] for item in visible["selectorTokens"]}
        self.assertTrue({"sign-in-form", "sign-in-username", "sign-in-password", "submit-login"}.issubset(visible_tokens))
        self.assertNotIn("ngwi-alias-" + "a" * 32, visible_tokens)
        self.assertEqual(1, visible["selectorTokenSummary"]["sanitizedAliasCount"])
        self.assertTrue(visible["selectorTokenSummary"]["truncated"])
        response = asyncio.run(RepairFixture().complete("offline", "instructions", content, None, 1600))
        action = json.loads(response.text)["action"]
        self.assertEqual("EDIT_SOURCE", action["tool"])
        source = "\n".join(action["arguments"]["lines"])
        for selector in ("sign-in-form", "sign-in-username", "sign-in-password", "submit-login"):
            self.assertIn("#" + selector, source)
        self.assertNotIn("ngwi-alias-", source)

    def test_coding_fixture_uses_collector_source_excerpt_without_search_tool_turns(self):
        login = {"id": "f-login", "path": "bank/src/main/java/MockBankLogin.java", "digest": "d" * 64,
                 "sdk": False, "editable": True}
        test = {"id": "f-test", "path": "bank/src/test/java/LoginIT.java", "digest": "e" * 64,
                "sdk": False, "editable": True}
        login_lines = ["line" for _ in range(15)]
        login_lines[0] = "page.locator(V1Selectors.LOGIN_FORM);"
        login_lines[1] = "form.locator(V1Selectors.LOGIN_BUTTON);"
        login_lines[2] = "form.locator(V1Selectors.USERNAME);"
        login_lines[3] = "form.locator(V1Selectors.PASSWORD);"
        test_lines = ["void v2ReportsMissingV1LoginForm() throws Exception {", '    setLayout("v2");',
                      "    assertFailure(failure, FailureReason.SELECTOR_MISMATCH, \"#loginForm\");"]

        def source_turn(evidence, file, first, lines, role):
            span = {"file": file["id"], "first": first, "last": first + len(lines) - 1}
            return {"step": 0, "action": {"tool": "READ_SOURCE", "arguments": span},
                    "receipt": {"id": evidence, "status": "OK", "sourceRanges": [span],
                                "data": {"file": file, "range": span, "role": role, "lines": lines}}}

        evidence = [
            {"step": 0, "action": {"tool": "SNAPSHOT", "arguments": {"id": "anchor"}},
             "receipt": {"id": "c2", "status": "OK", "sourceRanges": [], "data": {
                 "selectorTokens": [{"token": "sign-in-form", "tag": "form", "attribute": "id",
                                     "provenance": "TRUSTED_LITERAL"}]}}},
            source_turn("c4", login, 120, login_lines, "FAILURE_REFERENCE"),
            source_turn("c5", test, 90, test_lines, "RELATED_TEST"),
        ]
        packet = {"status": "COMPLETE", "sourceRevision": "rev", "manifestSha256": "a" * 64,
                  "digest": "b" * 64, "items": []}
        content, _ = build_prompt({"findings": {"disposition": "FINDINGS"}, "evidence": evidence,
                                   "sourceFiles": [login, test], "collectedEvidence": packet}, [], 0, None)
        response = asyncio.run(RepairFixture().complete("offline", "instructions", content, None, 1600))
        self.assertEqual("EDIT_SOURCE", json.loads(response.text)["action"]["tool"])

    def test_collector_test_excerpt_survives_coding_prompt(self):
        span = {"file": "f-test", "first": 40, "last": 42}
        file = {"id": "f-test", "path": "bank/src/test/java/OperationTest.java", "digest": "c" * 64,
                "sdk": False, "editable": True}
        lines = ["@Test", "void verifiesFailureBehavior() {", "    assertFailure(expected);" ]
        evidence = {"step": 0, "action": {"tool": "READ_SOURCE", "arguments": span},
                    "receipt": {"id": "c3", "status": "OK", "sourceRanges": [span],
                                "data": {"file": file, "range": span, "role": "RELATED_TEST", "lines": lines}}}
        packet = {"status": "COMPLETE", "sourceRevision": "rev", "manifestSha256": "a" * 64,
                  "digest": "b" * 64, "items": [{"id": "c3", "kind": "SOURCE", "status": "OK",
                      "file": "f-test", "first": 40, "last": 42, "digest": "c" * 64,
                      "data": {"role": "RELATED_TEST", "file": file, "range": span, "lines": lines}}]}
        content, _ = build_prompt({"findings": {"disposition": "FINDINGS"}, "evidence": [evidence],
                                   "sourceFiles": [file], "collectedEvidence": packet}, [], 0, None)
        context = json.loads(content)
        collected = next(item for item in context["evidenceOverview"]["collectedEvidence"]
                         if item.get("evidence") == "c3")
        self.assertIn("assertFailure", collected["lines"][-1])

    def test_coding_fixture_uses_allocated_collector_packets_without_reacquiring(self):
        login = {"id": "f-login", "path": "bank/src/main/java/Login.java", "digest": "d" * 64,
                 "sdk": False, "editable": True}
        test = {"id": "f-test", "path": "bank/src/test/java/LoginIT.java", "digest": "e" * 64,
                "sdk": False, "editable": True}
        source_line = "Locator form = reader.read(page.locator(V1Selectors.LOGIN_FORM), V1Selectors.LOGIN_FORM);"
        packet = {"status": "COMPLETE", "sourceRevision": "rev", "manifestSha256": "a" * 64,
                  "digest": "b" * 64, "items": [
            {"id": "c2", "kind": "SNAPSHOT", "status": "OK", "data": {
                "selectorTokens": [{"token": "signin", "tag": "form", "attribute": "id",
                                    "provenance": "TRUSTED_LITERAL"}], "observation": "failure"}},
            {"id": "c3", "kind": "SOURCE", "status": "OK", "file": "f-login",
             "first": 124, "last": 124, "digest": "d" * 64, "data": {
                 "role": "FAILURE_REFERENCE", "file": login,
                 "range": {"file": "f-login", "first": 124, "last": 124}, "lines": [source_line]}},
            {"id": "c4", "kind": "SOURCE", "status": "OK", "file": "f-test",
             "first": 40, "last": 42, "digest": "e" * 64, "data": {
                 "role": "RELATED_TEST", "file": test,
                 "range": {"file": "f-test", "first": 40, "last": 42},
                 "lines": ["void v2ReportsMissingV1LoginForm() {", 'setLayout("v2");',
                           "assertFailure(SELECTOR_MISMATCH, \"#loginForm\");"]}},
        ]}
        packet_sources = {"f-login": login, "f-test": test}
        content, _ = build_prompt({"findings": {"disposition": "FINDINGS"}, "evidence": [],
                                   "sourceFiles": [login, test], "collectedEvidence": packet,
                                   "collectedEvidenceProvenance": {"sourceFiles": packet_sources}}, [], 0, None)
        context = json.loads(content)
        action = json.loads(asyncio.run(RepairFixture().complete(
            "offline", "instructions", content, None, 1600)).text)["action"]
        self.assertEqual("EDIT_SOURCE", action["tool"])
        self.assertEqual("f-login", action["arguments"]["file"])
        self.assertEqual("c3", action["arguments"]["evidence"])
        self.assertIn('page.locator(V1Selectors.LOGIN_FORM + ", #signin")',
                      action["arguments"]["lines"][0])
        history = restore_compacted_history(context, "untrustedEvidence")
        ids = {turn["receipt"]["id"] for turn in history}
        self.assertTrue({"c3", "c4"}.issubset(ids))
        self.assertEqual("bank/src/test/java/LoginIT.java",
                         next(turn for turn in history if turn["receipt"]["id"] == "c4")
                         ["receipt"]["data"]["file"]["path"])

    def test_coding_fixture_advances_after_prompted_staged_edit(self):
        login = {"id": "f-login", "path": "bank/src/main/java/Login.java", "digest": "d" * 64,
                 "sdk": False, "editable": True}
        test = {"id": "f-test", "path": "bank/src/test/java/LoginIT.java", "digest": "e" * 64,
                "sdk": False, "editable": True}
        context = {"stagedEdits": [{"file": "f-login", "first": 120, "last": 126,
                                    "evidence": "r-e2", "linesOmittedForContext": 7}],
                   "untrustedEvidence": [
                       {"step": 1, "choice": {"tool": "SNAPSHOT", "arguments": {"id": "anchor"}},
                        "receipt": {"id": "r-e1", "status": "OK", "data": {"selectorTokens": [
                            {"token": "signin", "tag": "form", "attribute": "id",
                             "provenance": "TRUSTED_LITERAL"}]}}},
                       {"step": 2, "choice": {"tool": "READ_SOURCE", "arguments": {
                            "file": "f-login", "first": 120, "lineCount": 7}},
                        "receipt": {"id": "r-e2", "status": "OK", "sourceRanges": [
                            {"file": "f-login", "first": 120, "last": 126}], "data": {
                                "file": login, "range": {"file": "f-login", "first": 120, "last": 126},
                                "lines": ["page.locator(V1Selectors.LOGIN_FORM);"] * 7}}}],
                   "evidenceOverview": {"sourceFiles": [login, test], "trustedSelectorTokens": [
                       {"evidence": "e1", "token": "signin", "tag": "form", "attribute": "id",
                        "provenance": "TRUSTED_LITERAL"}],
                       "snapshots": [{"evidence": "e1", "alsoReturnedBy": ["r-e1"]}]}}
        response = asyncio.run(RepairFixture().complete(
            "offline", "instructions", json.dumps(context), None, 1600))
        decision = json.loads(response.text)["action"]
        self.assertEqual("SEARCH_SOURCE", decision["tool"])
        self.assertEqual(AFFECTED_TEST_LOOKUP, decision["arguments"]["text"])

    def test_coding_fixture_uses_visible_collector_source_when_redundant_read_is_compacted(self):
        span = {"file": "f-login", "first": 118, "last": 137}
        context = {"untrustedEvidence": [
            {"step": 1, "choice": {"tool": "SNAPSHOT", "arguments": {"id": "anchor"}},
             "receipt": {"id": "r-e1", "status": "OK", "data": {"selectorTokens": [
                 {"token": "sign-in-form", "tag": "form", "attribute": "id",
                  "provenance": "TRUSTED_LITERAL"}]}}},
            {"step": 2, "choice": {"tool": "READ_SOURCE", "arguments": {
                "file": "f-login", "first": 118, "lineCount": 20}},
             "receipt": {"id": "r-e2", "status": "OK", "sourceRanges": [span], "data": {}}},
        ], "evidenceOverview": {
            "sourceFileFields": ["id", "path", "digest", "sdk", "editable"],
            "sourceFiles": [["f-login", "bank/src/main/java/Login.java", "d" * 64, False, True]],
            "collectedEvidenceProvenance": {"sourceFiles": {"f-login": {
                "id": "f-login", "path": "bank/src/main/java/Login.java", "digest": "d" * 64,
                "sdk": False, "editable": True}}},
            "collectedEvidence": [{"evidence": "c3", "kind": "SOURCE", "status": "OK",
                "file": "f-login", "first": 124, "last": 124, "role": "FAILURE_REFERENCE",
                "lines": ["Locator form = page.locator(V1Selectors.LOGIN_FORM);"]}]
        }, "stagedEdits": []}
        response = asyncio.run(RepairFixture().complete(
            "offline", "instructions", json.dumps(context), None, 1600))
        action = json.loads(response.text)["action"]
        self.assertEqual("EDIT_SOURCE", action["tool"])
        self.assertEqual("c3", action["arguments"]["evidence"])
        self.assertEqual("f-login", action["arguments"]["file"])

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
        # The compact overview hit is not a receipt-backed discovery result.
        # Search the pinned source explicitly before attempting to read a test.
        self.assertEqual("SEARCH_SOURCE", decision["tool"])
        self.assertEqual("v2ReportsMissingV1LoginForm", decision["arguments"]["text"])

    def test_coding_fixture_does_not_recall_empty_search_or_use_unrelated_hit(self):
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
        # The earlier search was a successful but empty result. An unrelated
        # compacted hit must not cause recall of the empty result or a read of
        # an unverified file; issue a targeted pinned-source search instead.
        self.assertEqual("SEARCH_SOURCE", first["tool"])
        self.assertEqual("v2ReportsMissingV1LoginForm", first["arguments"]["text"])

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
