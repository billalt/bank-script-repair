from collections.abc import Iterator
from concurrent.futures import ThreadPoolExecutor
from secrets import token_urlsafe
from threading import Barrier, Event
from xml.etree import ElementTree

import pytest
from fastapi.testclient import TestClient

from app.layout_manager import LayoutManager, LayoutVersion
from app.main import create_app, templates
from app.transaction_data import transactions_for_account

ADMIN_PATH = "/admin/layout"
CREDENTIALS = {"username": "demo_user", "password": "demo_password"}


@pytest.fixture
def client(monkeypatch: pytest.MonkeyPatch) -> Iterator[TestClient]:
    monkeypatch.setenv("MOCK_BANK_SESSION_SECRET", token_urlsafe(32))
    with TestClient(
        create_app(),
        base_url="http://127.0.0.1",
        client=("127.0.0.1", 50000),
        follow_redirects=False,
    ) as test_client:
        yield test_client


def test_switch_layout_in_both_directions_and_keep_session(client: TestClient) -> None:
    current = client.get(ADMIN_PATH)
    assert current.status_code == 200
    assert current.json() == {"version": "v1"}
    assert current.headers["cache-control"] == "no-store"

    login = client.post("/login", data=CREDENTIALS)
    assert login.status_code == 303
    assert login.headers["location"] == "/accounts"
    session = client.cookies["mock_bank_session"]

    pages = (
        ("/login", "loginForm", "sign-in-form"),
        ("/accounts", "accountsList", "account-cards"),
        ("/accounts/acc-001/transactions", "transactionsTable", "activity-list"),
        ("/accounts/acc-002/transactions", "transactionsTable", "activity-list"),
    )
    for version in ("v1", "v2", "v2", "v1"):
        updated = client.put(ADMIN_PATH, json={"version": version})
        assert updated.status_code == 200
        assert updated.json() == {"version": version}
        assert updated.headers["cache-control"] == "no-store"
        assert client.get(ADMIN_PATH).json() == {"version": version}

        for path, v1_id, v2_id in pages:
            page = client.get(path)
            assert page.status_code == 200
            assert page.headers["cache-control"] == "no-store"
            expected, excluded = (v1_id, v2_id) if version == "v1" else (v2_id, v1_id)
            assert f'id="{expected}"' in page.text
            assert f'id="{excluded}"' not in page.text
            assert "set-cookie" not in page.headers
        assert client.cookies["mock_bank_session"] == session
        assert client.get("/health").json() == {"status": "UP", "service": "mock-bank"}


def test_accounts_only_layout_preserves_login_session_and_transactions(client: TestClient) -> None:
    from app.accounts_layout import install
    from app.main import templates

    install(templates.env)
    assert client.post("/login", data=CREDENTIALS).status_code == 303
    paths = ("/login", "/accounts", "/accounts/acc-001/transactions", "/accounts/acc-002/transactions")
    baseline = {path: client.get(path).text.strip() for path in paths}
    assert client.put(ADMIN_PATH, json={"version": "accounts"}).json() == {"version": "accounts"}
    assert client.get("/accounts").text.strip() == baseline["/accounts"].replace("accountsList", "account-overview")
    for path in (paths[0], *paths[2:]):
        assert client.get(path).text.strip() == baseline[path]
    assert client.put(ADMIN_PATH, json={"version": "v1"}).status_code == 200
    assert client.get("/accounts").text.strip() == baseline["/accounts"]


def test_transaction_only_layout_changes_one_table_id_per_account(client: TestClient) -> None:
    from app.main import templates
    from app.transactions_layout import NEW_TABLE_ID, OLD_TABLE_ID, install

    install(templates.env)
    assert client.post("/login", data=CREDENTIALS).status_code == 303
    session = client.cookies["mock_bank_session"]
    paths = ("/login", "/accounts", "/accounts/acc-001/transactions", "/accounts/acc-002/transactions")
    baseline = {path: client.get(path).text.strip() for path in paths}
    assert client.put(ADMIN_PATH, json={"version": "transactions"}).json() == {"version": "transactions"}
    for path in paths[:2]:
        assert client.get(path).text.strip() == baseline[path]
    for path in paths[2:]:
        assert baseline[path].count(f'id="{OLD_TABLE_ID}"') == 1
        assert client.get(path).text.strip() == baseline[path].replace(f'id="{OLD_TABLE_ID}"', f'id="{NEW_TABLE_ID}"')
    assert client.cookies["mock_bank_session"] == session
    assert client.put(ADMIN_PATH, json={"version": "v1"}).status_code == 200
    assert client.get(paths[2]).text.strip() == baseline[paths[2]]


@pytest.mark.parametrize(
    "body",
    [
        '{"version":"v3"}',
        '{"version":"V2"}',
        '{"version":2}',
        "{}",
        '{"version":"v1","extra":true}',
        '{"version":',
        "null",
        "",
    ],
)
def test_invalid_requests_leave_active_layout_unchanged(client: TestClient, body: str) -> None:
    assert client.put(ADMIN_PATH, json={"version": "v2"}).status_code == 200

    response = client.put(ADMIN_PATH, content=body, headers={"Content-Type": "application/json"})

    assert response.status_code == 422
    assert response.headers["cache-control"] == "no-store"
    assert client.get(ADMIN_PATH).json() == {"version": "v2"}


@pytest.mark.parametrize(
    "peer", [("192.0.2.10", 50000), ("2001:db8::10", 50000), ("localhost", 50000), None]
)
def test_admin_rejects_non_loopback_and_missing_peers(peer: tuple[str, int] | None) -> None:
    application = create_app()
    spoofed = {"X-Forwarded-For": "127.0.0.1", "Forwarded": "for=127.0.0.1"}
    with TestClient(application, base_url="http://127.0.0.1", client=peer, headers=spoofed) as remote:
        assert remote.get(ADMIN_PATH).status_code == 403
        assert remote.put(ADMIN_PATH, json={"version": "v2"}).status_code == 403
        assert remote.put(
            ADMIN_PATH, content="{", headers={"Content-Type": "application/json"}
        ).status_code == 403

    with TestClient(application, base_url="http://[::1]", client=("::1", 50000)) as local:
        assert local.get(ADMIN_PATH).json() == {"version": "v1"}


@pytest.mark.parametrize("host", ["localhost", "LOCALHOST:1", "127.0.0.1", "127.0.0.1:65535", "[::1]", "[::1]:8081"])
def test_admin_accepts_local_host_header(client: TestClient, host: str) -> None:
    assert client.get(ADMIN_PATH, headers={"Host": host}).status_code == 200
    assert client.put(ADMIN_PATH, headers={"Host": host}, json={"version": "v2"}).status_code == 200


@pytest.mark.parametrize(
    "hosts",
    [
        ("example.test",),
        ("localhost.example.test",),
        ("127.0.0.2",),
        ("[::2]",),
        ("::1:8081",),
        ("localhost:",),
        ("localhost:0",),
        ("localhost:65536",),
        ("localhost:abc",),
        ("localhost:8081/path",),
        ("",),
        ("localhost", "127.0.0.1"),
    ],
)
def test_admin_rejects_invalid_host_header(client: TestClient, hosts: tuple[str, ...]) -> None:
    headers = [("Host", host) for host in hosts]
    read = client.get(ADMIN_PATH, headers=headers)
    update = client.put(ADMIN_PATH, headers=headers, json={"version": "v2"})

    assert read.status_code == update.status_code == 403
    assert read.headers["cache-control"] == update.headers["cache-control"] == "no-store"
    assert client.get(ADMIN_PATH).json() == {"version": "v1"}


@pytest.mark.parametrize(("version", "form_id"), [("v1", "loginForm"), ("v2", "sign-in-form")])
def test_login_errors_use_active_layout(
    client: TestClient, monkeypatch: pytest.MonkeyPatch, version: str, form_id: str
) -> None:
    assert client.put(ADMIN_PATH, json={"version": version}).status_code == 200

    invalid = client.post("/login", data={"username": "invalid", "password": "invalid"})
    assert invalid.status_code == 401
    assert invalid.headers["cache-control"] == "no-store"
    assert "Invalid username or password." in invalid.text
    assert f'id="{form_id}"' in invalid.text

    monkeypatch.delenv("MOCK_BANK_SESSION_SECRET")
    unavailable = client.post("/login", data=CREDENTIALS)
    assert unavailable.status_code == 503
    assert unavailable.headers["cache-control"] == "no-store"
    assert "Sign-in is temporarily unavailable." in unavailable.text
    assert f'id="{form_id}"' in unavailable.text


def test_application_instances_have_independent_layouts(client: TestClient) -> None:
    assert client.put(ADMIN_PATH, json={"version": "v2"}).status_code == 200

    with TestClient(create_app(), base_url="http://127.0.0.1", client=("127.0.0.1", 50000)) as other_client:
        assert other_client.get(ADMIN_PATH).json() == {"version": "v1"}
    assert client.get(ADMIN_PATH).json() == {"version": "v2"}


def test_concurrent_layout_reads_and_updates() -> None:
    manager = LayoutManager()
    ready = Barrier(4, timeout=5)

    def exercise(version: LayoutVersion) -> None:
        for _ in range(25):
            ready.wait()
            assert manager.set_version(version) is version
            assert manager.current_version() in (LayoutVersion.V1, LayoutVersion.V2)

    versions = (LayoutVersion.V1, LayoutVersion.V2) * 2
    with ThreadPoolExecutor(max_workers=len(versions)) as pool:
        futures = [pool.submit(exercise, version) for version in versions]
        for future in futures:
            future.result(timeout=10)


def test_in_flight_page_keeps_its_layout_during_switch(
    client: TestClient, monkeypatch: pytest.MonkeyPatch
) -> None:
    assert client.post("/login", data=CREDENTIALS).status_code == 303
    cookies = {"mock_bank_session": client.cookies["mock_bank_session"]}
    render_started = Event()
    complete_render = Event()
    original_render = templates.TemplateResponse

    def pause_v1_render(request, name, *args, **kwargs):
        if name == "v1/accounts.html":
            render_started.set()
            assert complete_render.wait(timeout=5)
        return original_render(request, name, *args, **kwargs)

    def render_accounts():
        with TestClient(client.app, cookies=cookies) as renderer:
            return renderer.get("/accounts")

    monkeypatch.setattr(templates, "TemplateResponse", pause_v1_render)
    with ThreadPoolExecutor(max_workers=1) as pool:
        previous_page = pool.submit(render_accounts)
        try:
            assert render_started.wait(timeout=5)
            assert client.put(ADMIN_PATH, json={"version": "v2"}).json() == {"version": "v2"}
            current_page = client.get("/accounts")
            assert current_page.status_code == 200
            assert 'id="account-cards"' in current_page.text
            assert 'id="accountsList"' not in current_page.text
        finally:
            complete_render.set()

        previous = previous_page.result(timeout=5)
    assert previous.status_code == 200
    assert 'id="accountsList"' in previous.text
    assert 'id="account-cards"' not in previous.text


@pytest.mark.parametrize(("mode", "account_count", "transactions", "first_transaction"), [
    ("default", 2, 5, "TX-001"),
    ("single", 1, 1, "TX-001"),
    ("expanded", 3, 6, "TX-011"),
    ("reordered", 2, 5, "TX-005"),
    ("empty", 0, 0, None),
])
def test_select_synthetic_data_without_changing_layout(
    client: TestClient, mode: str, account_count: int, transactions: int, first_transaction: str | None,
) -> None:
    from xml.etree.ElementTree import fromstring

    changed = client.put("/admin/data", json={"mode": mode})
    assert changed.status_code == 200
    assert changed.json() == {"mode": mode}
    assert changed.headers["cache-control"] == "no-store"
    assert client.get(ADMIN_PATH).json() == {"version": "v1"}
    assert client.post("/login", data=CREDENTIALS).status_code == 303
    page = fromstring(client.get("/accounts").text)
    portfolio = page.find(".//ul[@id='accountsList']")
    assert portfolio is not None
    assert len(portfolio.findall("./li[@class='account-item']")) == account_count
    history = client.get("/accounts/acc-001/transactions")
    if mode == "empty":
        assert portfolio.get("data-empty-portfolio") == "true"
        assert page.findtext(".//strong[@id='totalBalance']") == "0.00 USD"
        assert history.status_code == 404
    else:
        rows = fromstring(history.text).findall(".//tr[@class='transaction-row']")
        assert len(rows) == transactions
        assert rows[0].findtext("./td[@class='transaction-id']") == first_transaction
    assert client.put("/admin/data", json={"mode": "arbitrary"}).status_code == 422


def test_evidence_fixtures_expose_intermediate_and_paginated_documents(client: TestClient) -> None:
    path = "/accounts/acc-001/transactions"
    assert client.post("/login", data=CREDENTIALS).status_code == 303
    assert client.put("/admin/data", json={"mode": "evidence-intermediate"}).status_code == 200
    intermediate = ElementTree.fromstring(client.get(path).text)
    assert intermediate.find(".//table") is None
    assert intermediate.find(".//input").get("value") == "synthetic-private-evidence"
    continuation = intermediate.find(".//nav/a").get("href")
    assert ElementTree.fromstring(client.get(path + continuation).text).find(".//table") is not None

    assert client.put("/admin/data", json={"mode": "evidence-paginated"}).status_code == 200
    first = ElementTree.fromstring(client.get(path).text)
    second = ElementTree.fromstring(client.get(path + first.find(".//nav/a").get("href")).text)
    ids = [node.text for page in (first, second) for node in page.findall(".//td[@class='transaction-id']")]
    assert ids == [record.transaction_id for record in transactions_for_account("acc-001")]
    assert second.find(".//nav/a") is None
