"""Accounts-only synthetic layout. Baseline login and transactions use their existing templates."""

from jinja2 import ChoiceLoader, DictLoader


def install(environment):
    baseline = environment.loader
    if "accounts/accounts.html" in baseline.list_templates():
        return
    markup, _, _ = baseline.get_source(environment, "v1/accounts.html")
    if markup.count('id="accountsList"') != 1:
        raise ValueError("Unexpected baseline accounts fixture")
    overrides = {f"accounts/{page}.html": '{% include "v1/' + page + '.html" %}'
                 for page in ("login", "transactions")}
    overrides["accounts/accounts.html"] = markup.replace("accountsList", "account-overview")
    environment.loader = ChoiceLoader([DictLoader(overrides), baseline])
