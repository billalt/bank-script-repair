"""Independent, application-only validation for the accounts selector scenario."""

from contextlib import ExitStack
from pathlib import Path
import json
import subprocess
import tarfile
import tempfile
import xml.etree.ElementTree as ET

import worker as oracle

PROFILE = oracle.ROOT / "infrastructure/validation/profiles/accounts-v1.json"


def profile_matches(candidate):
    return candidate.get("validationProfileDigest") == oracle.digest(PROFILE.read_bytes())


def checked_profile(candidate):
    contract = json.loads(PROFILE.read_bytes())
    reference = json.loads(oracle.SELECTOR_PROFILE.read_bytes())
    if (not profile_matches(candidate) or contract["profile"] != "ACCOUNTS" or contract["version"] != 1
            or oracle.digest(Path(__file__).read_bytes()) != contract["validatorDigest"]
            or oracle.digest(Path(oracle.__file__).read_bytes()) != reference["validatorDigest"]
            or contract["diff"] or contract["file"]["originalSha256"] != contract["file"]["candidateSha256"]
            or candidate.get("applicationDiffSha256") != candidate["diffSha256"]
            or any("/src/test/" in entry["path"] for entry in candidate["files"])):
        raise oracle.Invalid("PATCH_REJECTED")
    return contract


class AccountsSandbox(oracle.Sandbox):
    def start(self, image, args, *flags, entrypoint=None):
        if args == ["suite", "selector"]:
            return super().start(image, ["-B", "/bank/accounts_bank.py", "suite"], *flags, entrypoint="python")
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
        with tempfile.TemporaryDirectory(prefix="c12-accounts-") as directory, ExitStack() as stack:
            original, patched = Path(directory) / "original", Path(directory) / "patched"
            verified = oracle.pinned_workspace(options.repo, options.manifests / "accounts",
                                               options.repository, candidate, original)
            begin("PATCH")
            contract = checked_profile(candidate)
            companion = contract["file"]
            if verified.get(companion["path"], (None,))[0] != companion["originalSha256"]:
                raise oracle.Invalid("SOURCE_UNVERIFIED")
            oracle.apply_patch(original, patched, verified, candidate)
            begin("ORIGINAL")
            sandbox = AccountsSandbox(stack, "SELECTOR", options.bank_image, options.java_image, options.seconds)
            sandbox.check_fixture(contract)
            base = sandbox.java(original)
            if not sandbox.maven(base, "-DskipTests", "compile"):
                raise oracle.Invalid("SOURCE_UNVERIFIED")
            expected = oracle.expected_snapshot()
            oracle.check_records(sandbox.run_script(base, 8081), expected)
            if not oracle.failure_is(sandbox.run_script(base, 8082), "GET_ACCOUNTS", "SELECTOR_MISMATCH", "#accountsList"):
                raise oracle.Invalid("BASELINE_MISMATCH")
            begin("COMPILE")
            repair = sandbox.java(patched)
            if not sandbox.maven(repair, "-DskipTests", "compile"):
                raise oracle.Invalid("COMPILE_FAILED")
            begin("TESTS")
            sandbox.fresh_tests(repair, oracle.COMMON_TESTS, 8081, "", oracle.UNIT_TESTS)
            begin("TARGET")
            oracle.check_records(sandbox.run_script(repair, 8082), expected)
            begin("PRESERVATION")
            oracle.check_records(sandbox.run_script(repair, 8081), expected)
            oracle.check_records(sandbox.run_script(repair, 8083), oracle.expected_snapshot("expanded"))
            begin("AUTHENTICATION")
            if not oracle.failure_is(sandbox.run_script(repair, 8082, "invalid-synthetic-credential"),
                                     "LOGIN", "AUTHENTICATION_FAILED"):
                raise oracle.Invalid("BEHAVIOR_MISMATCH")
            begin("FAILURE")
            if (not oracle.failure_is(sandbox.run_script(repair, 8084), "GET_TRANSACTIONS", "SELECTOR_MISMATCH",
                                      "#transactionsTable")
                    or not oracle.failure_is(sandbox.run_script(repair, 8085), "GET_ACCOUNTS", "SELECTOR_MISMATCH")):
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
