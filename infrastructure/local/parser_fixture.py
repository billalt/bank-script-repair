"""Render reviewed synthetic pages and emit only selector, shape, and fixture provenance."""

from decimal import Decimal
from hashlib import sha256
from html.parser import HTMLParser
import json
from pathlib import Path
import re
import sys

LITERAL = re.compile(r"[A-Za-z_][A-Za-z0-9_-]{0,63}")
VOID = {"area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr"}


class Body(HTMLParser):
    def __init__(self, markup):
        super().__init__()
        self.tokens = []
        self.stack = []
        self.feed(markup)
        self.close()
        if self.stack or not self.tokens or self.tokens[0][1] != "body":
            raise ValueError("Malformed fixture body")

    def handle_starttag(self, tag, attrs):
        if tag != "body" and not self.stack:
            return
        if len(dict(attrs)) != len(attrs):
            raise ValueError("Duplicate fixture attribute")
        self.tokens.append(("open", tag, tuple(sorted(attrs))))
        if tag in VOID:
            self.tokens.append(("close", tag))
        else:
            self.stack.append(tag)

    handle_startendtag = handle_starttag

    def handle_endtag(self, tag):
        if self.stack and self.stack.pop() != tag:
            raise ValueError("Unbalanced fixture body")
        if self.tokens and self.tokens[-1] != ("close", "body"):
            self.tokens.append(("close", tag))

    def handle_data(self, data):
        if self.stack and data.strip():
            self.tokens.append(("text", data))


def shape_signature(tokens, projected_tags=None):
    """Preserve attribute positions and token equality without exposing selector spellings."""
    numbers = {}
    result = []
    projected_tags = projected_tags or {}
    for token in tokens:
        if token[0] == "text":
            continue
        tag = projected_tags.get(token[1], token[1])
        if token[0] == "close":
            result.append(f"</{tag}>")
            continue
        attrs = dict(token[2])
        values = []
        for name in ("id", "class", "name"):
            value = attrs.get(name) or ""
            parts = value.split() if name == "class" else [value]
            aliases = [str(numbers.setdefault(part, len(numbers))) for part in parts
                       if len(value) <= 160 and LITERAL.fullmatch(part)]
            if aliases:
                values.append(f' {name}="' + " ".join(aliases) + '"')
        result.append(f"<{tag}" + "".join(values) + ">")
    return "".join(result)


def equivalence(before, after, *, projected_tags=None):
    """Accept a unique ID rename. Preserve every other attribute and all body text."""
    left, right = Body(before).tokens, Body(after).tokens
    differences = [(a, b) for a, b in zip(left, right) if a != b]
    if len(left) != len(right) or len(differences) != 1:
        raise ValueError("Fixture changes content or structure")
    a, b = differences[0]
    if a[0] != "open" or a[:2] != b[:2] or b[0] != "open":
        raise ValueError("Fixture change is not an element identity")
    baseline, current = dict(a[2]), dict(b[2])
    old_id, new_id = baseline.pop("id", ""), current.pop("id", "")
    if baseline != current or not all(LITERAL.fullmatch(value) for value in (old_id, new_id)):
        raise ValueError("Fixture changes more than the ID")
    for tokens, value in ((left, old_id), (right, new_id)):
        if sum(t[0] == "open" and dict(t[2]).get("id") == value for t in tokens) != 1:
            raise ValueError("Fixture ID is ambiguous")
    shape = shape_signature(left, projected_tags)
    return {"tag": a[1], "oldId": old_id, "newId": new_id, "shapeDigest": sha256(shape.encode("ascii")).hexdigest()}


def main(root, profile_name="accounts"):
    from jinja2 import Environment, FileSystemLoader
    sys.path.insert(0, str(root / "mock-bank"))
    from app.account_data import CURRENCY
    from app.data_variations import accounts_for, transactions_for

    path = root / f"infrastructure/validation/profiles/{profile_name}-v1.json"
    profile_bytes = path.read_bytes()
    profile = json.loads(profile_bytes)
    for path, digest in profile["fixtureFiles"].items():
        if path.startswith("/bank/app/"):
            file = (root / "infrastructure/validation/legacy_layout_manager.py"
                    if path == "/bank/app/layout_manager.py"
                    else root / ("mock-bank" + path.removeprefix("/bank")))
            if sha256(file.read_bytes()).hexdigest() != digest:
                raise ValueError("Reviewed fixture differs from managed renderer")
    templates = Environment(loader=FileSystemLoader(root / "mock-bank/app/templates"), autoescape=True)
    if profile_name == "transactions":
        from app.transactions_layout import install

        install(templates)
        variants = []
        for mode in ("default", "expanded", "empty-transactions", "evidence-hierarchy"):
            for account in accounts_for(mode):
                rows = () if mode == "empty-transactions" else transactions_for(mode, account.account_id)
                context = {"account": account, "transactions": rows, "evidence_hierarchy": mode == "evidence-hierarchy"}
                result = equivalence(templates.get_template("v1/transactions.html").render(context),
                                     templates.get_template("transactions/transactions.html").render(context),
                                     projected_tags={"caption": "div"})
                if result not in variants:
                    variants.append(result)
    else:
        from app.accounts_layout import install

        install(templates)
        variants = []
        for mode in ("default", "expanded", "empty"):
            accounts = accounts_for(mode)
            context = {"accounts": accounts, "total_balance": sum((x.balance for x in accounts), Decimal("0.00")),
                       "currency": CURRENCY}
            variants.append(equivalence(templates.get_template("v1/accounts.html").render(context),
                                        templates.get_template("accounts/accounts.html").render(context)))
    print(json.dumps({"version": 1, "profileDigest": sha256(profile_bytes).hexdigest(), "variants": variants}))


if __name__ == "__main__":
    main(Path(sys.argv[1]), sys.argv[2] if len(sys.argv) > 2 else "accounts")
