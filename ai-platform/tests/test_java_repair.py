import json
import unittest
from repair_worker.investigation import parse_decision
from repair_worker.investigation import repeated_successful_request
from repair_worker.investigation import source_citations
from repair_worker.java_repair import INSTRUCTIONS, TOOLS, RepairDecision, build_prompt, prompt, reuse_source_ranges, _repair_core
from repair_worker.provider import input_cap
from repair_worker.investigation import INPUT_CAP, CONTEXT_HEADROOM


def turn(step, tool, arguments, data, ranges=()):
    return {"step": step, "action": {"tool": tool, "arguments": arguments},
            "receipt": {"id": f"e{step}", "status": "OK", "data": data, "sourceRanges": list(ranges)}}


class JavaRepairPolicyTest(unittest.TestCase):
    def test_overlapping_reads_dispatch_only_uncovered_lines(self):
        def read(first, last):
            return {"tool": "READ_SOURCE", "arguments": {"file": "f0", "first": first, "last": last}}
        result = {"tool": "READ_SOURCE", "arguments": read(10, 20)["arguments"], "status": "OK",
                  "sourceRanges": [{"file": "f0", "first": 10, "last": 16}], "data": {}}
        history = [turn(1, "REQUEST_REPAIR_EVIDENCE", {"requests": [read(10, 20)]}, {"results": [result]})]
        repair = {"evidence": []}
        action = {"tool": "REQUEST_REPAIR_EVIDENCE", "arguments": {"requests": [read(7, 19), read(15, 21)]}}
        normalized, diagnostic = reuse_source_ranges(action, history, repair)
        self.assertIsNone(diagnostic)
        self.assertEqual([read(7, 9), read(17, 19), read(20, 21)], normalized["arguments"]["requests"])
        action["arguments"]["requests"] = [read(11, 16)]
        self.assertEqual((None, "REPAIR_DUPLICATE_REQUEST"), reuse_source_ranges(action, history, repair))

    def test_core_merges_overlapping_reads_and_preserves_both_citations(self):
        file = {"id": "f0", "digest": "a" * 64}
        receipts = []
        for index, first in enumerate((4, 5), start=1):
            span = {"file": "f0", "first": first, "last": first + 2}
            read = turn(0, "READ_SOURCE", span, {"file": file, "range": span,
                        "coreLines": [first, first + 1, first + 2],
                        "lines": [f"line {n}" for n in range(first, first + 3)]}, [span])
            read["receipt"]["id"] = f"p{index}"
            receipts.append(read)
        excerpt, = _repair_core(receipts)
        self.assertEqual([[n, f"line {n}"] for n in range(4, 8)], excerpt["visibleLines"])
        self.assertEqual([{"evidence": "p1", "file": "f0", "first": 4, "last": 6},
                          {"evidence": "p2", "file": "f0", "first": 5, "last": 7}], source_citations(excerpt))
        self.assertEqual(file["digest"], excerpt["digest"])

    def test_prepared_source_and_runtime_fit_before_optional_history(self):
        files = [{"id": f"f{index}", "path": f"bank/src/{'test' if index == 2 else 'main'}/java/Part{index}.java",
                  "digest": "d" * 64, "sdk": False, "editable": index != 1} for index in range(3)]
        reads = []
        for index, (file, first, role) in enumerate([
            (files[0], 21, "CITED_DECLARATION"), (files[1], 1, "CITED_DECLARATION"),
            (files[2], 35, "CITED_DECLARATION"), (files[2], 81, "AFFECTED_TEST_BEHAVIOR"),
            (files[2], 70, "AFFECTED_TEST_BRANCH"),
        ], start=1):
            span = {"file": file["id"], "first": first, "last": first + 7}
            read = turn(0, "READ_SOURCE", span, {"file": file, "range": span, "role": role,
                "anchorFirst": first, "anchorLast": first, "editable": file["editable"],
                "lines": [f"    verifyPart{index}();" + " " * 52] * 8}, [span])
            read["receipt"]["id"] = f"p{index}"
            reads.append(read)
        zero = {"kind": "MATCH_COUNT", "count": 0, "sequence": 4, "document": 1}
        scope = {"operation": "LOGIN", "failureClassification": "SELECTOR_MISMATCH", "affectedTests": ["f2"],
                 "preservedBehavior": ["Authenticate only recognized credentials."],
                 "negativeTests": ["Reject invalid credentials."]}
        repair = {"findings": {"disposition": "FINDINGS", "facts": [
                    {"statement": "A bounded observation. " + "x" * 260, "evidence": ["c1"]} for _ in range(5)],
                    "plan": [{"change": "Use a verified form.", "test": "Run both layouts.",
                              "source": [{"file": "f0", "first": 21, "last": 21, "evidence": "c2"}]}]},
                  "evidence": [], "sourceFiles": files,
                  "taskPackage": {"repairSpecification": scope, "additionalEvidence": reads,
                                  "currentForms": [], "baselineForms": []},
                  "collectedEvidence": {"items": [{"id": "c1", "kind": "RUNTIME", "status": "OK",
                       "data": {"failureKind": "SCRIPT_FAILURE", "frames": [],
                                "events": [{"kind": "NAVIGATION_OK", "detail": "x" * 1000}] * 12 + [zero]}}]}}
        content, report = build_prompt(repair, [], 0, None,
                                       historical=[{"id": str(i), "repair": "x" * 200} for i in range(20)])
        self.assertIsNotNone(content)
        view = json.loads(content)["evidenceOverview"]
        self.assertEqual(["p1", "p2", "p3", "p4", "p5"], [item["evidence"] for item in view["sourceExcerpts"]])
        runtime = next(item for item in view["collectedEvidence"] if item["evidence"] == "c1")
        self.assertEqual([zero], runtime["runtime"]["events"])
        self.assertLessEqual(report.measured, INPUT_CAP - CONTEXT_HEADROOM)

    def test_latest_successful_batch_is_visible_under_prepared_prompt_pressure(self):
        files = [{"id": f"f{i}", "path": f"bank/src/main/java/Part{i}.java", "digest": "d" * 64,
                  "sdk": False, "editable": True} for i in range(5)]
        prepared, results = [], []
        for index, file in enumerate(files, start=1):
            rng = {"file": file["id"], "first": 5, "last": 13}
            data = {"file": file, "range": rng, "role": "CITED_DECLARATION", "editable": True,
                    "anchorFirst": 5, "anchorLast": 5, "lines": ["    checkOld();" + " " * 45] * 9}
            source = turn(0, "READ_SOURCE", rng, data, [rng])
            source["receipt"]["id"] = f"p{index}"
            prepared.append(source)
            if index <= 3:
                new = {"file": file["id"], "first": 80, "last": 89}
                results.append({"tool": "READ_SOURCE", "arguments": new, "status": "OK",
                    "sourceRanges": [new], "data": {"file": file, "range": new,
                                                   "lines": [f"    checkFresh{index}();" + " " * 55] * 10}})
        batch = turn(1, "REQUEST_REPAIR_EVIDENCE", {"requests": []}, {"results": results})
        repair = {"findings": {"facts": [{"statement": "Observed failure. " + "x" * 290, "evidence": ["c1"]}] * 5},
                  "evidence": [], "sourceFiles": files,
                  "taskPackage": {"additionalEvidence": prepared, "currentForms": [], "baselineForms": [],
                      "repairSpecification": {"operation": "LOGIN", "failureClassification": "SELECTOR_MISMATCH",
                                              "affectedTests": [], "preservedBehavior": [], "negativeTests": []}},
                  "collectedEvidence": {"items": [{"id": "c1", "kind": "RUNTIME", "status": "OK",
                                                   "data": {"failureKind": "SCRIPT_FAILURE"}}]}}
        content, report = build_prompt(repair, [batch], 1, None)
        self.assertIsNotNone(content)
        view = json.loads(content)["evidenceOverview"]
        self.assertEqual(["OK", "OK", "OK"], [request["status"] for request in view["evidenceRequests"]])
        for index in range(1, 4):
            self.assertTrue(any(f"checkFresh{index}" in row["excerpt"] and row["evidence"] == "r-e1"
                                for row in view["sourceExcerpts"]))
        self.assertLessEqual(report.measured, INPUT_CAP - CONTEXT_HEADROOM)

    def test_search_receipts_and_test_inventory_survive_coding_context_allocation(self):
        search = turn(1, "SEARCH_SOURCE", {"text": "sampleTest", "offset": 0},
                     {"hits": [{"file": "f-test", "first": 24, "last": 24}]})
        repair = {"findings": {"disposition": "FINDINGS"}, "evidence": [], "sourceFiles": [
            {"id": "f-main", "path": "bank/src/main/java/Login.java", "digest": "a" * 64,
             "sdk": False, "editable": True},
            {"id": "f-test", "path": "bank/src/test/java/LoginIT.java", "digest": "b" * 64,
             "sdk": False, "editable": True}],
            "collectedEvidence": {"status": "COMPLETE", "sourceRevision": "rev",
                "manifestSha256": "c" * 64, "digest": "d" * 64, "items": []}}
        content, report = build_prompt(repair, [search], 1, None)
        context = json.loads(content)
        self.assertIn({"evidence": "r-e1", "file": "f-test", "first": 24, "last": 24},
                      context["evidenceOverview"]["sourceHits"])
        fields = context["evidenceOverview"]["sourceFileFields"]
        source_files = [dict(zip(fields, row, strict=True)) for row in context["evidenceOverview"]["sourceFiles"]]
        self.assertTrue(any(file["path"].endswith("/src/test/java/LoginIT.java") for file in source_files))
        self.assertLessEqual(report.measured, INPUT_CAP - CONTEXT_HEADROOM)
        duplicate = {"tool": "SEARCH_SOURCE", "arguments": {"text": "sampleTest", "offset": 0}}
        self.assertEqual("e1", repeated_successful_request(duplicate, [search]))

    def test_coding_agent_reuses_pinned_collector_source_and_receipt_id(self):
        span = {"file": "f0", "first": 12, "last": 13}
        packet = {"status": "COMPLETE", "sourceRevision": "rev", "manifestSha256": "a" * 64,
                  "digest": "b" * 64, "items": [{"id": "c2", "kind": "SOURCE", "status": "OK",
                    "file": "f0", "first": 12, "last": 13, "digest": "c" * 64,
                    "data": {"role": "FAILURE_REFERENCE", "file": {"id": "f0", "path": "bank/src/main/java/Login.java",
                    "sdk": False, "editable": True}, "range": span,
                    "lines": ["String selector = LOGIN_FORM;", "page.locator(selector);"]}}]}
        evidence = [turn(1, "READ_SOURCE", span, {"file": {"id": "f0", "path": "bank/src/main/java/Login.java",
                    "digest": "c" * 64, "sdk": False, "editable": True}, "range": span,
                    "lines": packet["items"][0]["data"]["lines"]}, [span])]
        evidence[0]["receipt"]["id"] = "c2"
        content, report = build_prompt({"findings": {"disposition": "FINDINGS"}, "evidence": evidence,
                                        "collectedEvidence": packet}, [], 0, None)
        envelope = json.loads(content)
        collected = next(item for item in envelope["evidenceOverview"]["collectedEvidence"]
                         if item["evidence"] == "c2")
        self.assertIn("LOGIN_FORM", "\n".join(collected["lines"]))
        self.assertEqual("c2", collected["evidence"])
        self.assertLessEqual(report.measured, INPUT_CAP - CONTEXT_HEADROOM)
        edit = '{"action":{"tool":"EDIT_SOURCE","arguments":{"file":"f0","first":12,"last":13,' \
               '"evidence":"c2","lines":["String selector = LOGIN_FORM;","page.locator(selector);"]}}}'
        from repair_worker.java_repair import parse_decision as parse_coding
        parsed, diagnostic = parse_coding(edit, allow_legacy_fixture=True)
        self.assertIsNone(diagnostic)
        self.assertEqual("c2", parsed["arguments"]["evidence"])

    def test_related_test_excerpt_gets_context_priority_and_keeps_collector_citation(self):
        span = {"file": "f-test", "first": 40, "last": 42}
        lines = ["@Test", "void verifiesFailureBehavior() {", "    assertFailure(expected);" ]
        file = {"id": "f-test", "path": "bank/src/test/java/OperationTest.java", "digest": "c" * 64,
                "sdk": False, "editable": True}
        packet_item = {"id": "c3", "kind": "SOURCE", "status": "OK", "file": "f-test",
                       "first": 40, "last": 42, "digest": "c" * 64,
                       "data": {"role": "RELATED_TEST", "file": file, "range": span, "lines": lines}}
        evidence = turn(0, "READ_SOURCE", span, {"file": file, "range": span,
                                                   "role": "RELATED_TEST", "lines": lines}, [span])
        evidence["receipt"]["id"] = "c3"
        packet = {"status": "COMPLETE", "sourceRevision": "rev", "manifestSha256": "a" * 64,
                  "digest": "b" * 64, "items": [packet_item]}
        noise, inventory = [], [file]
        for index in range(10):
            other = {"id": f"f-other{index}", "path": f"bank/src/main/java/Other{index}.java",
                     "digest": str(index) * 64, "sdk": False, "editable": True}
            inventory.append(other)
            other_span = {"file": other["id"], "first": 1, "last": 1}
            noise.append(turn(index + 1, "READ_SOURCE", other_span,
                              {"file": other, "range": other_span, "role": "REFERENCED_SOURCE",
                               "lines": ["// unrelated " + ("x" * 700)]}, [other_span]))
        content, report = build_prompt({"findings": {"disposition": "FINDINGS"}, "evidence": [*noise, evidence],
                                        "sourceFiles": inventory, "collectedEvidence": packet}, [], 0, None)
        context = json.loads(content)
        collected = next(item for item in context["evidenceOverview"]["collectedEvidence"]
                         if item["evidence"] == "c3")
        self.assertIn("assertFailure", "\n".join(collected["lines"]))
        self.assertEqual("RELATED_TEST", collected["role"])
        self.assertLessEqual(report.measured, INPUT_CAP - CONTEXT_HEADROOM)

    def test_optional_history_uses_budget_after_current_pinned_source(self):
        file = {"id": "f0", "path": "bank/src/main/java/Login.java", "digest": "a" * 64,
                "sdk": False, "editable": True}
        span = {"file": "f0", "first": 20, "last": 21}
        parent = [turn(1, "INCIDENT", {}, {"sourceFiles": [file], "classification": {"category": "LAYOUT"}}),
                  turn(2, "READ_SOURCE", span, {"file": file, "range": span,
                    "lines": ["String selector = LOGIN;", "page.locator(selector);"]}, [span])]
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

    def test_staged_edit_pointer_survives_pressure_before_optional_inventory(self):
        files = [{"id": f"f{i}", "path": f"bank/src/main/java/Part{i}.java",
                  "digest": f"{i % 10}" * 64, "sdk": False, "editable": True} for i in range(900)]
        login = {"id": "login", "path": "bank/src/main/java/Login.java", "digest": "a" * 64,
                 "sdk": False, "editable": True}
        files[0] = login
        span = {"file": "login", "first": 20, "last": 21}
        source = turn(1, "READ_SOURCE", span, {"file": login, "range": span,
                    "lines": ["String selector = LOGIN;", "page.locator(selector);"]}, [span])
        edit = {"step": 2, "action": {"tool": "EDIT_SOURCE", "arguments": {
                    "file": "login", "first": 20, "last": 21, "evidence": "e1",
                    "lines": ["x" * 500 for _ in range(36)]}},
                "receipt": {"id": "e2", "status": "OK", "data": {}}}
        content, report = build_prompt({"findings": {"disposition": "FINDINGS"}, "evidence": [source],
                                        "sourceFiles": files, "collectedEvidence": {"status": "COMPLETE",
                                        "sourceRevision": "rev", "manifestSha256": "c" * 64,
                                        "digest": "d" * 64, "items": []}}, [edit], 2, None)
        context = json.loads(content)
        self.assertEqual("login", context["stagedEdits"][0]["file"])
        self.assertEqual(20, context["stagedEdits"][0]["first"])
        self.assertEqual("e1", context["stagedEdits"][0]["evidence"])
        self.assertIn("linesOmittedForContext", context["stagedEdits"][0])
        self.assertLessEqual(report.measured, INPUT_CAP - CONTEXT_HEADROOM)

    def test_recalled_current_source_keeps_both_receipt_id_forms_ahead_of_catalog(self):
        file = {"id": "f0", "path": "bank/src/main/java/Login.java", "digest": "a" * 64,
                "sdk": False, "editable": True}
        lines = [f"SOURCE_LINE_{index}" for index in range(20)]
        span = {"file": "f0", "first": 100, "last": 119}
        source = turn(1, "READ_SOURCE", {"file": "f0", "first": 100, "last": 119},
                      {"file": file, "range": span, "lines": lines}, [span])
        source["receipt"]["id"] = "e1"
        recall = turn(1, "RECALL_EVIDENCE", {"evidence": "r-e1"}, {"recalledEvidence": "e1"})
        inventory = [file] + [{"id": f"f{i}", "path": f"bank/src/main/java/Part{i}.java",
                               "digest": f"{i % 10}" * 64, "sdk": False, "editable": True}
                              for i in range(1, 350)]
        findings = {"disposition": "FINDINGS", "facts": [], "hypotheses": [], "unresolved": [], "plan": []}
        content, report = build_prompt({"findings": findings,
                                        "evidence": [turn(0, "INCIDENT", {}, {"sourceFiles": inventory}), source]},
                                       [recall], 2, None)
        self.assertIsNotNone(content)
        self.assertLessEqual(report.measured, INPUT_CAP - CONTEXT_HEADROOM)
        envelope = json.loads(content)
        excerpt = next(item for item in envelope["evidenceOverview"]["sourceExcerpts"]
                       if item.get("file") == "f0")
        self.assertTrue(all(f"SOURCE_LINE_{index}" in excerpt["excerpt"] for index in range(20)))
        self.assertEqual([{"evidence": "e1", "file": "f0", "first": 100, "last": 119}],
                         source_citations(excerpt))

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
        staged_pointer, = result["stagedEdits"]
        self.assertEqual({"file": "f0", "first": 3, "last": 3, "evidence": "r-e1",
                          "linesOmittedForContext": 2}, staged_pointer)
        details = result["evidenceOverview"]["stagedEditDetails"]
        self.assertTrue(not details or details[0]["lines"][0] == "    record(result);")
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
        from repair_worker.java_repair import parse_decision as parse_coding
        def parse(tool, **arguments):
            if tool == "PATCH":
                body = {"result": {"decision": "PATCH", "summary": "repair", "evidence": ["c1"],
                                    "edits": [arguments]}}
            else:
                body = {"result": {"decision": "NEEDS_MORE_EVIDENCE", "question": "inspect source",
                                    "requests": [{"tool": "READ_SOURCE", "arguments": arguments}]}}
            return parse_coding(json.dumps(body))

        self.assertEqual((None, "REPAIR_EVIDENCE_ARGUMENT_INVALID"), parse("SHELL", command="fixture"))
        self.assertEqual((None, "REPAIR_EVIDENCE_ARGUMENT_INVALID"), parse("SUBMIT_FINDINGS", disposition="FINDINGS"))
        edit = {"first": 4, "last": 4, "evidence": "e2", "lines": ["        if (next == null) return result;",
                                                                 "        result.addAll(next);"]}
        self.assertEqual((None, "REPAIR_EVIDENCE_ARGUMENT_INVALID"), parse("READ_SOURCE", file="../Bank.java", **edit))
        invalid_patch = {"file": "../Bank.java", **edit}
        self.assertEqual((None, "OUTPUT_SCHEMA_INVALID"), parse("PATCH", **invalid_patch))
        self.assertEqual((None, "REPAIR_AUTHORIZATION_DENIED"), parse("PATCH", file="f8", **edit))
        valid_patch = {"file": "f2", **edit}
        self.assertEqual("SUBMIT_PATCH", parse("PATCH", **valid_patch)[0]["tool"])

    def test_phase_specific_patch_contract_and_bounded_evidence_batches(self):
        from repair_worker.java_repair import parse_decision as parse_coding
        patch = {"result": {"decision": "PATCH", "summary": "Fix verified locator", "evidence": ["c2"],
                            "edits": [{"file": "f0", "first": 12, "last": 12, "evidence": "c3",
                                       "lines": ["page.locator(selector);"]}]}}
        action, diagnostic = parse_coding(json.dumps(patch))
        self.assertIsNone(diagnostic)
        self.assertEqual("SUBMIT_PATCH", action["tool"])
        self.assertEqual("c3", action["arguments"]["edits"][0]["evidence"])
        request = {"result": {"decision": "NEEDS_MORE_EVIDENCE", "question": "verify caller and test",
                               "requests": [
                                   {"tool": "READ_SOURCE", "arguments": {"file": "f31", "first": 12, "lineCount": 4}},
                                   {"tool": "SEARCH_SOURCE", "arguments": {"text": "submitAction", "offset": 0}},
                               ]}}
        batch, diagnostic = parse_coding(json.dumps(request))
        self.assertIsNone(diagnostic)
        self.assertEqual("REQUEST_REPAIR_EVIDENCE", batch["tool"])
        self.assertEqual(2, len(batch["arguments"]["requests"]))
        self.assertEqual({"file": "f31", "first": 12, "last": 15},
                         batch["arguments"]["requests"][0]["arguments"])
        request["result"]["requests"].append(request["result"]["requests"][0])
        self.assertEqual("REPAIR_DUPLICATE_REQUEST", parse_coding(json.dumps(request))[1])
        self.assertEqual("OUTPUT_SCHEMA_INVALID", parse_coding('{"action":{"tool":"EDIT_SOURCE"}}')[1])

    def test_live_evidence_actions_require_the_selected_tools_arguments(self):
        from repair_worker.java_repair import parse_decision

        arguments = {
            "READ_SOURCE": {"file": "f8", "first": 30, "lineCount": 20},
            "READ_SDK": {"file": "f31", "first": 65535, "lineCount": 1},
            "SEARCH_SOURCE": {"text": "example", "offset": 0},
            "RESOLVE_SOURCE": {"symbol": "Bank.login", "fromFile": "f30"},
            "SNAPSHOT": {"id": "anchor", "offset": 0},
            "COMPARE": {},
        }

        def parse(tool, args):
            return parse_decision(json.dumps({"result": {"decision": "NEEDS_MORE_EVIDENCE", "question": "Check evidence",
                                      "requests": [{"tool": tool, "arguments": args}]}}))

        for tool, own in arguments.items():
            self.assertIsNone(parse(tool, own)[1], tool)
            for other, args in arguments.items():
                if other != tool and {tool, other} != {"READ_SOURCE", "READ_SDK"}:
                    self.assertEqual((None, "REPAIR_EVIDENCE_ARGUMENT_INVALID"), parse(tool, args), (tool, other))
        for args in ({"file": "f8", "first": 1, "last": 21}, {"file": "f8", "first": 20, "last": 1},
                     {"file": "f8", "first": 1, "lineCount": 21}, {"file": "f8", "first": 65535, "lineCount": 2}):
            self.assertEqual((None, "REPAIR_EVIDENCE_ARGUMENT_INVALID"), parse("READ_SOURCE", args))
        self.assertEqual((None, "REPAIR_AUTHORIZATION_DENIED"), parse("EDIT_SOURCE", {}))

    def test_batched_source_receipt_is_visible_with_exact_citation_range(self):
        from repair_worker.java_repair import _expand_evidence_batches
        receipt = {"id": "e2", "status": "OK", "data": {"results": [{
            "tool": "READ_SOURCE", "status": "OK", "arguments": {"file": "f0", "first": 12, "last": 13},
            "data": {"file": {"id": "f0", "path": "bank/src/main/java/Login.java", "digest": "a" * 64,
                               "sdk": False, "editable": True}, "range": {"file": "f0", "first": 12, "last": 13},
                     "lines": ["String selector = LOGIN_FORM;", "page.locator(selector);"]},
            "sourceRanges": [{"file": "f0", "first": 12, "last": 13}]}]}}
        turns = [{"step": 2, "choice": {"tool": "REQUEST_REPAIR_EVIDENCE", "arguments": {"question": "inspect"}},
                  "receipt": receipt}]
        expanded = _expand_evidence_batches(turns)
        self.assertEqual("READ_SOURCE", expanded[0]["choice"]["tool"])
        self.assertEqual("String selector = LOGIN_FORM;", expanded[0]["receipt"]["data"]["lines"][0])
        self.assertEqual({"file": "f0", "first": 12, "last": 13}, expanded[0]["receipt"]["sourceRanges"][0])

    def test_failed_batch_children_remain_visible_without_becoming_successful_duplicates(self):
        from repair_worker.java_repair import _expand_evidence_batches
        from repair_worker.investigation import evidence_overview
        receipt = {"id": "e2", "status": "OK", "data": {"results": [{
            "tool": "READ_SOURCE", "status": "MISSING", "arguments": {"file": "f31", "first": 1, "last": 1},
            "data": {}, "sourceRanges": []}]}}
        batch = {"step": 2, "action": {"tool": "REQUEST_REPAIR_EVIDENCE", "arguments": {"question": "inspect"}},
                 "receipt": receipt}
        expanded = _expand_evidence_batches([batch])
        overview = evidence_overview([], turns=expanded)
        self.assertEqual([{"evidence": "e2", "resultIndex": 1, "tool": "READ_SOURCE",
                           "arguments": {"file": "f31", "first": 1, "last": 1}, "status": "MISSING"}],
                         overview["evidenceRequests"])
        self.assertEqual([], overview["repeatedSuccessfulRequests"])
        repair = {"findings": {"disposition": "FINDINGS"}, "evidence": [], "sourceFiles": [],
                  "collectedEvidence": {"status": "COMPLETE", "sourceRevision": "rev",
                                        "manifestSha256": "a" * 64, "digest": "b" * 64, "items": []}}
        content, report = build_prompt(repair, [batch], 1, None)
        envelope = json.loads(content)
        request_status = envelope["evidenceOverview"]["evidenceRequests"]
        self.assertEqual("MISSING", request_status[0]["status"])
        self.assertLessEqual(report.measured, INPUT_CAP - CONTEXT_HEADROOM)
