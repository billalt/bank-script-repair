"""Independent, application-only validation for the transaction selector scenario."""

from contextlib import ExitStack
from pathlib import Path
import json
import subprocess
import tarfile
import tempfile
import xml.etree.ElementTree as ET

import worker as oracle

EXTRACTOR = oracle.MODULE + "/src/main/java/local/bankscriptrepair/mockbank/v1/MockBankV1TransactionsExtractor.java"
TRANSACTION_IT = "MockBankV1TransactionsIT"
TRANSACTION_TESTS = {
    "returnsAnImmutableEmptyListForAnEmptyTable": 1,
    "rejectsUnmarkedRowsEvenWhenOnlySomeRowsLackTheSelector": 2,
    "reportsMalformedFieldsWithTheirSelectors": 6,
    "rejectsDuplicateIdsWithinTheAccount": 1,
    "rejectsAResponseForTheWrongAccountNumber": 1,
    "rejectsMismatchedAccountLinksBeforeNavigation": 1,
    "blocksRedirectsBeforeFollowingThem": 1,
    "blocksOffOriginDocumentNavigationAndClosesTheGuardedPage": 2,
}

PROFILE = oracle.ROOT / "infrastructure/validation/profiles/transactions-v1.json"


def profile_matches(candidate):
    return candidate.get("validationProfileDigest") == oracle.digest(PROFILE.read_bytes())


def checked_profile(candidate):
    contract = json.loads(PROFILE.read_bytes())
    reference = json.loads(oracle.SELECTOR_PROFILE.read_bytes())
    if (not profile_matches(candidate) or contract["profile"] != "TRANSACTIONS" or contract["version"] != 1
            or oracle.digest(Path(__file__).read_bytes()) != contract["validatorDigest"]
            or oracle.digest(Path(oracle.__file__).read_bytes()) != reference["validatorDigest"]
            or contract["diff"] or contract["file"]["originalSha256"] != contract["file"]["candidateSha256"]
            or candidate.get("applicationDiffSha256") != candidate["diffSha256"]
            or [entry["path"] for entry in candidate["files"]] != [EXTRACTOR]):
        raise oracle.Invalid("PATCH_REJECTED")
    for path, digest in contract["fixtureFiles"].items():
        local = fixture_source(path)
        if oracle.digest(local.read_bytes()) != digest:
            raise oracle.Invalid("SOURCE_UNVERIFIED")
    return contract


def fixture_source(path):
    if path == "/bank/app/layout_manager.py":
        return oracle.ROOT / "infrastructure/validation/legacy_layout_manager.py"
    if path.startswith("/bank/app/"):
        return oracle.ROOT / "mock-bank" / path.removeprefix("/bank/")
    return oracle.ROOT / "infrastructure/validation" / path.removeprefix("/bank/")


class TransactionsSandbox(oracle.Sandbox):
    def transaction_tests(self, name):
        target = f"/work/source/{oracle.MODULE}/target/failsafe-reports"
        rc, _ = self.exec(name, "rm", "-rf", target)
        methods = "+".join(TRANSACTION_TESTS)
        if rc or not self.maven(name, "-Pmock-bank-it", "-Dtest=MockBankV1MainTest",
                                "-Dsurefire.failIfNoSpecifiedTests=false",
                                f"-Dit.test={TRANSACTION_IT}#{methods}",
                                "-Dfailsafe.failIfNoSpecifiedTests=false", "verify"):
            raise oracle.Invalid("TESTS_FAILED")
        package = "local.bankscriptrepair.mockbank.v1."
        rc, xml = self.exec(name, "cat", f"{target}/TEST-{package}{TRANSACTION_IT}.xml")
        if rc or oracle.report_cases(xml, TRANSACTION_IT) != TRANSACTION_TESTS:
            raise oracle.Invalid("TESTS_FAILED")

    def start(self, image, args, *flags, entrypoint=None):
        if args == ["suite", "selector"]:
            return super().start(image, ["-B", "/bank/transactions_bank.py", "suite"], *flags, entrypoint="python")
        return super().start(image, args, *flags, entrypoint=entrypoint)


def validate(candidate, options, progress=None):
    stage = "SOURCE"
    passed = []

    def begin(next_stage):
        nonlocal stage
        passed.append(stage)
        if progress:
            progress(stage)
        stage = next_stage

    try:
        with tempfile.TemporaryDirectory(prefix="c12-transactions-") as directory, ExitStack() as stack:
            original, patched = Path(directory) / "original", Path(directory) / "patched"
            verified = oracle.pinned_workspace(options.repo, options.manifests / "transactions",
                                               options.repository, candidate, original)
            begin("PATCH")
            contract = checked_profile(candidate)
            companion = contract["file"]
            if verified.get(companion["path"], (None,))[0] != companion["originalSha256"]:
                raise oracle.Invalid("SOURCE_UNVERIFIED")
            oracle.apply_patch(original, patched, verified, candidate)
            begin("ORIGINAL")
            sandbox = TransactionsSandbox(stack, "SELECTOR", options.bank_image, options.java_image, options.seconds)
            sandbox.check_fixture(contract)
            base = sandbox.java(original)
            if not sandbox.maven(base, "-DskipTests", "compile"):
                raise oracle.Invalid("SOURCE_UNVERIFIED")
            expected = oracle.expected_snapshot()
            oracle.check_records(sandbox.run_script(base, 8081), expected)
            if not oracle.failure_is(sandbox.run_script(base, 8082), "GET_TRANSACTIONS", "SELECTOR_MISMATCH", "#transactionsTable"):
                raise oracle.Invalid("BASELINE_MISMATCH")
            begin("COMPILE")
            repair = sandbox.java(patched)
            if not sandbox.maven(repair, "-DskipTests", "compile"):
                raise oracle.Invalid("COMPILE_FAILED")
            begin("TESTS")
            sandbox.fresh_tests(repair, oracle.COMMON_TESTS, 8081, "", oracle.UNIT_TESTS)
            sandbox.transaction_tests(repair)
            begin("TARGET")
            oracle.check_records(sandbox.run_script(repair, 8082), expected)
            begin("PRESERVATION")
            oracle.check_records(sandbox.run_script(repair, 8081), expected)
            oracle.check_records(sandbox.run_script(repair, 8083), oracle.expected_snapshot("expanded"))
            empty = oracle.expected_snapshot()
            for account in empty["accounts"]:
                account["transactions"] = []
            oracle.check_records(sandbox.run_script(repair, 8084), empty)
            begin("AUTHENTICATION")
            if not oracle.failure_is(sandbox.run_script(repair, 8082, "invalid-synthetic-credential"),
                                     "LOGIN", "AUTHENTICATION_FAILED"):
                raise oracle.Invalid("BEHAVIOR_MISMATCH")
            begin("FAILURE")
            for port, reason, selector in (
                    (8085, "SELECTOR_MISMATCH", "#transactionsTable"),
                    (8086, "INVALID_DATA", ".transaction-amount"),
                    (8087, "INVALID_DATA", ".transaction-id"),
                    (8088, "INVALID_DATA", "#accountNumber")):
                if not oracle.failure_is(sandbox.run_script(repair, port), "GET_TRANSACTIONS", reason, selector):
                    raise oracle.Invalid("BEHAVIOR_MISMATCH")
            begin(None)
        return {"code": "OK", "stage": passed[-1], "passed": passed}
    except oracle.Invalid as error:
        return {"code": error.code, "stage": stage, "passed": passed}
    except subprocess.TimeoutExpired:
        return {"code": "TIMEOUT", "stage": stage, "passed": passed}
    except (KeyError, ValueError, OSError, ET.ParseError, tarfile.TarError):
        code = {"SOURCE": "SOURCE_UNVERIFIED", "PATCH": "PATCH_REJECTED"}.get(stage, "EXECUTION_FAILED")
        return {"code": code, "stage": stage, "passed": passed}
