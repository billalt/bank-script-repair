from dataclasses import FrozenInstanceError
from datetime import date
from decimal import Decimal

import pytest

from app import transaction_data
from app.transaction_data import TRANSACTIONS, transactions_for_account


@pytest.mark.parametrize(
    ("account_id", "expected"),
    [
        (
            "acc-001",
            [
                ("TX-001", "Salary", "5000.00", "CREDIT"),
                ("TX-002", "Supermarket", "-150.50", "DEBIT"),
                ("TX-003", "Electricity", "-120.00", "DEBIT"),
                ("TX-004", "Restaurant", "-85.00", "DEBIT"),
                ("TX-005", "Transfer received", "500.00", "CREDIT"),
            ],
        ),
        (
            "acc-002",
            [
                ("TX-006", "Monthly savings", "1000.00", "CREDIT"),
                ("TX-007", "Interest payment", "50.00", "CREDIT"),
                ("TX-008", "Transfer out", "-300.00", "DEBIT"),
                ("TX-009", "Deposit", "2000.00", "CREDIT"),
                ("TX-010", "Transfer out", "-250.00", "DEBIT"),
            ],
        ),
    ],
)
def test_transactions_for_account(account_id: str, expected: list[tuple[str, str, str, str]]) -> None:
    records = transactions_for_account(account_id)
    assert len(records) == 5

    for day, record, (transaction_id, description, amount, transaction_type) in zip(
        range(30, 25, -1), records, expected, strict=True
    ):
        assert record.account_id == account_id
        assert record.transaction_id == transaction_id
        assert record.transaction_date == date(2026, 11, day)
        assert record.description == description
        assert isinstance(record.amount, Decimal)
        assert record.amount == Decimal(amount)
        assert record.transaction_type == transaction_type
        assert record.currency == "USD"


def test_transactions_are_sorted_independently_of_fixture_order(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(transaction_data, "TRANSACTIONS", TRANSACTIONS[::-1])

    assert [record.transaction_id for record in transactions_for_account("acc-001")] == [
        "TX-001", "TX-002", "TX-003", "TX-004", "TX-005",
    ]


def test_transaction_records_are_immutable() -> None:
    with pytest.raises(FrozenInstanceError):
        setattr(TRANSACTIONS[0], "amount", Decimal("0.00"))
