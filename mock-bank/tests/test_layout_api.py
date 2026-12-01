from collections.abc import Iterator
from secrets import token_urlsafe

import pytest
from fastapi.testclient import TestClient

from app.main import create_app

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
        assert client.get(ADMIN_PATH).json() == {"version": version}

        for path, v1_id, v2_id in pages:
            page = client.get(path)
            assert page.status_code == 200
            expected, excluded = (v1_id, v2_id) if version == "v1" else (v2_id, v1_id)
            assert f'id="{expected}"' in page.text
            assert f'id="{excluded}"' not in page.text
            assert "set-cookie" not in page.headers
        assert client.cookies["mock_bank_session"] == session
        assert client.get("/health").json() == {"status": "UP", "service": "mock-bank"}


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

    with TestClient(application, client=("::1", 50000)) as local:
        assert local.get(ADMIN_PATH).json() == {"version": "v1"}


@pytest.mark.parametrize(("version", "form_id"), [("v1", "loginForm"), ("v2", "sign-in-form")])
def test_login_errors_use_active_layout(
    client: TestClient, monkeypatch: pytest.MonkeyPatch, version: str, form_id: str
) -> None:
    assert client.put(ADMIN_PATH, json={"version": version}).status_code == 200

    invalid = client.post("/login", data={"username": "invalid", "password": "invalid"})
    assert invalid.status_code == 401
    assert "Invalid username or password." in invalid.text
    assert f'id="{form_id}"' in invalid.text

    monkeypatch.delenv("MOCK_BANK_SESSION_SECRET")
    unavailable = client.post("/login", data=CREDENTIALS)
    assert unavailable.status_code == 503
    assert "Sign-in is temporarily unavailable." in unavailable.text
    assert f'id="{form_id}"' in unavailable.text


def test_application_instances_have_independent_layouts(client: TestClient) -> None:
    assert client.put(ADMIN_PATH, json={"version": "v2"}).status_code == 200

    with TestClient(create_app(), client=("127.0.0.1", 50000)) as other_client:
        assert other_client.get(ADMIN_PATH).json() == {"version": "v1"}
    assert client.get(ADMIN_PATH).json() == {"version": "v2"}
