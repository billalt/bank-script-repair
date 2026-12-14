import json
import unittest

from repair_worker.investigation import parse_decision
from repair_worker.investigation import source_citations
from repair_worker.java_repair import INSTRUCTIONS, TOOLS, RepairDecision, build_prompt, prompt
from repair_worker.provider import input_cap
from repair_worker.investigation import INPUT_CAP, CONTEXT_HEADROOM


def turn(step, tool, arguments, data, ranges=()):
    return {"step": step, "action": {"tool": tool, "arguments": arguments},
            "receipt": {"id": f"e{step}", "status": "OK", "data": data, "sourceRanges": list(ranges)}}


class JavaRepairPolicyTest(unittest.TestCase):
    def test_optional_history_uses_budget_after_current_pinned_source(self):
        file = {"id": "f0", "path": "bank/src/main/java/Login.java", "digest": "a" * 64,
                "sdk": False, "editable": True}
        span = {"file": "f0", "first": 20, "last": 21}
        parent = [turn(1, "INCIDENT", {}, {"sourceFiles": [file], "classification": {"category": "LAYOUT"}}),
                  turn(2, "READ_SOURCE", span, {"file": file, "range": span,
                                                  "lines": ["String selector = LOGIN;", "page.locator(selector);"]},
                       [span])]
        findings = {"facts": [{"statement": "The lookup failed.", "evidence": ["e1"]}],
                    "hypotheses": [], "unresolved": [], "plan": []}
        content, report = build_prompt(
            {"findings": findings, "evidence": parent}, [], 0, None,
            historical=[{"id": "prior-repair", "repair": "Advisory selector migration summary."}])
        self.assertIsNotNone(content)
        self.assertLessEqual(report.measured, INPUT_CAP - CONTEXT_HEADROOM)
        envelope = json.loads(content)
        self.assertEqual("Advisory selector migration summary.",
                         envelope["untrustedHistoricalRepairs"][0]["repair"])
        excerpt = envelope["evidenceOverview"]["sourceExcerpts"][0]
        self.assertIn("page.locator(selector);", excerpt["excerpt"])
        self.assertEqual("a" * 64, excerpt["digest"])

    def test_coding_context_keeps_cited_source_before_large_inventory(self):
        files = [{"id": f"f{i}", "path": f"bank/src/main/java/Part{i}.java",
                  "digest": f"{i % 10}" * 64, "sdk": False, "editable": True} for i in range(700)]
        files[0] = {"id": "target", "path": "bank/src/main/java/Login.java",
                    "digest": "a" * 64, "sdk": False, "editable": True}
        span = {"file": "target", "first": 20, "last": 21}
        parent = [turn(1, "INCIDENT", {}, {"sourceFiles": files}),
                  turn(2, "RUN_EVIDENCE", {}, {"events": [{"kind": "LOCATOR_ZERO", "count": 0}],
                                                "failureFrames": [{"line": 20}]}),
                  turn(3, "READ_SOURCE", span, {"file": files[0], "range": span,
                                                   "lines": ["String selector = SELECTORS.LOGIN;",
                                                             "page.locator(selector);"]}, [span]),
                  turn(4, "SNAPSHOT", {"id": "anchor", "offset": 0},
                       {"observation": "anchor", "contentSha256": "c" * 64, "offset": 0, "total": 1,
                        "selectorTokens": [{"token": "signin", "tag": "form", "attribute": "id",
                                            "provenance": "TRUSTED_LITERAL"}]})]
        findings = {"facts": [{"statement": "The runtime lookup returned zero matches.", "evidence": ["e2"]}],
                    "hypotheses": [{"cause": "The selector may no longer match.", "impact": "Login fails.",
                                    "evidence": ["e2"], "counterEvidence": [],
                                    "source": [{"evidence": "e3", **span}]}],
                    "unresolved": [], "plan": [{"change": "Align the lookup with verified evidence.",
                                                 "test": "Test the supported layouts.",
                                                 "source": [{"evidence": "e3", **span}]}]}
        content, report = build_prompt({"findings": findings, "evidence": parent}, [], 0, None)
        self.assertIsNotNone(content)
        self.assertLessEqual(report.measured, INPUT_CAP - CONTEXT_HEADROOM)
        envelope = json.loads(content)
        excerpt, = envelope["evidenceOverview"]["sourceExcerpts"]
        self.assertIn("SELECTORS.LOGIN", excerpt["excerpt"])
        self.assertEqual("TRUSTED_LITERAL", envelope["evidenceOverview"]["trustedSelectorTokens"][0]["provenance"])
        self.assertEqual([{"evidence": "e3", "file": "target", "first": 20, "last": 21}],
                         source_citations(excerpt))
        self.assertLess(len(envelope["evidenceOverview"]["sourceFiles"]), len(files))

    def test_ten_turn_large_parent_and_staged_multi_file_edits_fit_without_losing_provenance(self):
        files = [{"id": f"f{i}", "path": f"bank/src/main/java/Part{i}.java",
                  "digest": f"{i:x}" * 64, "sdk": False, "editable": True} for i in range(8)]
        parent = [turn(1, "INCIDENT", {}, {"sourceFiles": files}),
                  turn(2, "RUN_EVIDENCE", {}, {"events": [{"kind": "MATCH_COUNT", "count": 0}],
                                                   "failureFrames": [{"line": 120}]})]
        for i in range(3):
            span = {"file": f"f{i}", "first": 120 + i, "last": 122 + i}
            parent.append(turn(i + 3, "READ_SOURCE", span,
                               {"file": files[i], "range": span,
                                "lines": [f"public void change{i}() {{", "    verifyEvidence();", "}"]}, [span]))
        findings = {"disposition": "FINDINGS", "facts": [{"statement": "A runtime lookup recorded zero matches.",
                                                                 "evidence": ["e2"]}],
                    "hypotheses": [{"cause": "The lookup contract may have changed.",
                                    "impact": "The operation can fail.", "evidence": ["e2"],
                                    "counterEvidence": [], "source": [{"evidence": "e3", "file": "f0",
                                                                          "first": 120, "last": 122}]}],
                    "unresolved": [], "plan": [{"change": "Update the verified callers.",
                                                    "test": "Check the affected script and tests.",
                                                    "source": [{"evidence": "e3", "file": "f0",
                                                                "first": 120, "last": 122}]}]}
        current = [turn(1, "READ_SOURCE", {"file": "f3", "first": 130, "last": 131},
                        {"file": files[3], "range": {"file": "f3", "first": 130, "last": 131},
                         "lines": ["void update() {", "}" ]}, [{"file": "f3", "first": 130, "last": 131}]),
                   turn(2, "EDIT_SOURCE", {"file": "f3", "first": 130, "last": 131,
                                           "evidence": "r-e1", "lines": ["void update() {", "    verify();", "}"]},
                        {"staged": True}),
                   turn(3, "READ_SOURCE", {"file": "f4", "first": 140, "last": 141},
                        {"file": files[4], "range": {"file": "f4", "first": 140, "last": 141},
                         "lines": ["void test() {", "}" ]}, [{"file": "f4", "first": 140, "last": 141}]),
                   turn(4, "EDIT_SOURCE", {"file": "f4", "first": 140, "last": 141,
                                           "evidence": "r-e3", "lines": ["void test() {", "    assertTrue(valid());", "}"]},
                        {"staged": True})]
        for step in range(5, 11):
            current.append(turn(step, "SNAPSHOT", {"id": "anchor", "offset": 0},
                                {"sanitizedHtml": "<main>" + "x" * 3000,
                                 "contentSha256": "b" * 64, "observation": "failure", "offset": 0,
                                 "total": 3007}))
        content, report = build_prompt({"findings": findings, "evidence": parent}, current, 10, None,
                                       historical=[{"id": "history-large", "repair": "advisory " + "x" * 6000}])
        self.assertIsNotNone(content)
        self.assertLessEqual(report.measured, INPUT_CAP - CONTEXT_HEADROOM)
        envelope = json.loads(content)
        self.assertEqual(findings, envelope["acceptedInvestigation"])
        self.assertEqual(2, len(envelope["stagedEdits"]))
        self.assertEqual({"f0", "f1", "f2", "f3", "f4", "f5", "f6", "f7"},
                         {row[0] for row in envelope["evidenceOverview"]["sourceFiles"]})
        self.assertIn("0" * 64, json.dumps(envelope["evidenceOverview"]["sourceFiles"]))

    def test_ten_turn_large_receipts_keep_cited_source_and_headroom(self):
        file = {"id": "f0", "path": "bank-scripts/mock/src/main/java/Login.java",
                "digest": "a" * 64, "bytes": 9000, "sdk": False, "editable": True}
        span = {"file": "f0", "first": 120, "last": 124}
        parent = [
            turn(1, "INCIDENT", {}, {"sourceFiles": [file], "classification": {"category": "LAYOUT"}}),
            turn(2, "RUN_EVIDENCE", {}, {"events": [{"kind": "MATCH_COUNT", "count": 0}],
                                               "failureFrames": [{"site": "SCRIPT_ENTRY", "line": 121}]}),
            turn(3, "READ_SOURCE", span, {"file": file, "range": span,
                                           "lines": ["public class Login {", "  void submit() {",
                                                     "    String selector = SELECTORS.LOGIN;",
                                                     "    page.locator(selector).click();", "  }"]}, [span]),
        ]
        findings = {"facts": [{"statement": "The run recorded zero matches.", "evidence": ["e2"]}],
                    "hypotheses": [{"cause": "A lookup may have changed.", "impact": "Login may fail.",
                                    "evidence": ["e2"], "counterEvidence": [],
                                    "source": [{"evidence": "e3", **span}]}],
                    "unresolved": [], "plan": [{"change": "Inspect the verified lookup.",
                                                   "test": "Check both supported layouts.",
                                                   "source": [{"evidence": "e3", **span}]}]}
        current = [turn(step, "SNAPSHOT", {"id": "anchor", "offset": 0},
                        {"sanitizedHtml": "<main>" + "x" * 3900, "contentSha256": "b" * 64,
                         "observation": "failure anchor", "offset": 0, "total": 3907})
                   for step in range(1, 10)]
        content = prompt({"findings": findings, "evidence": parent}, current, 9, None)
        self.assertIsNotNone(content)
        measured = input_cap(INSTRUCTIONS, content, RepairDecision)
        self.assertLessEqual(measured, INPUT_CAP - CONTEXT_HEADROOM)
        self.assertGreaterEqual(INPUT_CAP - measured, CONTEXT_HEADROOM)
        envelope = json.loads(content)
        excerpt = next(item for item in envelope["evidenceOverview"]["sourceExcerpts"]
                       if item["file"] == "f0")
        overview = envelope["evidenceOverview"]
        files = [dict(zip(overview["sourceFileFields"], row, strict=True)) for row in overview["sourceFiles"]]
        self.assertEqual("a" * 64, next(item["digest"] for item in files if item["id"] == "f0"))
        self.assertIn("SELECTORS.LOGIN", excerpt["excerpt"])
        self.assertIn({"evidence": "e3", "file": "f0", "first": 120, "last": 124},
                      source_citations(excerpt))

    def test_source_inventory_growth_compacts_excerpts_without_exceeding_context_cap(self):
        files, history = [], []
        for index in range(8):
            test = index % 2 == 1
            path = ("bank-scripts/mock-bank-v1/src/test/java/local/bankscriptrepair/" if test else
                    "bank-scripts/mock-bank-v1/src/main/java/local/bankscriptrepair/") + f"pkg/Code{index}.java"
            file = {"id": f"f{index}", "path": path, "digest": f"{index:x}" * 64,
                    "bytes": 1400, "sdk": False, "editable": True}
            files.append(file)
        history.append(turn(1, "INCIDENT", {}, {"classification": {"category": "LAYOUT_CANDIDATE"},
                                                 "sourceFiles": files}))
        history.append(turn(2, "RUN_EVIDENCE", {"offset": 0},
                            {"events": [{"kind": "MATCH_COUNT", "count": 0}],
                             "failureFrames": [{"site": "SCRIPT_ENTRY", "line": 104}],
                             "truncated": False, "snapshotsOmitted": False}))
        history.append(turn(3, "SNAPSHOT", {"id": "anchor", "offset": 0},
                            {"observation": "anchor", "contentSha256": "a" * 64, "offset": 0,
                             "total": 1500, "sanitizedHtml": "<form>" + "x" * 1490,
                             "selectorTokens": [{"tag": "form", "attribute": "id", "token": "signin",
                                                 "provenance": "TRUSTED_LITERAL"}]}))
        step = 4
        for index, file in enumerate(files[:7]):
            first = 100 + index
            span = {"file": file["id"], "first": first, "last": first}
            history.append(turn(step, "READ_SOURCE", span,
                                {"file": file, "range": span, "lines": [f"line{index} " + "x" * 1390]}, [span]))
            step += 1
        findings = {"facts": [{"statement": "Observed failure evidence." * 5, "evidence": ["e2"]}],
                    "hypotheses": [{"cause": "A plausible cause." * 12, "impact": "Affected operation." * 12,
                                    "evidence": ["e2"], "counterEvidence": [],
                                    "source": [{"evidence": "e4", "file": "f0", "first": 104, "last": 104}]}],
                    "unresolved": [], "plan": [{"change": "Update the implementation." * 12,
                                                   "test": "Check the preserved contract." * 12,
                                                   "source": [{"evidence": "e4", "file": "f0", "first": 104,
                                                               "last": 104}]}]}
        active_read = {"file": "f0", "first": 120, "last": 121}
        current = [
            turn(1, "SNAPSHOT", {"id": "anchor", "offset": 0},
                 {"sanitizedHtml": "<form>" + "x" * 1490, "selectorTokens": []}),
            turn(2, "READ_SOURCE", active_read,
                 {"file": files[0], "range": active_read, "lines": ["selector();", "submit();"]}, [active_read]),
            turn(3, "EDIT_SOURCE", {**active_read, "evidence": "r-e2", "lines": ["revised();"]},
                 {"staged": True}),
            turn(4, "SEARCH_SOURCE", {"text": "old selector", "offset": 0},
                 {"files": files, "hits": [{"file": "f1", "first": 140, "last": 140}]}),
            turn(5, "READ_SOURCE", {"file": "f1", "first": 140, "last": 147},
                 {"file": files[1], "range": {"file": "f1", "first": 140, "last": 147},
                  "lines": ["v2ReportsMissingV1LoginForm", 'setLayout("v2");', "",
                            "BankScriptException failure = assertThrows(",
                            "    () -> login.login(config(DEMO_PASSWORD)));", "",
                            'assertFailure(failure, FailureReason.SELECTOR_MISMATCH, "#loginForm");', ""]},
                 [{"file": "f1", "first": 140, "last": 147}]),
        ]
        content = prompt({"findings": findings, "evidence": history}, current, 5, None)
        self.assertIsNotNone(content)
        self.assertLessEqual(input_cap(INSTRUCTIONS, content, RepairDecision), INPUT_CAP - CONTEXT_HEADROOM)
        context = json.loads(content)
        excerpts = context["evidenceOverview"]["sourceExcerpts"]
        self.assertLessEqual(len(json.dumps(context["evidenceOverview"])), INPUT_CAP)
        self.assertTrue(all(all(key in item for key in ("evidence", "file", "first", "last"))
                             for item in excerpts))
        self.assertTrue(any(source_citations(item) for item in excerpts))
        self.assertTrue(all(isinstance(item.get("digest"), str) and len(item["digest"]) == 64
                            for item in excerpts))
        targeted_test = next(item for item in excerpts if item["evidence"] == "r-e5")
        for marker in ("v2ReportsMissingV1LoginForm", 'setLayout("v2")', "assertThrows(",
                       "FailureReason.SELECTOR_MISMATCH", "#loginForm"):
            self.assertIn(marker, targeted_test["excerpt"])
        self.assertEqual(1, len(context["stagedEdits"]))

    def test_separates_investigation_and_repair_references_when_trimming(self):
        read = {"file": "f0", "first": 2, "last": 4}
        investigation = {"findings": {"plan": [{"test": "Verify the complete result."}]}, "evidence": [
            turn(i, "SNAPSHOT", {"id": "anchor", "offset": i * 1500}, {"sanitizedHtml": "x" * 1500})
            for i in range(1, 10)
        ]}
        current = [
            turn(1, "READ_SOURCE", read, {"lines": ["    return result;"]}, [read]),
            turn(2, "EDIT_SOURCE", {"file": "f0", "first": 3, "last": 3, "evidence": "r-e1",
                                    "lines": ["    record(result);", "    return result;"]}, {"staged": True}),
        ]
        content = prompt(investigation, current, 3, {"diagnostic": "REPAIR_EDIT_INVALID", "remainingAttempts": 1})
        self.assertLessEqual(input_cap(INSTRUCTIONS, content, RepairDecision), 16000)
        result = json.loads(content)
        self.assertNotIn("data", result["untrustedEvidence"][0])
        self.assertEqual("r-e1", source_citations(result["evidenceOverview"]["sourceExcerpts"][0])[0]["evidence"])
        self.assertIn("e1", {turn["evidence"] for turn in result["untrustedEvidence"]})
        self.assertNotIn("r-e2", {turn["evidence"] for turn in result["untrustedEvidence"]})
        self.assertEqual("    record(result);", result["stagedEdits"][0]["lines"][0])
        self.assertEqual(1, result["decisionCorrection"]["remainingAttempts"])
        self.assertEqual("e1", current[0]["receipt"]["id"])

    def test_review_surfaces_related_tests_and_live_expectations_after_staging(self):
        source = {"id": "f0", "path": "module/src/main/java/Status.java", "sdk": False}
        test = {"id": "f1", "path": "module/src/test/java/StatusTest.java", "sdk": False}
        unread = {"id": "f2", "path": "src/test/java/OtherTest.java", "sdk": False}
        investigation = {
            "findings": {},
            "evidence": [
                turn(1, "INCIDENT", {}, {"sourceFiles": [source, test, unread]}),
                *[turn(i, "SNAPSHOT", {"id": "anchor", "offset": i * 1500},
                       {"sanitizedHtml": "x" * 1500}) for i in range(2, 10)],
            ],
        }

        def read(step, file, first, *lines):
            span = {"file": file["id"], "first": first, "last": first + len(lines) - 1}
            return turn(step, "READ_SOURCE", span, {"file": file, "range": span, "lines": lines}, [span])

        def edit(step, file, first, evidence, *lines):
            args = {"file": file["id"], "first": first, "last": first, "evidence": evidence, "lines": list(lines)}
            return turn(step, "EDIT_SOURCE", args, {"staged": True})

        current = [
            read(1, source, 11, '    return "older status";', '    return "retired status";'),
            read(2, test, 4, '    assertEquals("retired status", status());',
                 '    assertNotEquals("older status", status());'),
            edit(3, source, 12, "r-e1", '    return "current status";'),
        ]
        result = json.loads(prompt(investigation, current, 3, None))
        review = result["candidateReview"]
        self.assertEqual([{"file": "f1", "read": True, "edited": False},
                          {"file": "f2", "read": False, "edited": False}],
                         review["testFiles"])
        self.assertEqual([{"file": "f1", "line": 4, "literal": '"retired status"', "evidence": "r-e2"}],
                         review["remainingReferencesToRemovedLiterals"])
        self.assertEqual("r-e1", result["untrustedEvidence"][0]["evidence"])
        self.assertNotIn("receipt", result["untrustedEvidence"][0])

        current.append(edit(4, test, 4, "r-e2", '    assertEquals("current status", status());'))
        review = json.loads(prompt(investigation, current, 4, None))["candidateReview"]
        self.assertTrue(review["testFiles"][0]["edited"])
        self.assertEqual([], review["remainingReferencesToRemovedLiterals"])

    def test_review_keeps_an_old_literal_when_a_staged_test_still_references_it(self):
        source = {"id": "f0", "path": "src/main/java/Format.java"}
        test = {"id": "f1", "path": "src/test/java/FormatTest.java"}
        source_range = {"file": "f0", "first": 1, "last": 1}
        test_range = {"file": "f1", "first": 1, "last": 1}
        current = [
            turn(1, "READ_SOURCE", source_range,
                 {"file": source, "range": source_range, "lines": ['return "old";']}, [source_range]),
            turn(2, "READ_SOURCE", test_range,
                 {"file": test, "range": test_range, "lines": ['assertEquals("old", value());']}, [test_range]),
            turn(3, "EDIT_SOURCE", {**source_range, "evidence": "r-e1", "lines": ['return "new";']}, {"staged": True}),
            turn(4, "EDIT_SOURCE", {**test_range, "evidence": "r-e2",
                                    "lines": ['assertNotEquals("old", value());']}, {"staged": True}),
        ]
        review = json.loads(prompt({"findings": {}, "evidence": []}, current, 4, None))["candidateReview"]
        self.assertEqual('"old"', review["remainingReferencesToRemovedLiterals"][0]["literal"])
        self.assertTrue(review["testFiles"][0]["edited"])

    def test_only_accepts_typed_repairs_to_source_handles(self):
        def parse(tool, **arguments):
            return parse_decision(json.dumps({"action": {"tool": tool, "arguments": arguments}}), RepairDecision, TOOLS)

        self.assertEqual((None, "TOOL_DECISION_INVALID"), parse("SHELL", command="fixture"))
        self.assertEqual((None, "TOOL_DECISION_INVALID"), parse("SUBMIT_FINDINGS", disposition="FINDINGS"))
        edit = {"first": 4, "last": 4, "evidence": "e2", "lines": ["        if (next == null) return result;",
                                                                 "        result.addAll(next);"]}
        self.assertEqual((None, "OUTPUT_SCHEMA_INVALID"), parse("EDIT_SOURCE", file="../Bank.java", **edit))
        self.assertEqual("EDIT_SOURCE", parse("EDIT_SOURCE", file="f2", **edit)[0]["tool"])
