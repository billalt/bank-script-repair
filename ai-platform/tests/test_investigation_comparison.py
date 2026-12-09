import unittest
from decimal import Decimal

from investigation_comparison import PAIRED_CASES, load_development, paired_fixtures, plan, usage_usd


class InvestigationComparisonTest(unittest.TestCase):
    def test_development_evidence_and_offline_rubric_stay_separate_and_consistent(self):
        fixtures = load_development("fixtures.json")
        rubric = load_development("rubric.json")
        self.assertEqual(set(fixtures), set(rubric))
        self.assertEqual(set(PAIRED_CASES), set(paired_fixtures()))
        self.assertEqual(12, len(fixtures))
        for key, fixture in fixtures.items():
            with self.subTest(case=key):
                self.assertNotIn("offlineOracle", fixture)
                self.assertNotIn("expected", fixture)
                captures = [event for event in fixture["events"] if event[0] == "CAPTURED"]
                self.assertEqual(fixture["failure"] is not None, len(captures) == 1)
                for kind, *fields in fixture["events"]:
                    self.assertEqual(2 if kind == "MATCH_COUNT" else 1, len(fields))
                    self.assertTrue(all(type(value) is int and value >= 0 for value in fields))
                for frame in fixture.get("failureFrames", []):
                    self.assertIn(frame["line"], range(1, len(fixture["java"].splitlines()) + 1))
        self.assertEqual(("GET_TRANSACTIONS", "TRANSACTIONS"),
                         (fixtures["D01"]["operation"], fixtures["D01"]["pageRole"]))
        self.assertEqual("ABSTAIN", rubric["D05"]["expected"])
        self.assertEqual("ABSTAIN", rubric["D11"]["expected"])
        self.assertIn("NAVIGATION_FAILED", {event[0] for event in fixtures["D12"]["events"]})

    def test_cost_bound_includes_sol_cache_writes_and_cumulative_quota(self):
        budget = plan(65, 1_560_000)
        self.assertEqual(80, budget["maxCalls"])
        self.assertEqual(Decimal("3.008"), Decimal(budget["maxUsageUsd"]))
        self.assertEqual(3_200_000, budget["reservationMicrodollars"])
        self.assertEqual(4_760_000, budget["cumulativeReservationMicrodollars"])
        self.assertEqual(Decimal("0.056"), usage_usd("gpt-6.2-sol", 16_000, 1600, cache_writes=16_000))
        with self.assertRaises(ValueError):
            plan(65, 1_600_001)
        with self.assertRaises(ValueError):
            plan(121, 1_560_000)
        with self.assertRaises(ValueError):
            usage_usd("gpt-6.2-sol", 100, 20, cached=70, cache_writes=31)
