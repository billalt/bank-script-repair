from dataclasses import FrozenInstanceError
from decimal import Decimal

import pytest

from app.account_data import ACCOUNTS, TOTAL_BALANCE, Account


def test_synthetic_accounts_and_total() -> None:
    assert ACCOUNTS == (
        Account("acc-001", "10000001", "Checking", Decimal("8450.50"), "USD"),
        Account("acc-002", "10000002", "Savings", Decimal("24500.00"), "USD"),
    )
    assert all(isinstance(account.balance, Decimal) for account in ACCOUNTS)
    assert isinstance(TOTAL_BALANCE, Decimal)
    assert TOTAL_BALANCE == Decimal("32950.50")


def test_synthetic_accounts_are_immutable() -> None:
    with pytest.raises(FrozenInstanceError):
        setattr(ACCOUNTS[0], "balance", Decimal("0.00"))
