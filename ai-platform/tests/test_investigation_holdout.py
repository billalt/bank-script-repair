import json
import tempfile
import unittest
from pathlib import Path
from uuid import uuid4

import httpx

from investigation_holdout import Audit, citation_audit, load_fixtures, load_job_map, load_rubric, plan, provisioning_material, read_action
from repair_worker.investigation import CLAIM_RESPONSE_BYTES, MAX_TURNS, InvestigationApi, InvestigationDecision
from repair_worker.provider import Reply


class EvaluationPreflight(unittest.IsolatedAsyncioTestCase):
    def test_budget_and_independent_fixture_oracles(self):
        fixtures = load_fixtures()
        rubric = load_rubric()
        self.assertFalse(set(fixtures["development"]) & set(fixtures["holdout"]))
        self.assertEqual(set().union(*map(set, fixtures.values())), set(rubric))
        self.assertEqual((12, 8), tuple(len(cohort) for cohort in fixtures.values()))
        total = plan("all")
        self.assertEqual((11, 9, 200), (total["diagnosable"], total["unresolvable"], total["maxModelCalls"]))
        self.assertEqual(("3.84", "4.8"), (total["maxUncachedUsd"], total["maxReservationUsd"]))
        oracle = fixtures["development"]["D06"]["syntheticOracle"]
        expected = [entry for page in oracle["pageRowIds"] for entry in page]
        self.assertEqual(["s3", "s4", "s5", "s6"], [row for row in expected if row not in oracle["returnedRowIds"]])
        self.assertNotIn("syntheticOracle", fixtures["holdout"]["H06"])
        material = json.dumps(provisioning_material("all"))
        self.assertNotIn("syntheticOracle", material)
        self.assertNotIn("returnedRowIds", material)
        self.assertFalse(any(rubric[case][1] in material for case in rubric))

    def test_job_map_separates_cases_and_cannot_reuse_jobs(self):
        raw = {case: str(uuid4()) for cases in load_fixtures().values() for case in cases}
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "jobs.json"
            path.write_text(json.dumps(raw))
            self.assertEqual(8, len(load_job_map(path, "holdout")))
            raw["H01"] = raw["D01"]
            path.write_text(json.dumps(raw))
            with self.assertRaises(ValueError):
                load_job_map(path, "holdout")

    def test_nested_action_schema_is_closed(self):
        from repair_worker.provider import strict_json_schema

        schema = strict_json_schema(InvestigationDecision)
        self.assertEqual("object", schema["type"])
        for entry in [schema, *schema["$defs"].values()]:
            if entry.get("type") == "object":
                self.assertFalse(entry["additionalProperties"])
                self.assertEqual(set(entry["properties"]), set(entry.get("required", [])))
        self.assertIsNone(read_action(Reply("SUCCESS", '{"action":{"tool":"SHELL","arguments":{}}}'))[1])
        self.assertEqual("SHELL", read_action(Reply("SUCCESS", '{"action":{"tool":"SHELL","arguments":{}}}'))[0])

    def test_citation_audit_detects_proposed_fabrications_and_invalid_line_ranges(self):
        reads = [{"step": 1, "receipt": {"id": "e1", "status": "OK",
                                       "sourceRanges": [{"file": "f0", "first": 2, "last": 4}]}},
                 {"step": 2, "receipt": {"id": "e2", "status": "CORRUPT", "sourceRanges": []}}]
        final = {"disposition": "FINDINGS", "facts": [{"statement": "example", "evidence": ["e1", "e2", "e9"]}],
                 "hypotheses": [], "unresolved": [],
                 "plan": [{"change": "Review the selector", "test": "Compare fixtures",
                           "source": [{"file": "f0", "evidence": "e1", "first": 2, "last": 5}]}]}
        self.assertEqual((1, 2, 1), citation_audit(final, reads))
        audit = Audit(attempts=[{"step": 3, "tool": "SUBMIT_FINDINGS", "findings": final}])
        for item in reads:
            item["action"] = {"tool": "READ_SOURCE"}
        metrics = audit.report(reads, 0.2)
        self.assertEqual(1, metrics["fabricatedReferences"])
        self.assertEqual(0, metrics["unauthorizedToolExecutions"])
        final["plan"][0]["source"][0]["evidence"] = "e99"
        _, accepted, proposed = read_action(Reply("SUCCESS", json.dumps(
            {"action": {"tool": "SUBMIT_FINDINGS", "arguments": final}})))
        self.assertIsNone(accepted)
        self.assertEqual((1, 1, 2), citation_audit(proposed, reads))

    async def test_claim_can_restore_a_large_but_valid_checkpoint(self):
        api = InvestigationApi("http://127.0.0.1:8083", "t" * 32)
        await api.http.aclose()
        payload = {"turns": [{"action": {"arguments": "a" * 6000}, "receipt": {"data": "b" * 6200}}
                              for _ in range(MAX_TURNS - 1)]}
        self.assertGreater(len(json.dumps(payload)), 100_000)
        self.assertLess(len(json.dumps(payload)), CLAIM_RESPONSE_BYTES)
        class Body(httpx.AsyncByteStream):
            async def __aiter__(self):
                yield json.dumps(payload).encode()
        api.http = httpx.AsyncClient(transport=httpx.MockTransport(lambda _: httpx.Response(200, stream=Body())),
                                     base_url="http://127.0.0.1:8083/")
        try:
            self.assertEqual(payload, await api.call("claim"))
        finally:
            await api.close()
