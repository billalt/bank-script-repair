from dataclasses import dataclass
from datetime import date
from decimal import Decimal
from typing import Literal

from app.account_data import CURRENCY


@dataclass(frozen=True)
class Transaction:
    transaction_id: str
    account_id: str
    transaction_date: date
    description: str
    amount: Decimal
    currency: str
    transaction_type: Literal["DEBIT", "CREDIT"]


TRANSACTIONS = (
    Transaction("TX-001", "acc-001", date(2026, 11, 30), "Salary", Decimal("5000.00"), CURRENCY, "CREDIT"),
    Transaction("TX-002", "acc-001", date(2026, 11, 29), "Supermarket", Decimal("-150.50"), CURRENCY, "DEBIT"),
    Transaction("TX-003", "acc-001", date(2026, 11, 28), "Electricity", Decimal("-120.00"), CURRENCY, "DEBIT"),
    Transaction("TX-004", "acc-001", date(2026, 11, 27), "Restaurant", Decimal("-85.00"), CURRENCY, "DEBIT"),
    Transaction("TX-005", "acc-001", date(2026, 11, 26), "Transfer received", Decimal("500.00"), CURRENCY, "CREDIT"),
    Transaction("TX-006", "acc-002", date(2026, 11, 30), "Monthly savings", Decimal("1000.00"), CURRENCY, "CREDIT"),
    Transaction("TX-007", "acc-002", date(2026, 11, 29), "Interest payment", Decimal("50.00"), CURRENCY, "CREDIT"),
    Transaction("TX-008", "acc-002", date(2026, 11, 28), "Transfer out", Decimal("-300.00"), CURRENCY, "DEBIT"),
    Transaction("TX-009", "acc-002", date(2026, 11, 27), "Deposit", Decimal("2000.00"), CURRENCY, "CREDIT"),
    Transaction("TX-010", "acc-002", date(2026, 11, 26), "Transfer out", Decimal("-250.00"), CURRENCY, "DEBIT"),
)


def transactions_for_account(account_id: str) -> tuple[Transaction, ...]:
    matching = (transaction for transaction in TRANSACTIONS if transaction.account_id == account_id)
    return tuple(sorted(matching, key=lambda transaction: transaction.transaction_date, reverse=True))
