from html.parser import HTMLParser

from fastapi.testclient import TestClient

from app.main import app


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
    with TestClient(app) as client:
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


def test_login_submission_is_unavailable() -> None:
    with TestClient(app) as client:
        response = client.post("/login")

    assert response.status_code == 405
