"""Managed Mock Bank entrypoint with the accounts-only fixture enabled."""

from app.accounts_layout import install
from app.main import app, templates

install(templates.env)
