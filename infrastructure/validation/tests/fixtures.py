"""Offline C11.3-shaped patches against the real, pinned Mock Bank V1 source."""

import difflib
from pathlib import Path

from worker import MODULE, digest, git

PACKAGE = f"{MODULE}/src/main/java/local/bankscriptrepair/mockbank/v1/"
LOGIN = PACKAGE + "MockBankV1Login.java"
LOGIN_IT = f"{MODULE}/src/test/java/local/bankscriptrepair/mockbank/v1/MockBankV1LoginIT.java"
ACCOUNTS = PACKAGE + "MockBankV1AccountsExtractor.java"
TRANSACTIONS = PACKAGE + "MockBankV1TransactionsExtractor.java"
RUN = PACKAGE + "MockBankV1Script.java"

LOGIN_EDIT = ('''            Locator form = reader.read(page.locator(V1Selectors.LOGIN_FORM), V1Selectors.LOGIN_FORM, Function.identity());
            if (!"post".equalsIgnoreCase(form.getAttribute("method"))
                    || !matchesTarget(form.getAttribute("action"), loginUrl, loginUrl)) {
                throw failure(FailureReason.SELECTOR_MISMATCH, V1Selectors.LOGIN_FORM, LOGIN_PATH);
            }
            Locator submit = reader.read(form.locator(V1Selectors.LOGIN_BUTTON), V1Selectors.LOGIN_BUTTON,
                    Function.identity());
            reader.fill(form.locator(V1Selectors.USERNAME), V1Selectors.USERNAME, config.username());
            reader.fill(form.locator(V1Selectors.PASSWORD), V1Selectors.PASSWORD, config.password());''',
'''            Locator form = reader.read(page.locator(V1Selectors.LOGIN_FORM + ", #sign-in-form"), V1Selectors.LOGIN_FORM, Function.identity());
            if (!"post".equalsIgnoreCase(form.getAttribute("method"))
                    || !matchesTarget(form.getAttribute("action"), loginUrl, loginUrl)) {
                throw failure(FailureReason.SELECTOR_MISMATCH, V1Selectors.LOGIN_FORM, LOGIN_PATH);
            }
            Locator submit = reader.read(form.locator(V1Selectors.LOGIN_BUTTON + ", #submit-login"), V1Selectors.LOGIN_BUTTON,
                    Function.identity());
            reader.fill(form.locator(V1Selectors.USERNAME + ", #sign-in-username"), V1Selectors.USERNAME, config.username());
            reader.fill(form.locator(V1Selectors.PASSWORD + ", #sign-in-password"), V1Selectors.PASSWORD, config.password());''')
LOGIN_TEST_EDIT = ('''    @Test
    void v2ReportsMissingV1LoginForm() throws Exception {
        setLayout("v2");

        BankScriptException failure = assertThrows(BankScriptException.class,
                () -> login.login(config(DEMO_PASSWORD)));

        assertFailure(failure, FailureReason.SELECTOR_MISMATCH, "#loginForm");
    }''', '''    @Test
    void v2SupportsVerifiedReplacementLoginForm() throws Exception {
        setLayout("v2");

        try (AuthenticatedSession session = login.login(config(DEMO_PASSWORD))) {
            assertEquals(baseUri.resolve("/accounts"), URI.create(session.page().url()));
        }
    }''')
ACCOUNTS_EDIT = ("page.locator(V1Selectors.ACCOUNTS_LIST)", 'page.locator(V1Selectors.ACCOUNTS_LIST + ", #validationAccounts")')
PAGE_EDIT = (
    "                return transactions;",
    """                var next = page.locator(".history-next");
                if (next.count() == 0) return transactions;
                if (next.count() != 1 || !"?part=2".equals(next.getAttribute("href"))) {
                    throw reader.failure(FailureReason.INVALID_DATA, null);
                }
                var continuation = page.context().request().get(destination + "?part=2",
                        com.microsoft.playwright.options.RequestOptions.create().setMaxRedirects(0));
                try {
                    if (continuation.status() != 200) throw reader.failure(FailureReason.NAVIGATION_FAILED, null);
                    page.setContent(continuation.text());
                    var complete = new ArrayList<>(transactions);
                    complete.addAll(readTransactions(page, reader, account));
                    return List.copyOf(complete);
                } finally {
                    continuation.dispose();
                }""",
)
CASES = {
    "selector": ("SELECTOR", {LOGIN: LOGIN_EDIT, LOGIN_IT: LOGIN_TEST_EDIT}),
    "multi": ("MULTI_FILE", {LOGIN: LOGIN_EDIT, LOGIN_IT: LOGIN_TEST_EDIT, ACCOUNTS: ACCOUNTS_EDIT}),
    "pagination": ("PAGINATION", {TRANSACTIONS: PAGE_EDIT}),
    "compile": ("SELECTOR", {LOGIN: (LOGIN_EDIT[0], "page.missingMethod()")}),
    "behavior": ("MULTI_FILE", {LOGIN: LOGIN_EDIT}),
    "timeout": ("SELECTOR", {LOGIN: LOGIN_EDIT,
                              RUN: ("return run(config, BankOperationObserver.DISABLED);",
                                    "if (config != null) { for (;;) { Thread.onSpinWait(); } } return run(config, BankOperationObserver.DISABLED);")}),
}


def candidate(repo: Path, manifests: Path, revision: str, case: str, ids: dict):
    profile, edits = CASES[case]
    artifact = digest(("c12-fixture-" + case).encode())
    rows = [f"source-v1\t{artifact}\tbank-script-repair\t{revision}"]
    files, diffs = [], []
    for path, (old, new) in sorted(edits.items()):
        response = git(repo, "show", f"{revision}:{path}")
        response.check_returncode()
        original = response.stdout.decode()
        assert old in original
        changed = original.replace(old, new, 1)
        before, after = digest(original.encode()), digest(changed.encode())
        files.append({"path": path, "originalSha256": before, "candidateSha256": after})
        diffs.extend(difflib.unified_diff(original.splitlines(keepends=True), changed.splitlines(keepends=True),
                                          fromfile="a/" + path, tofile="b/" + path))
        rows.append(f"{path}\t{before}\t{len(original.encode())}")
    manifest = ("\n".join(rows) + "\n").encode()
    manifests.mkdir(exist_ok=True, parents=True)
    (manifests / (digest(manifest) + ".tsv")).write_bytes(manifest)
    diff = "".join(diffs)
    return profile, {"version": 1, **ids, "source": {"bundleDigest": artifact, "repository": "bank-script-repair",
                    "commit": revision, "manifestSha256": digest(manifest)}, "summary": "Offline fixture",
                    "evidence": ["e1"], "files": files, "diffSha256": digest(diff.encode()), "diff": diff}
