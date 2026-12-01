from collections.abc import Iterator
from html.parser import HTMLParser
from http.cookies import SimpleCookie
from secrets import token_urlsafe
from xml.etree import ElementTree

import pytest
from fastapi.testclient import TestClient
from itsdangerous import TimestampSigner

from app.main import create_app
from app.transaction_data import transactions_for_account

COOKIE_NAME = "mock_bank_session"
DEMO_CREDENTIALS = {"username": "demo_user", "password": "demo_password"}


@pytest.fixture
def client(monkeypatch: pytest.MonkeyPatch) -> Iterator[TestClient]:
    monkeypatch.setenv("MOCK_BANK_SESSION_SECRET", token_urlsafe(32))
    with TestClient(create_app(), base_url="http://127.0.0.1", follow_redirects=False) as test_client:
        yield test_client


class LoginPageParser(HTMLParser):
    def __init__(self) -> None:
        super().__init__()
        self.form: dict[str, str | None] = {}
        self.controls: dict[str, tuple[str, dict[str, str | None]]] = {}
        self.in_login_form = False

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        attributes = dict(attrs)
        element_id = attributes.get("id")
        if tag == "form" and element_id == "loginForm":
            self.form = attributes
            self.in_login_form = True
        elif self.in_login_form and element_id and tag in {"input", "button"}:
            self.controls[element_id] = (tag, attributes)

    def handle_endtag(self, tag: str) -> None:
        if tag == "form":
            self.in_login_form = False


def test_login_page() -> None:
    with TestClient(create_app()) as client:
        response = client.get("/login")

    assert response.status_code == 200
    assert response.headers["content-type"].split(";", 1)[0] == "text/html"

    page = LoginPageParser()
    page.feed(response.text)
    page.close()
    assert page.form["method"] == "post"
    assert page.form["action"] == "/login"

    tag, username = page.controls["username"]
    assert (tag, username["name"], username["type"]) == ("input", "username", "text")

    tag, password = page.controls["password"]
    assert (tag, password["name"], password["type"]) == ("input", "password", "password")

    tag, login_button = page.controls["loginBtn"]
    assert (tag, login_button["type"]) == ("button", "submit")


def test_successful_login_redirects(client: TestClient) -> None:
    response = client.post("/login", data=DEMO_CREDENTIALS)

    assert response.status_code == 303
    assert response.headers["location"] == "/accounts"
    assert COOKIE_NAME in response.cookies


def test_invalid_credentials(client: TestClient) -> None:
    response = client.post(
        "/login", data={"username": "demo_user", "password": "synthetic_invalid_password"}
    )

    assert response.status_code == 401
    assert 'role="alert">Invalid username or password.' in response.text
    assert 'id="loginForm"' in response.text
    assert "synthetic_invalid_password" not in response.text
    assert "set-cookie" not in response.headers


@pytest.mark.parametrize("data", [{}, {"username": "demo_user"}, {"password": "demo_password"}])
def test_missing_credentials(client: TestClient, data: dict[str, str]) -> None:
    response = client.post("/login", data=data)

    assert response.status_code == 401
    assert 'role="alert">Invalid username or password.' in response.text
    assert "set-cookie" not in response.headers


def test_authenticated_accounts(client: TestClient) -> None:
    assert client.post("/login", data=DEMO_CREDENTIALS).status_code == 303

    response = client.get("/accounts")

    assert response.status_code == 200
    assert response.headers["content-type"].split(";", 1)[0] == "text/html"
    page = ElementTree.fromstring(response.text)
    assert page.findtext(".//*[@id='totalBalance']") == "32,950.50 USD"
    account_items = page.findall(".//*[@id='accountsList']/*[@class='account-item']")
    assert len(account_items) == 2

    for item, (number, account_type, balance, account_id) in zip(
        account_items,
        [
            ("10000001", "Checking", "8,450.50", "acc-001"),
            ("10000002", "Savings", "24,500.00", "acc-002"),
        ],
        strict=True,
    ):
        assert item.findtext(".//*[@class='account-number']") == number
        assert item.findtext(".//*[@class='account-type']") == account_type
        assert item.findtext(".//*[@class='account-balance']") == balance
        assert item.findtext(".//*[@class='account-currency']") == "USD"
        link = item.find(".//a[@class='transactions-link']")
        assert link is not None
        assert link.get("href") == f"/accounts/{account_id}/transactions"


@pytest.mark.parametrize(
    ("account_id", "account_number", "account_type", "balance"),
    [
        ("acc-001", "10000001", "Checking", "8,450.50 USD"),
        ("acc-002", "10000002", "Savings", "24,500.00 USD"),
    ],
)
def test_authenticated_transactions(
    client: TestClient, account_id: str, account_number: str, account_type: str, balance: str
) -> None:
    assert client.post("/login", data=DEMO_CREDENTIALS).status_code == 303

    response = client.get(f"/accounts/{account_id}/transactions")

    assert response.status_code == 200
    assert response.headers["content-type"].split(";", 1)[0] == "text/html"
    page = ElementTree.fromstring(response.text)
    assert page.findtext(".//h1") == f"{account_type} transactions"
    assert page.findtext(".//*[@id='accountNumber']") == account_number
    assert page.findtext(".//*[@id='currentBalance']") == balance
    back_link = page.find(".//a[@id='backToAccounts']")
    assert back_link is not None
    assert back_link.get("href") == "/accounts"

    rows = page.findall(".//table[@id='transactionsTable']/tbody/tr[@class='transaction-row']")
    assert len(rows) == 5
    for row, record in zip(rows, transactions_for_account(account_id), strict=True):
        assert row.findtext("./td[@class='transaction-id']") == record.transaction_id
        assert row.findtext("./td[@class='transaction-date']") == record.transaction_date.isoformat()
        assert row.findtext("./td[@class='transaction-description']") == record.description
        assert row.findtext("./td[@class='transaction-amount']") == f"{record.amount:,.2f}"
        assert row.findtext("./td[@class='transaction-type']") == record.transaction_type
        assert row.findtext("./td[@class='transaction-currency']") == record.currency


def test_unknown_transaction_account(client: TestClient) -> None:
    assert client.post("/login", data=DEMO_CREDENTIALS).status_code == 303

    response = client.get("/accounts/unknown/transactions")

    assert response.status_code == 404


@pytest.mark.parametrize(
    "path", ["/accounts", "/accounts/acc-001/transactions", "/accounts/unknown/transactions"]
)
def test_missing_session_cookie(client: TestClient, path: str) -> None:
    response = client.get(path)

    assert response.status_code == 303
    assert response.headers["location"] == "/login"


@pytest.mark.parametrize("path", ["/accounts", "/accounts/acc-001/transactions"])
def test_tampered_session_cookie(client: TestClient, path: str) -> None:
    login_response = client.post("/login", data=DEMO_CREDENTIALS)
    payload, signature = login_response.cookies[COOKIE_NAME].rsplit(".", 1)
    different_character = "B" if signature[0] == "A" else "A"
    client.cookies.clear()
    client.cookies.set(COOKIE_NAME, f"{payload}.{different_character}{signature[1:]}")

    response = client.get(path)

    assert response.status_code == 303
    assert response.headers["location"] == "/login"


@pytest.mark.parametrize("path", ["/accounts", "/accounts/acc-001/transactions"])
def test_expired_session_cookie(client: TestClient, monkeypatch: pytest.MonkeyPatch, path: str) -> None:
    issued_at = 1_700_000_000
    monkeypatch.setattr(TimestampSigner, "get_timestamp", lambda self: issued_at)
    assert client.post("/login", data=DEMO_CREDENTIALS).status_code == 303

    monkeypatch.setattr(TimestampSigner, "get_timestamp", lambda self: issued_at + 3599)
    assert client.get(path).status_code == 200

    monkeypatch.setattr(TimestampSigner, "get_timestamp", lambda self: issued_at + 3601)
    response = client.get(path)

    assert response.status_code == 303
    assert response.headers["location"] == "/login"


@pytest.mark.parametrize("path", ["/accounts", "/accounts/acc-001/transactions"])
def test_missing_signing_secret(client: TestClient, monkeypatch: pytest.MonkeyPatch, path: str) -> None:
    assert client.post("/login", data=DEMO_CREDENTIALS).status_code == 303
    monkeypatch.delenv("MOCK_BANK_SESSION_SECRET")

    login_response = client.post("/login", data=DEMO_CREDENTIALS)
    protected_response = client.get(path)

    assert login_response.status_code == 503
    assert "Sign-in is temporarily unavailable." in login_response.text
    assert "set-cookie" not in login_response.headers
    assert protected_response.status_code == 303
    assert protected_response.headers["location"] == "/login"


@pytest.mark.parametrize(
    ("base_url", "secure"),
    [("http://127.0.0.1", False), ("https://127.0.0.1", True), ("http://testserver", True)],
)
def test_cookie_security_attributes(client: TestClient, base_url: str, secure: bool) -> None:
    response = client.post(f"{base_url}/login", data=DEMO_CREDENTIALS)
    cookies = SimpleCookie(response.headers["set-cookie"])
    cookie = cookies[COOKIE_NAME]

    assert cookie["httponly"] is True
    assert cookie["samesite"].lower() == "lax"
    assert cookie["max-age"] == "3600"
    assert cookie["path"] == "/"
    assert bool(cookie["secure"]) is secure
