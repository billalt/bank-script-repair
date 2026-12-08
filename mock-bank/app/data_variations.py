from datetime import date
from decimal import Decimal
from typing import Literal

from app.account_data import ACCOUNTS, CURRENCY, Account
from app.transaction_data import Transaction, transactions_for_account


FixtureMode = Literal["default", "single", "expanded", "reordered", "empty", "marked-footer", "marked-footer-expanded", "marked-footer-unrelated",
                      "evidence-intermediate", "evidence-paginated", "evidence-hierarchy"]
EXTRA_ACCOUNT = Account("acc-003", "10000003", "Reserve", Decimal("9.50"), CURRENCY)
EXTRA_TRANSACTION = Transaction("TX-011", "acc-001", date(2026, 12, 1), "Synthetic deposit",
                                Decimal("1.00"), CURRENCY, "CREDIT")


def accounts_for(mode: FixtureMode) -> tuple[Account, ...]:
    if mode == "empty":
        return ()
    if mode == "single":
        return ACCOUNTS[:1]
    if mode == "expanded":
        return (*ACCOUNTS, EXTRA_ACCOUNT)
    return ACCOUNTS


def transactions_for(mode: FixtureMode, account_id: str) -> tuple[Transaction, ...]:
    transactions = transactions_for_account(account_id)
    if mode == "single":
        return transactions[:1]
    if mode in {"expanded", "marked-footer-expanded"} and account_id == EXTRA_TRANSACTION.account_id:
        return (EXTRA_TRANSACTION, *transactions)
    if mode == "marked-footer-unrelated":
        return transactions[:2]
    if mode == "reordered":
        return transactions[::-1]
    return transactions
