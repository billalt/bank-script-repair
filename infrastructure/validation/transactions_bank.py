"""Read-only synthetic validation servers for the transaction selector profile."""

import os
import secrets
import signal
import subprocess
import sys

import uvicorn
from jinja2 import ChoiceLoader, DictLoader

from app.accounts_server import app, templates
from app.transactions_layout import NEW_TABLE_ID, install

SERVERS = ("baseline", "target", "expanded", "empty", "ambiguous", "malformed", "duplicate", "wrong-account")


def serve(mode, port):
    if mode != "baseline":
        install(templates.env)
        original = templates.env.loader
        markup, _, _ = original.get_source(templates.env, "transactions/transactions.html")
        if mode == "expanded":
            app.state.fixture_mode = "expanded"
        if mode == "empty":
            markup = '{% set transactions = [] %}' + markup
        elif mode == "ambiguous":
            markup = markup.replace("</table>", f'</table><table id="{NEW_TABLE_ID}"><tbody></tbody></table>', 1)
        elif mode == "malformed":
            markup = markup.replace("{{ '{:,.2f}'.format(transaction.amount) }}", "invalid amount")
        elif mode == "duplicate":
            markup = markup.replace("{{ transaction.transaction_id }}", "TX-001")
        elif mode == "wrong-account":
            markup = markup.replace("{{ fixture_account_number | default(account.account_number) }}", "00000000")
        templates.env.loader = ChoiceLoader([DictLoader({"v1/transactions.html": markup}), original])
    os.environ["MOCK_BANK_SESSION_SECRET"] = secrets.token_urlsafe(32)
    uvicorn.run(app, host="127.0.0.1", port=port, access_log=False, log_level="warning")


def main():
    if sys.argv[1] != "suite":
        serve(sys.argv[1], int(sys.argv[2]))
        return
    signal.alarm(360)
    children = [subprocess.Popen([sys.executable, "-B", __file__, mode, str(port)])
                for port, mode in enumerate(SERVERS, 8081)]
    try:
        sys.exit(children[0].wait())
    finally:
        for child in children:
            child.terminate()


if __name__ == "__main__":
    main()
