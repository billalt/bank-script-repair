"""Install the reviewed transaction table rename over the original V1 templates."""

from jinja2 import ChoiceLoader, DictLoader

OLD_TABLE_ID = "transactionsTable"
NEW_TABLE_ID = "transaction-history"


def install(environment):
    baseline = environment.loader
    markup, _, _ = baseline.get_source(environment, "v1/transactions.html")
    old = f'id="{OLD_TABLE_ID}"'
    if markup.count(old) != 1:
        raise ValueError("Unexpected baseline transaction fixture")
    overrides = {f"transactions/{page}.html": '{% include "v1/' + page + '.html" %}'
                 for page in ("login", "accounts")}
    overrides["transactions/transactions.html"] = markup.replace(old, f'id="{NEW_TABLE_ID}"')
    environment.loader = ChoiceLoader([DictLoader(overrides), baseline])
