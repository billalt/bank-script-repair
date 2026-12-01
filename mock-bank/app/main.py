from pathlib import Path

from fastapi import FastAPI, Request
from fastapi.responses import HTMLResponse
from fastapi.templating import Jinja2Templates

app = FastAPI(openapi_url=None)
templates = Jinja2Templates(directory=Path(__file__).resolve().parent / "templates")


@app.get("/health")
async def health() -> dict[str, str]:
    return {"status": "UP", "service": "mock-bank"}


@app.get("/login", response_class=HTMLResponse)
async def login(request: Request) -> HTMLResponse:
    return templates.TemplateResponse(request, "v1/login.html")
