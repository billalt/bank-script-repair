from dataclasses import dataclass
from decimal import Decimal


@dataclass(frozen=True)
class Account:
    account_id: str
    account_number: str
    account_type: str
    balance: Decimal
    currency: str


CURRENCY = "USD"
ACCOUNTS = (
    Account("acc-001", "10000001", "Checking", Decimal("8450.50"), CURRENCY),
    Account("acc-002", "10000002", "Savings", Decimal("24500.00"), CURRENCY),
)
TOTAL_BALANCE = sum((account.balance for account in ACCOUNTS), Decimal("0.00"))
