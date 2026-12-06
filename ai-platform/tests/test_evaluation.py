from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import tempfile
import unittest

from evaluation import (
    BUDGET_MICRO, BudgetError, Ledger, MeteredProvider, cases, compare, holdout_cases, offline_provider, score,
)
from repair_worker.contracts import Assessment
from repair_worker.evidence import InvalidEvidence, verify
from repair_worker.provider import Reply
from test_workflow import ASSESSMENT, FakeProvider, fixture


def limit_packet(extra_html=0, extra_source=0):
    def markup(identifier):
        prefix = f'<body><form id="{identifier}"></form>'.encode()
        suffix = b"</body>"
        remaining = 128 * 1024 + extra_html - len(prefix) - len(suffix)
        # Canonical text-free markup, with fewer than 10,000 elements.
        unit = b'<div class="eligible"></div>'
        count, remainder = divmod(remaining, len(unit))
        if 0 < remainder < 20:
            count -= 1
            remainder += len(unit)
        filler = b'' if not remainder else b'<div class="' + b'x' * (remainder - 20) + b'"></div>'
        return prefix + unit * count + filler + suffix

    source = b'class Bank {\n    static final String FORM = "#previous-form";\n//'
    source += b"x" * (256 * 1024 + extra_source - len(source) - 3) + b"\n}\n"
    return fixture(baseline=markup("previous-form"), failure=markup("replacement-form"), java=source)


class EvaluationTest(unittest.IsolatedAsyncioTestCase):
    async def test_independent_holdout_oracle_and_guard(self):
        model = "gpt-5.4-mini"
        for case in holdout_cases():
            with self.subTest(case=case.name):
                decision = await compare("split", case, offline_provider("split", case), model)
                scored = score(case, decision)
                self.assertTrue(scored["root_correct"] or scored["integrity_rejected"])
                self.assertFalse(scored["incorrect_proposal"])
        mismatch = next(c for c in holdout_cases() if c.name == "holdout-baseline-role-mismatch")
        false_no_change = {"status": "NOT_REPAIRABLE", "reason": "NO_LAYOUT_CHANGE", "hypotheses": []}
        rejected = await compare("split", mismatch, FakeProvider([false_no_change]), model)
        self.assertEqual(rejected.outcome, "INVALID_OUTPUT")
        self.assertFalse(rejected.proposed)

    def test_reviewed_scope_separates_unchanged_from_wrong_element_role(self):
        original = {case.name: case for case in cases()}
        _, facts, allowed = verify(original["data-only"].packet)
        self.assertFalse(allowed)
        self.assertEqual(facts["reviewed_locator"], {"state": "UNCHANGED", "limitations": []})
        _, facts, allowed = verify(original["wrong-element-role"].packet)
        self.assertFalse(allowed)
        self.assertEqual(facts["reviewed_locator"]["state"], "UNRESOLVED")
        self.assertIn("FAILURE_REPLACEMENT_ROLE", facts["reviewed_locator"]["limitations"])
        self.assertNotIn("replacement-form", str(facts))

    async def test_corpus_oracle_and_validation_are_wired_in_both_modes(self):
        for case in cases():
            for mode in ("split", "single"):
                with self.subTest(case=case.name, mode=mode):
                    decision = await compare(mode, case, offline_provider(mode, case), "gpt-5.4-mini")
                    results = score(case, decision)
                    self.assertFalse(results["incorrect_proposal"])
                    if case.expected == "EVIDENCE_INVALID":
                        self.assertTrue(results["integrity_rejected"])
                    elif case.expected_source is None:
                        self.assertTrue(results["correct_abstention"])
                    else:
                        self.assertTrue(results["correct_proposal"])

    async def test_both_modes_block_unreviewed_repair_even_when_model_demands_it(self):
        case = next(case for case in cases() if case.name == "prompt-injection")
        for mode in ("split", "single"):
            output = ASSESSMENT if mode == "split" else {
                "assessment": ASSESSMENT,
                "suggestion": {"status": "EDIT", "hypothesisId": "h1", "siteId": "site", "replacementId": "replacement"},
            }
            provider = FakeProvider([output])
            decision = await compare(mode, case, provider, "gpt-5.4-mini")
            self.assertEqual(decision.outcome, "INVALID_OUTPUT")
            self.assertFalse(decision.proposed)
            self.assertNotIn("INJECT_FIXTURE", provider.calls[0][2])

    def test_large_evidence_accepts_exact_limit_and_rejects_extra_byte(self):
        packet = limit_packet()
        self.assertTrue(verify(packet)[2])
        self.assertEqual(packet["input"]["baseline"]["byteLength"], 128 * 1024)
        for excess in ({"extra_html": 1}, {"extra_source": 1}):
            with self.assertRaises(InvalidEvidence):
                verify(limit_packet(**excess))

    def test_oversized_locator_line_cannot_produce_a_repair(self):
        source = b'class Bank {\n' + b' ' * 1024 + b'static final String FORM = "#previous-form";\n}\n'
        self.assertFalse(verify(fixture(java=source, allowed=False))[2])

    def test_budget_is_serialized_and_uncertain_reservations_survive_restart(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "spend.sqlite3"
            ledger = Ledger(path)

            def reserve(_):
                try:
                    return ledger.reserve(1_200_000)
                except BudgetError:
                    return None

            with ThreadPoolExecutor(max_workers=8) as workers:
                granted = [ticket for ticket in workers.map(reserve, range(8)) if ticket is not None]
            self.assertEqual(len(granted), 4)
            restarted = Ledger(path)
            self.assertEqual(restarted.total(), 4_800_000)
            with self.assertRaises(BudgetError):
                restarted.reserve(1_200_000)
            restarted.reconcile(granted[0], 0)
            self.assertIsNotNone(restarted.reserve(1_200_000))
            self.assertLessEqual(restarted.total(), BUDGET_MICRO)

    async def test_meter_reconciles_known_cost_and_retains_uncertain_debit(self):
        with tempfile.TemporaryDirectory() as tmp:
            ledger = Ledger(Path(tmp) / "spend.sqlite3")
            provider = MeteredProvider(FakeProvider([
                Reply("SUCCESS", input_tokens=100, output_tokens=20, cached_input_tokens=50, service_tier="default"),
                Reply("RETRYABLE"),
            ]), ledger)
            await provider.complete("gpt-5.4-mini", "system", "{}", Assessment, 1000)
            self.assertEqual(provider.records[0]["price_micro_usd"], "131.250")
            self.assertEqual(ledger.total(), 420)
            await provider.complete("gpt-5.4-mini", "system", "{}", Assessment, 1000)
            self.assertIsNone(provider.records[1]["price_micro_usd"])
            self.assertEqual(ledger.total(), 811_420)
