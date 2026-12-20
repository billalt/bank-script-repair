"""The reviewed selector-only Mock Bank fixture shared by C12 and the local demo."""

from jinja2 import ChoiceLoader, DictLoader

SELECTOR_PROFILE_SCOPE = (
    "Selector-only validation overlays the baseline templates on both routes. The affected page changes one selector, "
    "while downstream extraction still uses the baseline layouts. Native downstream layouts are outside this validation profile."
)
REPLACEMENT_FORM = "sign-in-form"


def selector_layout(environment, destination="v1", multiple=False):
    original = environment.loader
    overrides = {}
    for page in ("login", "accounts", "transactions"):
        markup, _, _ = original.get_source(environment, f"v1/{page}.html")
        if page == "login":
            markup = markup.replace('id="loginForm"', f'id="{REPLACEMENT_FORM}"')
            if destination == "v2":
                markup = markup.replace("</form>", "</form>{% if request.app.state.fixture_mode == 'evidence-intermediate' %}"
                                        "<aside></aside>{% endif %}")
        if page == "accounts" and multiple:
            markup = markup.replace('id="accountsList"', 'id="validationAccounts"')
        overrides[f"{destination}/{page}.html"] = markup
    environment.loader = ChoiceLoader([DictLoader(overrides), original])


def configure_selector_profile(environment, profile):
    """Apply the selector-only validation scenario to both selectable routes."""
    if profile not in {"selector", "multi"}:
        return
    for destination in ("v1", "v2"):
        selector_layout(environment, destination=destination, multiple=profile == "multi")
