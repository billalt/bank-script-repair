import asyncio
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import demo
from demo_models import InvestigationFixture
from repair_worker.investigation import EvidenceDecision, parse_decision


class DemoTest(unittest.TestCase):
    def test_offline_source_read_uses_verified_search_result_and_tool_schema(self):
        evidence = [{"choice": {"tool": tool}, "receipt": {"status": "OK", "data": {}}}
                    for tool in ("INCIDENT", "RUN_EVIDENCE", "SNAPSHOT", "SEARCH_SOURCE")]
        bounds = {"file": "f2", "first": 73, "last": 73}
        evidence[-1]["receipt"]["data"] = {"hits": [bounds]}
        reply = asyncio.run(InvestigationFixture().complete(
            "fake", "", json.dumps({"untrustedToolHistory": evidence}), EvidenceDecision, 1400))
        self.assertEqual(({"tool": "READ_SOURCE", "arguments": bounds}, None),
                         parse_decision(reply.text, EvidenceDecision))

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
