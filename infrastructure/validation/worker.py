"""C12 local validation worker. All Maven and candidate Java runs occur in disposable containers."""

import argparse
from contextlib import ExitStack
from decimal import Decimal
import hashlib
import http.client
import io
import json
import os
from pathlib import Path
import re
import selectors
import subprocess
import sys
import tarfile
import tempfile
from time import monotonic, sleep
import uuid
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[2]
MODULE = "bank-scripts/mock-bank-v1"
TREE = (f"{MODULE}/src", "bank-scripts/bank-script-api/src/main", "hintsdk/src/main")
POMS = ("pom.xml", "bank-scripts/bank-script-api/pom.xml", f"{MODULE}/pom.xml", "hintsdk/pom.xml",
        "snapshot-service/pom.xml", "incident-manager/pom.xml")
REACTOR_LAYOUTS = (("bank-connectivity-worker", "bank-connectivity-runtime"), ("ngwi-worker", "ngwi-simulator"))
LEGACY_SELECTOR_BINDING = "a52fc904d7c04a11a06e846db0c2134fcfda3a4c3b68751cfe50fd8c65f3756e"
SCOPED = re.compile(MODULE + r"/src/(?:main|test)/java/(?:[A-Za-z0-9_]+/)*[A-Za-z0-9_]+\.java")
REVISION = re.compile(r"[a-f0-9]{40}|[a-f0-9]{64}")
DIGEST = re.compile(r"[a-f0-9]{64}")
PROFILES = {"SELECTOR": "selector", "MULTI_FILE": "multi", "PAGINATION": "pagination"}
SELECTOR_PROFILE = ROOT / "infrastructure/validation/profiles/selector-v1.json"
LOGIN_IT = "MockBankV1LoginIT"
UNIT_TESTS = ("MockBankV1MainTest", "MockBankV1TransactionsExtractorTest", "MockBankV1AccountsExtractorTest")
COMMON_TESTS = {
    "extractsAllTenTransactionsFromBothAccountsInPageOrder": 1,
    "invalidCredentialsReportAuthenticationFailureWithoutSecrets": 1,
    "validLoginReturnsReusableAuthenticatedContext": 1,
    "standaloneProcessKeepsOutputSafeWithInheritedDebugSettings": 4,
    "unsafeJavaLoggingIsRejectedBeforePlaywrightInitialization": 4,
}
STAGES = ("SOURCE", "PATCH", "ORIGINAL", "COMPILE", "TESTS", "TARGET", "PRESERVATION", "AUTHENTICATION", "FAILURE")
SANDBOX = ("--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges", "--pids-limit=256",
           "--memory=2g", "--cpus=2", "--log-driver=none", "--tmpfs", "/tmp:rw,exec,nosuid,nodev,size=384m,mode=1777")
MAVEN = ("mvn", "-o", "-B", "-q", "-ntp", "-Dmaven.repo.local=/opt/c12-m2", "-pl", MODULE, "-am")
CLASSPATH = ":".join(f"/work/source/{module}/target/classes" for module in
                     (MODULE, "bank-scripts/bank-script-api", "hintsdk")) + ":/opt/c12-libs/*"


class Invalid(Exception):
    def __init__(self, code):
        self.code = code


def digest(data):
    return hashlib.sha256(data).hexdigest()


def git(repo, *args, data=None):
    # Keep Git checkout machinery and settings out of the candidate workspace.
    return subprocess.run(["git", "-C", str(repo), *args], input=data, capture_output=True,
                          timeout=15, env={**os.environ, "GIT_CONFIG_NOSYSTEM": "1",
                                           "GIT_CONFIG_GLOBAL": os.devnull,
                                           "GIT_CEILING_DIRECTORIES": str(repo.parent),
                                           "GIT_NO_REPLACE_OBJECTS": "1"})


def reactor_poms(repo, revision):
    # Keep the pinned reactor byte-for-byte and recognize only the two reviewed module layouts.
    result = git(repo, "show", f"{revision}:pom.xml")
    if result.returncode or len(result.stdout) > 65536:
        raise Invalid("SOURCE_UNVERIFIED")
    try:
        root = ET.fromstring(result.stdout)
    except ET.ParseError as error:
        raise Invalid("SOURCE_UNVERIFIED") from error
    modules = {item.text for item in root.findall("{*}modules/{*}module")}
    expected = {path.removesuffix("/pom.xml") for path in POMS if path != "pom.xml"}
    for layout in REACTOR_LAYOUTS:
        if modules == expected.union(layout):
            return (*POMS, *(path + "/pom.xml" for path in layout))
    raise Invalid("SOURCE_UNVERIFIED")


def pinned_workspace(repo, manifests, repository, candidate, original):
    source = candidate["source"]
    revision = source["commit"]
    if source["repository"] != repository or not REVISION.fullmatch(revision) or not all(
            DIGEST.fullmatch(source[key]) for key in ("manifestSha256", "bundleDigest")):
        raise Invalid("SOURCE_UNVERIFIED")
    manifest = (manifests / (source["manifestSha256"] + ".tsv")).read_bytes()
    if len(manifest) > 8192 or digest(manifest) != source["manifestSha256"]:
        raise Invalid("SOURCE_UNVERIFIED")
    header, *rows = manifest.decode("ascii").splitlines()
    if header != f"source-v1\t{source['bundleDigest']}\t{repository}\t{revision}" or not 1 <= len(rows) <= 8:
        raise Invalid("SOURCE_UNVERIFIED")
    verified = {}
    for row in rows:
        path, sha, size = row.split("\t")
        if (path in verified or not DIGEST.fullmatch(sha) or not path.endswith(".java")
                or Path(path).is_absolute() or ".." in Path(path).parts):
            raise Invalid("SOURCE_UNVERIFIED")
        verified[path] = (sha, int(size))

    archive = git(repo, "archive", "--format=tar", revision, "--", *reactor_poms(repo, revision), *TREE)
    if archive.returncode != 0 or len(archive.stdout) > 8 * 1024 * 1024:
        raise Invalid("SOURCE_UNVERIFIED")
    with tarfile.open(fileobj=io.BytesIO(archive.stdout), mode="r:") as files:
        for member in files.getmembers():
            if not (member.isfile() or member.isdir()):
                raise Invalid("SOURCE_UNVERIFIED")
        files.extractall(original, filter="data")
    for path, (sha, size) in verified.items():
        data = (original / path).read_bytes()
        if len(data) != size or digest(data) != sha:
            raise Invalid("SOURCE_UNVERIFIED")
    return verified


def snapshot(directory):
    files = {}
    for path in directory.rglob("*"):
        if path.is_symlink() or not (path.is_file() or path.is_dir()):
            raise Invalid("PATCH_REJECTED")
        if path.is_file():
            files[path.relative_to(directory).as_posix()] = digest(path.read_bytes())
    return files


def apply_patch(original, patched, verified, candidate):
    from shutil import copytree

    diff = candidate["diff"].encode()
    if candidate["version"] != 1 or not diff or len(diff) > 48000 or digest(diff) != candidate["diffSha256"]:
        raise Invalid("PATCH_REJECTED")
    declarations = {file["path"]: file for file in candidate["files"]}
    if not declarations or len(declarations) != len(candidate["files"]):
        raise Invalid("PATCH_REJECTED")
    for path, file in declarations.items():
        if (not SCOPED.fullmatch(path) or path not in verified or file["originalSha256"] != verified[path][0]
                or not DIGEST.fullmatch(file["candidateSha256"])):
            raise Invalid("PATCH_REJECTED")

    copytree(original, patched)
    before = snapshot(patched)
    # Reject git metadata operations and check Git's parsed paths before writing any bytes.
    summary = git(patched, "apply", "--summary", "-", data=diff)
    parsed = git(patched, "apply", "--numstat", "-z", "-", data=diff)
    if summary.returncode or summary.stdout or parsed.returncode:
        raise Invalid("PATCH_REJECTED")
    try:
        names = [entry.split(b"\t", 2)[2].decode("ascii")
                 for entry in parsed.stdout.split(b"\0") if entry]
    except (IndexError, UnicodeError) as error:
        raise Invalid("PATCH_REJECTED") from error
    if len(names) != len(declarations) or set(names) != declarations.keys():
        raise Invalid("PATCH_REJECTED")
    for flags in (("--check",), ()):
        if git(patched, "apply", *flags, "-", data=diff).returncode:
            raise Invalid("PATCH_REJECTED")
    after = snapshot(patched)
    if before.keys() != after.keys() or {path for path in before if before[path] != after[path]} != declarations.keys():
        raise Invalid("PATCH_REJECTED")
    if any(after[path] != file["candidateSha256"] for path, file in declarations.items()):
        raise Invalid("PATCH_REJECTED")


def checked_profile(candidate, profile=None):
    """Validate the reviewed composite before executing or publishing it."""
    binding = candidate.get("validationProfileDigest")
    if binding is None:
        return None
    encoded = SELECTOR_PROFILE.read_bytes()
    contract = json.loads(encoded)
    if (binding not in {digest(encoded), LEGACY_SELECTOR_BINDING} or contract["version"] != 1
            or digest(Path(__file__).read_bytes()) != contract["validatorDigest"]
            or profile is not None and contract["profile"] != profile
            or candidate.get("applicationDiffSha256") != digest(
                candidate["diff"].removesuffix(contract["diff"]).encode())
            or not candidate["diff"].endswith(contract["diff"])):
        raise Invalid("PATCH_REJECTED")
    companion = contract["file"]
    tests = [entry for entry in candidate["files"] if "/src/test/" in entry["path"]]
    if tests != [companion]:
        raise Invalid("PATCH_REJECTED")
    return contract


def report_cases(xml, suite):
    root = ET.fromstring(xml)
    if root.tag != "testsuite" or root.attrib.get("name", "").rsplit(".", 1)[-1] != suite:
        raise Invalid("TESTS_FAILED")
    counts = {}
    for case in root.findall("testcase"):
        if (case.attrib.get("classname", "").rsplit(".", 1)[-1] != suite
                or any(case.find(tag) is not None for tag in ("failure", "error", "skipped"))):
            raise Invalid("TESTS_FAILED")
        name = case.attrib["name"].split("(", 1)[0].split("[", 1)[0]
        counts[name] = counts.get(name, 0) + 1
    if not counts:
        raise Invalid("TESTS_FAILED")
    return counts


def command(args, deadline, limit=96 * 1024):
    """Cap both time and retained output, and never log candidate output."""
    with subprocess.Popen(args, stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as child:
        with selectors.DefaultSelector() as selector:
            assert child.stdout is not None
            selector.register(child.stdout, selectors.EVENT_READ)
            result = bytearray()
            try:
                while selector.get_map():
                    remaining = deadline - monotonic()
                    if remaining <= 0 or not selector.select(remaining):
                        raise Invalid("TIMEOUT")
                    chunk = os.read(child.stdout.fileno(), 8192)
                    if not chunk:
                        break
                    result.extend(chunk)
                    if len(result) > limit:
                        raise Invalid("EXECUTION_FAILED")
                return child.wait(timeout=max(0, deadline - monotonic())), bytes(result)
            except subprocess.TimeoutExpired as error:
                raise Invalid("TIMEOUT") from error
            finally:
                if child.poll() is None:
                    child.kill()


class Sandbox:
    def __init__(self, stack, profile, bank_image, java_image, seconds):
        self.stack = stack
        self.deadline = monotonic() + seconds
        self.java_image = java_image
        self.bank = self.start(bank_image, ["suite", PROFILES[profile]], "--network=none", "--user=65534:65534")
        ready = ("import urllib.request; "
                 "[urllib.request.urlopen(f'http://127.0.0.1:{port}/health',timeout=1).close() "
                 "for port in range(8081,8086)]")
        until = min(monotonic() + 15, self.deadline)
        while monotonic() < until:
            if self.exec(self.bank, "python", "-c", ready, seconds=4)[0] == 0:
                break
            sleep(.2)
        else:
            raise Invalid("EXECUTION_FAILED")

    @staticmethod
    def remove(name):
        subprocess.run(["docker", "rm", "-f", name], capture_output=True, timeout=12)

    def start(self, image, args, *flags, entrypoint=None):
        name = "c12-" + uuid.uuid4().hex
        self.stack.callback(self.remove, name)
        opts = ("--entrypoint", entrypoint) if entrypoint else ()
        rc, _ = command(["docker", "run", "-d", "--rm", "--pull=never", "--init", "--name", name, *SANDBOX,
                         *flags, *opts, image, *args], min(self.deadline, monotonic() + 20))
        if rc:
            raise Invalid("EXECUTION_FAILED")
        return name

    def exec(self, name, *args, seconds=75, env=()):
        flags = [part for pair in env for part in ("-e", f"{pair[0]}={pair[1]}")]
        return command(["docker", "exec", *flags, name, *args], min(self.deadline, monotonic() + seconds))

    def java(self, source):
        name = self.start(self.java_image, ["360", "sleep", "infinity"], f"--network=container:{self.bank}",
                          "--user=1001:1001", "--tmpfs", "/work:rw,exec,nosuid,nodev,size=512m,mode=1777",
                          "--mount", f"type=bind,source={source},target=/input,readonly", entrypoint="/usr/bin/timeout")
        rc, _ = self.exec(name, "sh", "-c", "mkdir /work/source && cp -R /input/. /work/source && chmod -R u+w /work/source")
        if rc:
            raise Invalid("EXECUTION_FAILED")
        return name

    def maven(self, name, *args, port=8081, profile=""):
        rc, _ = self.exec(name, *MAVEN, "-f", "/work/source/pom.xml", *args,
                          env=(("MOCK_BANK_IT_BASE_URL", f"http://127.0.0.1:{port}"),
                               ("MOCK_BANK_IT_PROFILE", profile)), seconds=100)
        return rc == 0

    def fresh_tests(self, name, methods, port, profile, unit_tests=()):
        target = f"/work/source/{MODULE}/target"
        rc, _ = self.exec(name, "rm", "-rf", f"{target}/surefire-reports", f"{target}/failsafe-reports")
        selected = "+".join(methods)
        args = ["-Dtest=" + ",".join(unit_tests)] if unit_tests else ["-Dtest=MockBankV1MainTest"]
        if rc or not self.maven(name, "-Pmock-bank-it", *args, "-Dsurefire.failIfNoSpecifiedTests=false",
                                f"-Dit.test={LOGIN_IT}#{selected}",
                                "-Dfailsafe.failIfNoSpecifiedTests=false", "verify", port=port, profile=profile):
            raise Invalid("TESTS_FAILED")
        package = "local.bankscriptrepair.mockbank.v1."
        for kind, suite in [("failsafe", LOGIN_IT), *(("surefire", suite) for suite in unit_tests)]:
            rc, xml = self.exec(name, "cat", f"{target}/{kind}-reports/TEST-{package}{suite}.xml")
            if rc:
                raise Invalid("TESTS_FAILED")
            actual = report_cases(xml, suite)
            if suite == LOGIN_IT and actual != methods:
                raise Invalid("TESTS_FAILED")

    def check_fixture(self, contract):
        for path, sha in contract["fixtureFiles"].items():
            rc, data = self.exec(self.bank, "cat", path)
            if rc or digest(data) != sha:
                raise Invalid("SOURCE_UNVERIFIED")

    def run_script(self, name, port, password="demo_password"):
        rc, output = self.exec(name, "/opt/jdk21/bin/java", "-cp", CLASSPATH,
                               "local.bankscriptrepair.mockbank.v1.MockBankV1Main", seconds=18,
                               env=(("MOCK_BANK_BASE_URL", f"http://127.0.0.1:{port}"),
                                    ("MOCK_BANK_USERNAME", "demo_user"), ("MOCK_BANK_PASSWORD", password),
                                    ("MOCK_BANK_SELECTOR_TIMEOUT_MS", "1000"),
                                    ("MOCK_BANK_NAVIGATION_TIMEOUT_MS", "3500")))
        try:
            return rc, json.loads(output, parse_float=Decimal)
        except (ValueError, UnicodeError):
            return rc, None


def expected_snapshot(mode="default"):
    # Import only the trusted local Mock Bank fixtures. The candidate never mounts this oracle.
    sys.path.insert(0, str(ROOT / "mock-bank"))
    try:
        from app.account_data import CURRENCY
        from app.data_variations import accounts_for, transactions_for
    finally:
        sys.path.pop(0)
    accounts = accounts_for(mode)
    return {"accounts": [
        {"accountId": a.account_id, "accountNumber": a.account_number, "accountType": a.account_type,
         "balance": a.balance, "currency": a.currency, "transactions": [
             {"transactionId": t.transaction_id, "accountId": t.account_id, "date": t.transaction_date.isoformat(),
              "description": t.description, "amount": t.amount, "currency": t.currency, "type": t.transaction_type}
             for t in transactions_for(mode, a.account_id)]}
        for a in accounts], "totalBalance": sum(a.balance for a in accounts), "currency": CURRENCY}


def check_records(reply, expected):
    rc, snapshot_value = reply
    if rc or not isinstance(snapshot_value, dict):
        raise Invalid("BEHAVIOR_MISMATCH")
    if snapshot_value == expected:
        return
    try:
        actual = snapshot_value["accounts"]
        accounts = [a["accountId"] for a in actual]
        records = [(a["accountId"], t["transactionId"]) for a in actual for t in a["transactions"]]
        required = {(a["accountId"], t["transactionId"])
                    for a in expected["accounts"] for t in a["transactions"]}
        if len(accounts) != len(set(accounts)) or len(records) != len(set(records)):
            raise Invalid("DUPLICATE_RECORDS")
        if required - set(records):
            raise Invalid("MISSING_RECORDS")
    except (KeyError, ValueError, TypeError):
        pass
    raise Invalid("INCORRECT_RECORDS")


def failure_is(reply, operation, reason, selector=None):
    rc, diagnostic = reply
    return (rc == 1 and isinstance(diagnostic, dict) and diagnostic.get("operation") == operation
            and diagnostic.get("failureReason") == reason and (selector is None or diagnostic.get("selector") == selector))


def validate(candidate, profile, options, progress=None):
    stage = "SOURCE"
    passed = []

    def passed_stage():
        passed.append(stage)
        if progress is not None:
            progress(stage)

    try:
        with tempfile.TemporaryDirectory(prefix="c12-") as root, ExitStack() as stack:
            original, patched = Path(root) / "original", Path(root) / "patched"
            verified = pinned_workspace(options.repo, options.manifests, options.repository, candidate, original)
            passed_stage()
            stage = "PATCH"
            checked_profile(candidate, profile)
            apply_patch(original, patched, verified, candidate)
            passed_stage()
            stage = "ORIGINAL"
            sandbox = Sandbox(stack, profile, options.bank_image, options.java_image, options.seconds)
            base = sandbox.java(original)
            if not sandbox.maven(base, "-DskipTests", "compile"):
                raise Invalid("SOURCE_UNVERIFIED")
            expected = expected_snapshot()
            original_run = sandbox.run_script(base, 8082)
            if profile == "PAGINATION":
                prefix = {**expected, "accounts": [{**a, "transactions": a["transactions"][:2]}
                                                    for a in expected["accounts"]]}
                if original_run != (0, prefix):
                    raise Invalid("BASELINE_MISMATCH")
            elif not failure_is(original_run, "LOGIN", "SELECTOR_MISMATCH", "#loginForm"):
                raise Invalid("BASELINE_MISMATCH")
            passed_stage()
            stage = "COMPILE"
            repair = sandbox.java(patched)
            if not sandbox.maven(repair, "-DskipTests", "compile"):
                raise Invalid("COMPILE_FAILED")
            passed_stage()
            stage = "TESTS"
            contract = checked_profile(candidate, profile)
            if contract:
                sandbox.check_fixture(contract)
                overlay = {**COMMON_TESTS, "v2SupportsVerifiedReplacementLoginForm": 1}
                sandbox.fresh_tests(repair, overlay, 8081, "selector", UNIT_TESTS)
                native = {name: overlay[name] for name in (
                    "validLoginReturnsReusableAuthenticatedContext",
                    "invalidCredentialsReportAuthenticationFailureWithoutSecrets",
                    "v2SupportsVerifiedReplacementLoginForm",
                    "standaloneProcessKeepsOutputSafeWithInheritedDebugSettings",
                )}
                sandbox.fresh_tests(repair, {**native, "rejectsUntrustedLoginStructure": 5}, 8085, "native")
            else:
                # Historical candidates keep their stored patch and profile. Only
                # require the positive repair test where their patch supplied it.
                methods = {"extractsAllTenTransactionsFromBothAccountsInPageOrder": 1,
                           "invalidCredentialsReportAuthenticationFailureWithoutSecrets": 1}
                if "v2SupportsVerifiedReplacementLoginForm" in candidate["diff"]:
                    methods["v2SupportsVerifiedReplacementLoginForm"] = 1
                sandbox.fresh_tests(repair, methods, 8081, "", UNIT_TESTS)
            passed_stage()
            stage = "TARGET"
            check_records(sandbox.run_script(repair, 8082), expected)
            passed_stage()
            stage = "PRESERVATION"
            check_records(sandbox.run_script(repair, 8083), expected_snapshot("expanded"))
            passed_stage()
            stage = "AUTHENTICATION"
            if not failure_is(sandbox.run_script(repair, 8083, "invalid-synthetic-credential"),
                              "LOGIN", "AUTHENTICATION_FAILED"):
                raise Invalid("BEHAVIOR_MISMATCH")
            passed_stage()
            stage = "FAILURE"
            if not failure_is(sandbox.run_script(repair, 8084), "GET_TRANSACTIONS", "SELECTOR_MISMATCH",
                              "#transactionsTable"):
                raise Invalid("BEHAVIOR_MISMATCH")
            passed_stage()
        return {"code": "OK", "stage": stage, "passed": passed}
    except Invalid as error:
        return {"code": error.code, "stage": stage, "passed": passed}
    except subprocess.TimeoutExpired:
        return {"code": "TIMEOUT", "stage": stage, "passed": passed}
    except (KeyError, ValueError, OSError, ET.ParseError, tarfile.TarError):
        code = {"SOURCE": "SOURCE_UNVERIFIED", "PATCH": "PATCH_REJECTED"}.get(stage, "EXECUTION_FAILED")
        return {"code": code, "stage": stage, "passed": passed}


def request(port, token, path, payload=None):
    data = None if payload is None else json.dumps(payload)
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=8)
    try:
        connection.request("POST", "/internal/v1/validation/" + path, body=data,
                           headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"})
        response = connection.getresponse()
        if response.status == 204:
            return None
        raw = response.read(80001)
        if response.status != 200 or len(raw) > 80000:
            raise RuntimeError(f"Validation API status {response.status}")
        return json.loads(raw)
    finally:
        connection.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=ROOT)
    parser.add_argument("--manifests", type=Path, required=True)
    parser.add_argument("--repository", default="bank-script-repair")
    parser.add_argument("--port", type=int, default=8083)
    parser.add_argument("--bank-image", default="c12-mock-bank:local")
    parser.add_argument("--java-image", default="c12-java:local")
    parser.add_argument("--seconds", type=int, default=250, choices=range(1, 301), metavar="1..300")
    parser.add_argument("--once", action="store_true")
    options = parser.parse_args()
    options.repo = options.repo.resolve(strict=True)
    token = os.environ["INCIDENT_VALIDATION_WORKER_TOKEN"]
    if not re.fullmatch(r"[A-Za-z0-9_-]{32,256}", token):
        parser.error("Invalid validation worker token")
    while True:
        job = request(options.port, token, "claim")
        if job is not None:
            candidate = job["candidate"]
            job_id = str(uuid.UUID(candidate["job"]))
            report = validate(candidate, job["profile"], options,
                              progress=lambda stage: request(options.port, token, job_id + "/progress",
                                                             {"key": job["key"], "stage": stage}))
            for attempt in range(3):
                try:
                    result = request(options.port, token, job_id + "/finish", {"key": job["key"], "report": report})
                    break
                except (OSError, http.client.HTTPException):
                    if attempt == 2:
                        raise
                    sleep(.5)
            print(json.dumps({"job": job_id, "state": result["state"], **report}), flush=True)
        if options.once:
            return
        if job is None:
            sleep(2)


if __name__ == "__main__":
    main()
