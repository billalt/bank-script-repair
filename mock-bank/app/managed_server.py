"""Mock Bank entrypoint with the independently selectable managed layouts."""

from app.accounts_server import app, templates
from app.transactions_layout import install

install(templates.env)
