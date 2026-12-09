"""Offline-only comparison plan. This module never provisions jobs or calls a provider."""

import argparse
import json
from decimal import Decimal
from pathlib import Path

from repair_worker.investigation import INPUT_CAP, MAX_TURNS, OUTPUT_CAP
from repair_worker.worker import strict_object


DEVELOPMENT = Path(__file__).with_name("investigation_eval") / "development_v2"
PAIRED_CASES = ("D01", "D07", "D11", "D12")
MODELS = {
    # USD per million tokens. Cache writes replace the ordinary input rate.
    "gpt-5.4-mini": (Decimal("0.75"), Decimal("0.075"), Decimal("0.75"), Decimal("4.50"), 24_000),
    "gpt-6.2-sol": (Decimal("2.00"), Decimal("0.10"), Decimal("2.50"), Decimal("10.00"), 56_000),
}
MAX_EVALUATION_CALLS = 200
MAX_EVALUATION_RESERVATION = 4_800_000


def load_development(filename):
    return json.loads((DEVELOPMENT / filename).read_text(), object_pairs_hook=strict_object)


def paired_fixtures():
    fixtures = load_development("fixtures.json")
    return {case: fixtures[case] for case in PAIRED_CASES}


def usage_usd(model, inputs, outputs, cached=0, cache_writes=0):
    rate, cached_rate, write_rate, output_rate, _ = MODELS[model]
    if (any(type(n) is not int or n < 0 for n in (inputs, outputs, cached, cache_writes))
            or cached + cache_writes > inputs):
        raise ValueError("Invalid provider usage")
    return ((inputs - cached - cache_writes) * rate + cached * cached_rate + cache_writes * write_rate
            + outputs * output_rate) / 1_000_000


def plan(prior_calls, prior_reserved):
    if any(type(n) is not int or n < 0 for n in (prior_calls, prior_reserved)):
        raise ValueError("Invalid historical ledger totals")
    calls_per_arm = len(PAIRED_CASES) * MAX_TURNS
    arms = []
    maximum_usage = Decimal(0)
    reservations = 0
    for model, (input_rate, _, write_rate, _, reserve) in MODELS.items():
        uncached = usage_usd(model, calls_per_arm * INPUT_CAP, calls_per_arm * OUTPUT_CAP)
        maximum = usage_usd(model, calls_per_arm * INPUT_CAP, calls_per_arm * OUTPUT_CAP,
                            cache_writes=calls_per_arm * INPUT_CAP if write_rate > input_rate else 0)
        maximum_usage += maximum
        reservations += calls_per_arm * reserve
        arms.append({"model": model, "maxCalls": calls_per_arm, "maxUsageWithoutCacheWritesUsd": str(uncached),
                     "maxUsageIncludingCacheWritesUsd": str(maximum), "reservationMicrodollars": calls_per_arm * reserve})
    calls = calls_per_arm * len(arms)
    if prior_calls + calls > MAX_EVALUATION_CALLS or prior_reserved + reservations > MAX_EVALUATION_RESERVATION:
        raise ValueError("Paired comparison exceeds the remaining cumulative ledger allowance")
    return {"cases": list(PAIRED_CASES), "reasoningEffort": "low", "maxCallsPerJob": MAX_TURNS,
            "maxCalls": calls, "maxUsageUsd": str(maximum_usage), "reservationMicrodollars": reservations,
            "cumulativeMaxCalls": prior_calls + calls, "cumulativeReservationMicrodollars": prior_reserved + reservations,
            "arms": arms}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--fixtures", action="store_true", help="Export only the unlabeled paired development fixtures")
    parser.add_argument("--ledger", type=Path, help="Export of the authoritative reconciliation ledger")
    args = parser.parse_args()
    if args.fixtures:
        print(json.dumps(paired_fixtures(), indent=2))
        return
    if args.ledger is None:
        parser.error("a reconciled ledger export is required to calculate remaining budget")
    ledger = json.loads(args.ledger.read_text(), object_pairs_hook=strict_object)
    turns = [turn for job in ledger["jobs"] for turn in job["turns"] or []]
    reservations = [turn["cost_micro"] for turn in turns]
    if any(type(cost) is not int or cost <= 0 for cost in reservations):
        parser.error("ledger contains an invalid reservation debit")
    print(json.dumps(plan(len(turns), sum(reservations)), indent=2))


if __name__ == "__main__":
    main()
