import json
import unittest

from repair_worker.investigation import parse_decision
from repair_worker.java_repair import INSTRUCTIONS, TOOLS, RepairDecision, prompt
from repair_worker.provider import input_cap
from repair_worker.investigation import INPUT_CAP, CONTEXT_HEADROOM


def turn(step, tool, arguments, data, ranges=()):
    return {"step": step, "action": {"tool": tool, "arguments": arguments},
            "receipt": {"id": f"e{step}", "status": "OK", "data": data, "sourceRanges": list(ranges)}}


class JavaRepairPolicyTest(unittest.TestCase):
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
        self.assertEqual("a" * 64, next(item["digest"] for item in envelope["evidenceOverview"]["sourceFiles"]
                                         if item["id"] == "f0"))
        self.assertIn("SELECTORS.LOGIN", excerpt["excerpt"])
        self.assertIn({"evidence": "e3", "file": "f0", "first": 120, "last": 124},
                      envelope["citationGuide"]["sourceRanges"])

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
        self.assertFalse(any(isinstance(value, list) and not value
                             for value in context["evidenceOverview"].values()))
        self.assertTrue(any("excerpt" not in item for item in excerpts))
        self.assertTrue(all(all(key in item for key in ("evidence", "file", "first", "last"))
                             for item in excerpts))
        self.assertTrue(any(item.get("excerptTruncated") for item in excerpts))
        shortened = next(item for item in excerpts if item.get("excerptTruncated") and item.get("visibleRanges"))
        self.assertEqual(f"{int(shortened['file'][1:]):x}" * 64,
                         next(file["digest"] for file in context["evidenceOverview"]["sourceFiles"]
                              if file["id"] == shortened["file"]))
        targeted_test = next(item for item in excerpts if item["evidence"] == "r-e5")
        for marker in ("v2ReportsMissingV1LoginForm", 'setLayout("v2")', "assertThrows(",
                       "FailureReason.SELECTOR_MISMATCH", "#loginForm"):
            self.assertIn(marker, targeted_test["excerpt"])
        span = {"evidence": shortened["evidence"], "file": shortened["file"],
                **shortened["visibleRanges"][0]}
        self.assertIn(span, context["citationGuide"]["sourceRanges"])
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
        self.assertEqual("OMITTED_FOR_CONTEXT_LIMIT", result["untrustedEvidence"][0]["receipt"]["data"]["excerpt"])
        self.assertEqual("r-e1", result["citationGuide"]["sourceRanges"][0]["evidence"])
        self.assertIn("e1", result["citationGuide"]["runtimeIds"])
        self.assertNotIn("r-e2", result["citationGuide"]["evidenceIds"])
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
        self.assertEqual("OMITTED_FOR_CONTEXT_LIMIT", result["untrustedEvidence"][0]["receipt"]["data"]["excerpt"])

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
