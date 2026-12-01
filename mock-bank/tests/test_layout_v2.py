from html.parser import HTMLParser
from xml.etree import ElementTree

import pytest

from app.account_data import ACCOUNTS, CURRENCY, TOTAL_BALANCE, Account
from app.main import templates
from app.transaction_data import transactions_for_account


class SelectorParser(HTMLParser):
    def __init__(self) -> None:
        super().__init__()
        self.selectors: set[str] = set()

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        attributes = dict(attrs)
        if element_id := attributes.get("id"):
            self.selectors.add(f"#{element_id}")
        self.selectors.update(f".{name}" for name in (attributes.get("class") or "").split())


def assert_disjoint_selectors(v1_html: str, v2_html: str) -> None:
    v1 = SelectorParser()
    v1.feed(v1_html)
    v2 = SelectorParser()
    v2.feed(v2_html)
    assert v1.selectors
    assert v2.selectors
    assert v1.selectors.isdisjoint(v2.selectors)


@pytest.mark.parametrize(
    "error", [None, "Invalid username or password.", "Sign-in is temporarily unavailable."]
)
def test_v2_login(error: str | None) -> None:
    v2_html = templates.get_template("v2/login.html").render(error=error)
    v1_html = templates.get_template("v1/login.html").render(error=error)
    assert_disjoint_selectors(v1_html, v2_html)

    page = ElementTree.fromstring(v2_html)
    assert page.find(".//header[@class='site-banner']") is not None
    assert page.find(".//aside/p[@id='sign-in-notice']") is not None
    form = page.find(".//section[@class='sign-in-panel']/form[@id='sign-in-form']")
    assert form is not None
    assert (form.get("method"), form.get("action")) == ("post", "/login")
    assert form.get("aria-describedby") == "sign-in-notice"

    for name, input_type in (("username", "text"), ("password", "password")):
        label = form.find(f"./label[@class='sign-in-field'][@for='sign-in-{name}']")
        assert label is not None
        field = label.find(f"./input[@id='sign-in-{name}']")
        assert field is not None
        assert (field.get("name"), field.get("type")) == (name, input_type)
        assert "required" in field.attrib

    button = form.find("./button[@id='submit-login']")
    assert button is not None
    assert button.get("type") == "submit"
    assert page.findtext(".//p[@class='sign-in-error'][@role='alert']") == error


def test_v2_account_cards_match_v1() -> None:
    context = {"accounts": ACCOUNTS, "total_balance": TOTAL_BALANCE, "currency": CURRENCY}
    v1_html = templates.get_template("v1/accounts.html").render(**context)
    v2_html = templates.get_template("v2/accounts.html").render(**context)
    assert_disjoint_selectors(v1_html, v2_html)

    v1 = ElementTree.fromstring(v1_html)
    v2 = ElementTree.fromstring(v2_html)
    assert v2.findtext(".//dd[@id='portfolio-balance']") == v1.findtext(".//*[@id='totalBalance']")

    items = v1.findall(".//ul[@id='accountsList']/li[@class='account-item']")
    cards = v2.findall(".//div[@id='account-cards']/article[@class='account-card']")
    assert len(items) == len(cards) == len(ACCOUNTS) == 2
    for item, card in zip(items, cards, strict=True):
        for field in ("account-type", "account-number", "balance", "currency"):
            v1_class = field if field.startswith("account-") else f"account-{field}"
            value = item.findtext(f".//*[@class='{v1_class}']")
            assert value
            assert card.findtext(f".//*[@class='card-{field}']") == value
        original_link = item.find(".//a[@class='transactions-link']")
        activity_link = card.find(".//a[@class='card-activity-link']")
        assert original_link is not None and activity_link is not None
        assert activity_link.get("href") == original_link.get("href")


@pytest.mark.parametrize("account", ACCOUNTS, ids=[account.account_id for account in ACCOUNTS])
def test_v2_activity_matches_v1(account: Account) -> None:
    context = {"account": account, "transactions": transactions_for_account(account.account_id)}
    v1_html = templates.get_template("v1/transactions.html").render(**context)
    v2_html = templates.get_template("v2/transactions.html").render(**context)
    assert_disjoint_selectors(v1_html, v2_html)

    v1 = ElementTree.fromstring(v1_html)
    v2 = ElementTree.fromstring(v2_html)
    assert v2.findtext(".//h1") == v1.findtext(".//h1")
    assert v2.findtext(".//*[@id='activity-account-number']") == v1.findtext(".//*[@id='accountNumber']")
    assert v2.findtext(".//*[@id='activity-current-balance']") == v1.findtext(".//*[@id='currentBalance']")
    back_link = v2.find(".//a[@id='back-to-accounts']")
    assert back_link is not None
    assert back_link.get("href") == "/accounts"
    assert v2.find(".//table") is None

    rows = v1.findall(".//table[@id='transactionsTable']/tbody/tr[@class='transaction-row']")
    entries = v2.findall(".//ol[@id='activity-list']/li[@class='activity-item']")
    assert len(rows) == len(entries) == 5
    for row, entry in zip(rows, entries, strict=True):
        for field in ("id", "date", "description", "amount", "type", "currency"):
            v2_field = "reference" if field == "id" else field
            value = row.findtext(f"./td[@class='transaction-{field}']")
            assert value
            assert entry.findtext(f".//*[@class='activity-{v2_field}']") == value
