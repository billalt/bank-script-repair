import os
from pathlib import Path
from typing import Annotated

from fastapi import FastAPI, Form, Request
from fastapi.responses import HTMLResponse, RedirectResponse, Response
from fastapi.templating import Jinja2Templates
from itsdangerous import BadData, URLSafeTimedSerializer

from app.account_data import ACCOUNTS, CURRENCY, TOTAL_BALANCE

DEMO_USERNAME = "demo_user"
DEMO_PASSWORD = "demo_password"
SESSION_COOKIE = "mock_bank_session"
SESSION_MAX_AGE = 3600
SESSION_SALT = "mock-bank-session-v1"

app = FastAPI(openapi_url=None)
templates = Jinja2Templates(directory=Path(__file__).resolve().parent / "templates")


def session_serializer() -> URLSafeTimedSerializer | None:
    secret = os.environ.get("MOCK_BANK_SESSION_SECRET")
    if not secret:
        return None
    return URLSafeTimedSerializer(secret, salt=SESSION_SALT)


@app.get("/health")
async def health() -> dict[str, str]:
    return {"status": "UP", "service": "mock-bank"}


@app.get("/login", response_class=HTMLResponse)
async def login(request: Request) -> HTMLResponse:
    return templates.TemplateResponse(request, "v1/login.html")


@app.post("/login", response_class=HTMLResponse)
async def submit_login(
    request: Request,
    username: Annotated[str, Form()] = "",
    password: Annotated[str, Form()] = "",
) -> Response:
    if (username, password) != (DEMO_USERNAME, DEMO_PASSWORD):
        return templates.TemplateResponse(
            request,
            "v1/login.html",
            {"error": "Invalid username or password."},
            status_code=401,
        )

    serializer = session_serializer()
    if serializer is None:
        return templates.TemplateResponse(
            request,
            "v1/login.html",
            {"error": "Sign-in is temporarily unavailable."},
            status_code=503,
        )

    local_http = request.url.scheme == "http" and request.url.hostname in {
        "127.0.0.1", "localhost", "::1"
    }
    response = RedirectResponse("/accounts", status_code=303)
    response.set_cookie(
        SESSION_COOKIE,
        serializer.dumps(DEMO_USERNAME),
        max_age=SESSION_MAX_AGE,
        path="/",
        secure=not local_http,
        httponly=True,
        samesite="lax",
    )
    return response


@app.get("/accounts", response_class=HTMLResponse)
async def accounts(request: Request) -> Response:
    token = request.cookies.get(SESSION_COOKIE)
    serializer = session_serializer()
    if token and serializer is not None:
        try:
            identity = serializer.loads(token, max_age=SESSION_MAX_AGE)
        except BadData:
            pass
        else:
            if identity == DEMO_USERNAME:
                return templates.TemplateResponse(
                    request,
                    "v1/accounts.html",
                    {"accounts": ACCOUNTS, "total_balance": TOTAL_BALANCE, "currency": CURRENCY},
                )

    return RedirectResponse("/login", status_code=303)
