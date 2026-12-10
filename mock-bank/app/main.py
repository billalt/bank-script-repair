import os
import re
from collections.abc import Callable, Coroutine
from decimal import Decimal
from ipaddress import ip_address
from pathlib import Path
from typing import Annotated, Any

from fastapi import APIRouter, FastAPI, Form, HTTPException, Request
from fastapi.exception_handlers import http_exception_handler, request_validation_exception_handler
from fastapi.exceptions import RequestValidationError
from fastapi.responses import HTMLResponse, RedirectResponse, Response
from fastapi.routing import APIRoute
from fastapi.templating import Jinja2Templates
from itsdangerous import BadData, URLSafeTimedSerializer
from pydantic import BaseModel, ConfigDict

from app.account_data import CURRENCY
from app.data_variations import FixtureMode, accounts_for, transactions_for
from app.layout_manager import LayoutManager, LayoutVersion

DEMO_USERNAME = "demo_user"
DEMO_PASSWORD = "demo_password"
SESSION_COOKIE = "mock_bank_session"
SESSION_MAX_AGE = 3600
SESSION_SALT = "mock-bank-session-v1"
NO_STORE_HEADERS = {"Cache-Control": "no-store"}
ADMIN_HOST = re.compile(r"(?:localhost|127\.0\.0\.1|\[::1\])(?::([0-9]{1,5}))?", re.ASCII | re.IGNORECASE)

templates = Jinja2Templates(directory=Path(__file__).resolve().parent / "templates")
pages = APIRouter()


class LocalAdminRoute(APIRoute):
    def get_route_handler(self) -> Callable[[Request], Coroutine[Any, Any, Response]]:
        handler = super().get_route_handler()

        async def handle(request: Request) -> Response:
            peer = request.client
            try:
                is_local = peer is not None and ip_address(peer.host).is_loopback
            except ValueError:
                is_local = False

            if not is_local:
                raise HTTPException(
                    status_code=403, detail="Layout administration is local only", headers=NO_STORE_HEADERS
                )

            hosts = request.headers.getlist("host")
            host = ADMIN_HOST.fullmatch(hosts[0]) if len(hosts) == 1 else None
            if host is None or (host[1] is not None and not 1 <= int(host[1]) <= 65535):
                raise HTTPException(
                    status_code=403, detail="Invalid layout administration host", headers=NO_STORE_HEADERS
                )

            try:
                response = await handler(request)
            except RequestValidationError as error:
                response = await request_validation_exception_handler(request, error)
            except HTTPException as error:
                response = await http_exception_handler(request, error)
            response.headers.update(NO_STORE_HEADERS)
            return response

        return handle


class LayoutRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    version: LayoutVersion


admin = APIRouter(prefix="/admin", route_class=LocalAdminRoute)


@admin.get("/layout")
async def get_layout(request: Request) -> dict[str, LayoutVersion]:
    return {"version": request.app.state.layout_manager.current_version()}


@admin.put("/layout")
async def set_layout(request: Request, layout: LayoutRequest) -> dict[str, LayoutVersion]:
    return {"version": request.app.state.layout_manager.set_version(layout.version)}


class FixtureRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    mode: FixtureMode


@admin.put("/data")
async def set_fixture_data(request: Request, settings: FixtureRequest) -> dict[str, FixtureMode]:
    request.app.state.fixture_mode = settings.mode
    return {"mode": settings.mode}


def render_page(
    request: Request,
    page: str,
    context: dict[str, object] | None = None,
    *,
    status_code: int = 200,
) -> HTMLResponse:
    version = request.app.state.layout_manager.current_version()
    return templates.TemplateResponse(
        request, f"{version}/{page}.html", context, status_code=status_code, headers=NO_STORE_HEADERS
    )


def session_serializer() -> URLSafeTimedSerializer | None:
    secret = os.environ.get("MOCK_BANK_SESSION_SECRET")
    if not secret:
        return None
    return URLSafeTimedSerializer(secret, salt=SESSION_SALT)


def has_valid_session(request: Request) -> bool:
    token = request.cookies.get(SESSION_COOKIE)
    serializer = session_serializer()
    if not token or serializer is None:
        return False

    try:
        return serializer.loads(token, max_age=SESSION_MAX_AGE) == DEMO_USERNAME
    except BadData:
        return False


@pages.get("/health")
async def health() -> dict[str, str]:
    return {"status": "UP", "service": "mock-bank"}


@pages.get("/login", response_class=HTMLResponse)
async def login(request: Request) -> HTMLResponse:
    return render_page(request, "login")


@pages.post("/login", response_class=HTMLResponse)
async def submit_login(
    request: Request,
    username: Annotated[str, Form()] = "",
    password: Annotated[str, Form()] = "",
) -> Response:
    if (username, password) != (DEMO_USERNAME, DEMO_PASSWORD):
        return render_page(
            request,
            "login",
            {"error": "Invalid username or password."},
            status_code=401,
        )

    serializer = session_serializer()
    if serializer is None:
        return render_page(
            request,
            "login",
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


@pages.get("/accounts", response_class=HTMLResponse)
async def accounts(request: Request) -> Response:
    if not has_valid_session(request):
        return RedirectResponse("/login", status_code=303)

    active_accounts = accounts_for(request.app.state.fixture_mode)
    total = sum((account.balance for account in active_accounts), Decimal("0.00"))
    return render_page(request, "accounts", {"accounts": active_accounts, "total_balance": total, "currency": CURRENCY})


@pages.get("/accounts/{account_id}/transactions", response_class=HTMLResponse)
async def transactions(request: Request, account_id: str, part: str | None = None) -> Response:
    if not has_valid_session(request):
        return RedirectResponse("/login", status_code=303)

    mode = request.app.state.fixture_mode
    account = next((account for account in accounts_for(mode) if account.account_id == account_id), None)
    if account is None:
        raise HTTPException(status_code=404, detail="Account not found")

    rows = transactions_for(mode, account_id)
    paginated = mode == "evidence-paginated"
    second = part == "2"
    if paginated:
        rows = rows[2:] if second else rows[:2]
    return render_page(
        request,
        "transactions",
        {"account": account, "transactions": rows,
         "marked_footer": mode.startswith("marked-footer"),
         "fixture_account_number": "00000000" if mode == "marked-footer-unrelated" else account.account_number,
         "evidence_intermediate": mode == "evidence-intermediate" and not second,
         "evidence_sensitive": mode == "evidence-intermediate",
         "evidence_has_next": (paginated and not second) or (mode == "evidence-intermediate" and not second),
         "evidence_hierarchy": mode == "evidence-hierarchy"},
    )


def create_app() -> FastAPI:
    if os.environ.get("MOCK_BANK_DEMO_SELECTOR_LAYOUT") == "true":
        from app.validation_layout import selector_layout

        selector_layout(templates.env, destination="v2")
    application = FastAPI(openapi_url=None)
    application.state.layout_manager = LayoutManager()
    application.state.fixture_mode = "default"
    application.include_router(pages)
    application.include_router(admin)
    return application


app = create_app()
