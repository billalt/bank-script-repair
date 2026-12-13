import asyncio
import json
import unittest

from demo_models import InvestigationFixture


class DemoModelsTest(unittest.TestCase):
    def test_investigation_fixture_uses_compacted_evidence_history(self):
        compact_history = [
            {"step": 1, "tool": "INCIDENT", "evidence": "e1", "status": "OK"},
            {"step": 2, "tool": "RUN_EVIDENCE", "evidence": "e2", "status": "OK"},
            {"step": 3, "tool": "READ_SOURCE", "evidence": "e3", "status": "OK"},
            {"step": 4, "tool": "SEARCH_SOURCE", "evidence": "e4", "status": "OK"},
            {"step": 5, "tool": "READ_SOURCE", "evidence": "e5", "status": "OK"},
        ]
        source_files = [
            {"id": "f0", "path": "bank/MockBankV1Script.java", "sdk": False},
            {"id": "f1", "path": "bank/MockBankV1Login.java", "sdk": False},
        ]
        context = {
            "untrustedToolHistory": compact_history,
            "evidenceOverview": {
                "incident": {"classification": {"category": "SELECTOR_MISMATCH"}},
                "sourceFiles": source_files,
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


if __name__ == "__main__":
    unittest.main()
