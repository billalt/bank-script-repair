"""Local development stack. All mutable state belongs to one checkout and profile."""
import argparse
import observability
import ast
import base64
from contextlib import ExitStack
import datetime
from decimal import Decimal
import fcntl
import hashlib
import hmac
import io
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import ssl
import stat
import subprocess
import sys
import tempfile
import tarfile
import time
import uuid
from xml.etree import ElementTree
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import HTTPRedirectHandler, HTTPSHandler, ProxyHandler, Request, build_opener

from artifact import atomic, digest, existing_release_source, provision_release, publish, revision_path, verify

ROOT = Path.cwd()
LOCAL = ROOT / "infrastructure/local"
BANK = ROOT / "mock-bank"
WORKER = ROOT / "infrastructure/bank-connectivity-worker"
CONTEXT = ROOT / "bank-connectivity-worker/target/docker"
BUNDLE = ROOT / "bank-scripts/mock-bank-v1/target/artifact-bundle"
API = "bank-scripts/bank-script-api"
SCRIPT_MODULE = "bank-scripts/mock-bank-v1"
# Maven may rebuild upstream modules in the selected reactor. Only selected
# outputs are promoted into the local cache.
BUILD_GROUPS = {
    "snapshot-service": ("snapshot-service", "hintsdk", API, "infrastructure/observability/java"),
    "incident-manager": ("incident-manager", "hintsdk", API, "infrastructure/observability/java"),
    "bank-connectivity-runtime": ("bank-connectivity-runtime", "bank-connectivity-worker", "hintsdk", API, "infrastructure/observability/java"),
    "worker-context": ("bank-connectivity-worker", "hintsdk", API),
    "bank-script": (SCRIPT_MODULE, "hintsdk", API),
}
BUILD_PROFILES = {"worker-context": "docker-worker", "bank-script": "artifact-bundle"}
APPS = ("snapshot-service", "bank-connectivity-runtime", "incident-manager")
SERVICES = ("redis", "postgres", "minio", "kafka")
HOST_SERVICES = ("bank", "snapshot", "bcr", "incident", "investigation", "coding", "knowledge", "validation", "publisher", "dashboard")
DATA_MOUNTS = {
    "redis": ("redis-sampling", "/data"),
    "postgres": ("snapshot-postgres", "/var/lib/postgresql/data"),
    "minio": ("snapshot-minio", "/data"),
    "kafka": ("snapshot-kafka", "/var/lib/kafka/data"),
}
VOLUMES = tuple(volume for volume, _ in DATA_MOUNTS.values())
PUBLISHED_PORTS = {"redis": {6379: "redis"}, "postgres": {5432: "postgres"},
                   "minio": {9000: "minio", 9001: "console"}, "kafka": {9092: "kafka"}}
PORTS = {
    "bank": (18081, ("DEV_BANK_PORT",)), "snapshot": (18082, ("DEV_SNAPSHOT_PORT",)),
    "bcr": (18080, ("DEV_BCR_PORT", "DEV_NGWI_PORT")),
    "redis": (16380, ("DEV_REDIS_PORT", "BCR_REDIS_PORT", "NGWI_REDIS_PORT")),
    "postgres": (15433, ("SNAPSHOT_DB_PORT",)), "minio": (29000, ("SNAPSHOT_MINIO_PORT",)),
    "console": (29001, ("SNAPSHOT_MINIO_CONSOLE_PORT",)),
    "kafka": (19092, ("SNAPSHOT_KAFKA_PORT",)),
    "incident": (18083, ("DEV_INCIDENT_PORT",)),
    "dashboard": (18084, ("DEV_DASHBOARD_PORT",)),
}
SECRETS = ("SNAPSHOT_DB_USER", "SNAPSHOT_DB_PASSWORD", "SNAPSHOT_MINIO_ROOT_USER",
           "SNAPSHOT_MINIO_ROOT_PASSWORD", "SNAPSHOT_S3_ACCESS_KEY", "SNAPSHOT_S3_SECRET_KEY",
           "SNAPSHOT_API_TOKEN", "BCR_EVIDENCE_ALIAS_KEY", "MOCK_BANK_SESSION_SECRET",
           "DASHBOARD_OPERATOR_PASSWORD", "DASHBOARD_REVIEWER_PASSWORD", "DASHBOARD_REVIEWER_TOKEN",
           "INVESTIGATION_WORKER_TOKEN", "INVESTIGATION_OPERATOR_TOKEN", "VALIDATION_WORKER_TOKEN",
           "REVIEW_PUBLISHER_TOKEN")
OPERATOR_TOKEN = "INCIDENT_INVESTIGATION_OPERATOR_TOKEN"
LABEL = "local.bcr.owner"
LEGACY_LABEL = "local.ngwi.owner"
LEGACY_RUNTIME = "ngwi"
LEGACY_ALIAS_KEY = "NGWI_EVIDENCE_ALIAS_KEY"
# Reviewed synthetic Mock Bank selector literals. V2 retains different IDs for
# all login controls; only these identifiers may survive DOM sanitization as
# executable-selector evidence.
SELECTORS = "loginForm,sign-in-form,sign-in-username,sign-in-password,submit-login,accountsList,account-overview,transactionsTable,transaction-history"
NORMALIZATION_SELECTORS = (
    "totalBalance,amount,transaction-row,transaction-id,transaction-date,transaction-description,"
    "transaction-amount,transaction-type,transaction-currency,account-item,account-type,number,"
    "account-number,balance,account-balance,account-currency,transactions-link"
)
BUCKET = "bcr-snapshots"
KAFKA_TOPICS = ("ngwi.snapshot.observed.v1", "ngwi.snapshot.observed.dlq.v1",
                "ngwi.snapshot.stored.v1", "ngwi.snapshot.failure-stored.v1",
                "ngwi.incident.diagnosis-requested.v1", "ngwi.incident.failure.dlq.v1", "ngwi.snapshot.observed.v2",
                "ngwi.snapshot.failure-stored.v2", "ngwi.snapshot.failure-stored.v3")
KAFKA_INTERNAL = "127.0.0.1:19092"
LOCAL_AI_RESERVATION_CAP = 1_120_000
RELEASE_FAILURE_POLICIES = (
    {"operation": "LOGIN", "reason": "SELECTOR_MISMATCH", "id": "login.selector-policy",
     "category": "LAYOUT_CANDIDATE"},
    {"operation": "GET_TRANSACTIONS", "reason": "SELECTOR_MISMATCH", "id": "transactions.selector-policy",
     "category": "LAYOUT_CANDIDATE"},
)
TERMINAL_FAILURE_POLICIES = (
    ("LOGIN", "AUTHENTICATION_FAILED", "login.check-authentication", "AUTHENTICATION"),
    ("START_BROWSER", "BROWSER_START_FAILED", "browser.start-failed", "INFRASTRUCTURE"),
    ("CLEANUP", "CLEANUP_FAILED", "browser.cleanup-failed", "INFRASTRUCTURE"),
)
REPAIR_INVENTORY = (
    "bank-scripts/mock-bank-v1/src/main/java/local/bankscriptrepair/mockbank/v1/MockBankV1Login.java",
    "bank-scripts/mock-bank-v1/src/main/java/local/bankscriptrepair/mockbank/v1/MockBankV1Script.java",
    "bank-scripts/mock-bank-v1/src/test/java/local/bankscriptrepair/mockbank/v1/MockBankV1LoginIT.java",
    "bank-scripts/bank-script-api/src/main/java/local/bankscriptrepair/bankscript/api/BankScriptConfig.java",
)


ACCOUNTS_POLICY = ({"operation": "GET_ACCOUNTS", "reason": "SELECTOR_MISMATCH",
                    "id": "accounts.selector-policy", "category": "LAYOUT_CANDIDATE"},)
ACCOUNTS_SOURCE = (
    REPAIR_INVENTORY[1], REPAIR_INVENTORY[2],
    *(f"bank-scripts/mock-bank-v1/src/main/java/local/bankscriptrepair/mockbank/v1/{name}.java"
      for name in ("MockBankV1AccountsExtractor", "V1Selectors", "V1PageReader")),
)

TRANSACTIONS_SOURCE = (
    REPAIR_INVENTORY[1], REPAIR_INVENTORY[2],
    *(f"bank-scripts/mock-bank-v1/src/main/java/local/bankscriptrepair/mockbank/v1/{name}.java"
      for name in ("MockBankV1TransactionsExtractor", "V1Selectors", "V1PageReader", "MockBankV1AccountsExtractor")),
    "bank-scripts/mock-bank-v1/src/test/java/local/bankscriptrepair/mockbank/v1/MockBankV1TransactionsIT.java",
)

VALIDATION_BANK_OVERLAYS = ("mock-bank/app/main.py", "mock-bank/app/validation_layout.py",
                            "mock-bank/app/layout_manager.py", "mock-bank/app/accounts_layout.py",
                            "mock-bank/app/accounts_server.py", "mock-bank/app/transactions_layout.py",
                            "infrastructure/validation/bank.py", "infrastructure/validation/accounts_bank.py",
                            "infrastructure/validation/transactions_bank.py",
                            "infrastructure/validation/legacy_layout_manager.py")


def save(path, value):
    atomic(path, (json.dumps(value, indent=2, sort_keys=True) + "\n").encode())


def read(path):
    return json.loads(path.read_text())


def resolve_embedding_model_dir(value):
    """Resolve INCIDENT_EMBEDDING_DIR as the prepared model directory itself."""
    path = Path(value).expanduser().resolve(strict=True)
    if (not path.is_dir() or not (path / "config.json").is_file()
            or not (path / "model.safetensors").is_file()):
        raise RuntimeError("Configured local embedding model is not prepared")
    return path


def extract_trusted_archive(archive, destination):
    """Extract a git archive with equivalent path/link checks on Python 3.11 and 3.12."""
    root = Path(destination).resolve()
    with tarfile.open(fileobj=io.BytesIO(archive)) as bundle:
        members = bundle.getmembers()
        for member in members:
            target = (root / member.name).resolve()
            if (target != root and root not in target.parents) or member.issym() or member.islnk():
                raise RuntimeError("Pinned source archive contains an unsafe path or link")
            if not (member.isfile() or member.isdir()):
                raise RuntimeError("Pinned source archive contains an unsupported entry")
        bundle.extractall(root, members=members)


def parse_ipv4_route(value):
    """Parse the abbreviated IPv4 network notation emitted by macOS netstat."""
    address, slash, prefix = value.partition("/")
    parts = address.split(".")
    if not 1 <= len(parts) <= 4 or not all(part.isdecimal() and 0 <= int(part) <= 255 for part in parts):
        return None
    if slash:
        if not prefix.isdecimal() or not 0 <= int(prefix) <= 32:
            return None
        bits = int(prefix)
    else:
        bits = min(32, len(parts) * 8)
    expanded = ".".join([*parts, *(["0"] * (4 - len(parts)))])
    return ipaddress.ip_network(f"{expanded}/{bits}", strict=False)


def select_local_subnets(used, routes):
    occupied = [ipaddress.ip_network(value, strict=False) for value in (*used, *routes)]
    for second in range(240, 256):
        for third in range(0, 256, 2):
            pair = (ipaddress.ip_network(f"10.{second}.{third}.0/24"),
                    ipaddress.ip_network(f"10.{second}.{third + 1}.0/24"))
            if not any(candidate.overlaps(existing) for candidate in pair for existing in occupied):
                return tuple(str(candidate) for candidate in pair)
    raise RuntimeError("No non-overlapping local Docker subnets are available")


def fingerprint(paths, extra=""):
    result = hashlib.sha256(extra.encode())
    for root in paths:
        files = sorted(root.rglob("*")) if root.is_dir() else [root]
        for path in files:
            if path.is_file() and not any(part == "__pycache__" for part in path.parts):
                name = str(path.relative_to(root)) if root.is_dir() else path.name
                result.update(f"{root.name}/{name}\0{digest(path)}\n".encode())
    return result.hexdigest()


def build_keys():
    common = fingerprint([ROOT / "pom.xml", ROOT / "mvnw", ROOT / ".mvn"], "local-maven-v2")
    modules = {module for group in BUILD_GROUPS.values() for module in group}
    keys = {module: fingerprint([ROOT / module / "pom.xml", ROOT / module / "src/main"])
            for module in modules}
    return {
        group: fingerprint(
            [WORKER / "Dockerfile"] if group == "worker-context" else
            [LOCAL / "artifact.py"] if group == "bank-script" else [],
            "\n".join([common, group, *(keys[module] for module in dependencies)]),
        )
        for group, dependencies in BUILD_GROUPS.items()
    }


def context_digest(directory):
    jars = [directory / "bank-connectivity-worker.jar", *sorted((directory / "lib").glob("*.jar"))]
    paths = [directory / "Dockerfile", *jars]
    if (directory.is_symlink() or (directory / "lib").is_symlink() or len(jars) < 2
            or any(path.is_symlink() or not path.is_file() or path.stat().st_mode & 0o004 == 0 for path in paths)
            or (directory / "lib").stat().st_mode & 0o005 != 0o005):
        raise ValueError("Worker build context is incomplete or unreadable")
    return fingerprint([directory], "worker-context-v2")


def canonical_policy(value):
    if isinstance(value, list):
        return sorted((canonical_policy(item) for item in value),
                      key=lambda item: json.dumps(item, sort_keys=True))
    if isinstance(value, dict):
        return {key: canonical_policy(item) for key, item in value.items()}
    return value


def minio_resource(result, absent_code):
    if result.get("status") == "success":
        return result
    details = result.get("error", {}).get("cause", {}).get("error", {})
    if isinstance(details, dict) and details.get("Code") == absent_code:
        return None
    raise RuntimeError("Could not verify MinIO resource ownership or permissions")


def poll(predicate, seconds):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        try:
            value = predicate()
            if value:
                return value
        except (OSError, HTTPError):
            pass
        time.sleep(0.25)
    return None


def wait_for(label, predicate, seconds):
    value = poll(predicate, seconds)
    if not value:
        raise RuntimeError(f"{label} did not become ready within {seconds}s")
    return value


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, request, fp, code, message, headers, newurl):
        return None


def http(url, data=None, method=None, ca=None, token=None, timeout=2):
    headers = {"Content-Type": "application/json"}
    if token is not None:
        headers["Authorization"] = "Bearer " + token
    request = Request(url, None if data is None else json.dumps(data).encode(), headers, method=method)
    context = ssl.create_default_context(cafile=str(ca)) if ca else None
    opener = build_opener(ProxyHandler({}), NoRedirect(), HTTPSHandler(context=context))
    with opener.open(request, timeout=timeout) as response:
        return response.read(1024 * 1024)


class DockerNetworkPoolExhausted(OSError):
    """Docker cannot allocate a subnet from its default pools."""


def publication_configuration(isolated):
    if isolated:
        return "SIMULATED", "", None
    mode = os.environ.get("DEV_PUBLICATION_MODE", "SIMULATED")
    if mode == "SIMULATED":
        return mode, "", None
    if mode != "GITHUB":
        raise ValueError("DEV_PUBLICATION_MODE must be SIMULATED or GITHUB")
    repository = os.environ.get("DEV_GITHUB_REPOSITORY", "")
    if (not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9-]*/[A-Za-z0-9_.-]+", repository)
            or repository.endswith(("/.", "/..", ".git"))):
        raise ValueError("DEV_GITHUB_REPOSITORY must be OWNER/REPO")
    token_path = Path(os.environ.get("DEV_GITHUB_TOKEN_FILE", "")).expanduser().absolute()
    try:
        info = token_path.lstat()
    except OSError:
        raise ValueError("DEV_GITHUB_TOKEN_FILE must name a private token file") from None
    if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077:
        raise ValueError("DEV_GITHUB_TOKEN_FILE must be an owner-only regular file")
    resolved = token_path.resolve()
    if ROOT in resolved.parents and ROOT / ".local" not in resolved.parents:
        raise ValueError("Keep the GitHub token outside the checkout or under the ignored .local directory")
    return mode, repository, resolved


class Stack:
    publication_mode = "SIMULATED"
    publication_repository = ""
    pause_ai_workers = False

    def __init__(self, state, project, isolated=False, requested_mode=None):
        self.observability_ports = None
        self.enable_observability = False
        self.state = state
        self.project = project
        self.isolated = isolated
        self.requested_mode = requested_mode
        self.execution_mode = requested_mode or "offline"
        self.run_evidence_smoke = isolated and os.environ.get("DEV_RUN_EVIDENCE_SMOKE") == "true"
        self.classified_smoke = isolated and os.environ.get("DEV_CLASSIFIED_SMOKE") == "true"
        self.normalized_failures = isolated or os.environ.get("DEV_NORMALIZED_FAILURES") == "true"
        self.trusted_selectors = f"{SELECTORS},{NORMALIZATION_SELECTORS}" if self.normalized_failures else SELECTORS
        if not re.fullmatch(r"[a-z][a-z0-9-]{0,37}", project):
            raise ValueError("DEV_PROJECT must be a short lowercase Compose project name")
        state.mkdir(mode=0o700, parents=True, exist_ok=True)
        if state.stat().st_uid != os.getuid() or stat.S_IMODE(state.stat().st_mode) != 0o700:
            raise ValueError("Local state must be owned by you and have mode 0700")
        self.log_path = state / "setup.log"
        self.config = state / "environment.json"
        self.cache_path = state / "build.json"
        self.cert = state / "tls"
        self.ca = self.cert / "ca.crt"
        self.catalog = state / "catalog.json"
        self.artifacts = state / "artifacts"
        self.network = project + "-worker"
        self.overlay = state / "compose.json"

    def cmd(self, args, timeout=30, env=None, capture=False, check=True, private=False, input=None, umask=-1, cwd=ROOT):
        # Docker, build and TLS commands may be interrupted without leaving a
        # usable cache record. The next run verifies actual resources.
        with self.log_path.open("ab") as log:
            result = subprocess.run(
                [str(arg) for arg in args], cwd=cwd,
                env=dict(os.environ, **(env or {})), input=input, timeout=timeout, umask=umask,
                stdout=subprocess.PIPE if capture else (subprocess.DEVNULL if private else log),
                stderr=subprocess.PIPE if private else log,
            )
        if check and result.returncode:
            if args[0] == "docker" and private and b"all predefined address pools have been fully subnetted" in result.stderr:
                raise DockerNetworkPoolExhausted("Docker default network address pools are exhausted")
            raise RuntimeError(f"{Path(args[0]).name} command failed (exit {result.returncode})")
        return result.stdout.decode().strip() if capture and result.returncode == 0 else (
            None if capture else result.returncode
        )

    def docker(self, *args, **kwargs):
        return self.cmd(["docker", *args], **kwargs)

    @property
    def legacy_profile(self):
        return LEGACY_RUNTIME in getattr(self, "settings", {}).get("ports", {})

    @property
    def owner_label(self):
        return LEGACY_LABEL if self.legacy_profile else LABEL

    @property
    def incident_user(self):
        return "ngwi_incident" if self.legacy_profile else "bcr_incident"

    @property
    def bucket(self):
        return "ngwi-snapshots" if self.legacy_profile else BUCKET

    def service_slot(self, name):
        return LEGACY_RUNTIME if name == "bcr" and self.legacy_profile else name

    def profile_secret(self, key):
        return LEGACY_ALIAS_KEY if key == "BCR_EVIDENCE_ALIAS_KEY" and self.legacy_profile else key

    def profile_port(self, name):
        return self.service_slot(name)

    def resources(self):
        selector = f"label=com.docker.compose.project={self.project}"
        for kind, listing, expected in (
            ("container", ("ps", "-aq"), [f"{self.project}-{name}-1" for name in SERVICES]),
            ("volume", ("volume", "ls", "-q"), [f"{self.project}_{name}" for name in VOLUMES]),
            ("network", ("network", "ls", "-q"), [f"{self.project}_default"]),
        ):
            found = self.docker(*listing, "--filter", selector, capture=True).splitlines()
            for item in set(found + expected):
                location = ".Config.Labels" if kind == "container" else ".Labels"
                owner = self.docker(kind, "inspect", "--format",
                                    "{{index " + location + ' "' + self.owner_label + '"}}', item,
                                    capture=True, private=True, check=item in found)
                if owner is not None:
                    yield owner

    def ownership(self):
        for owner in self.resources():
            if owner != self.settings["owner"]:
                raise RuntimeError("Compose project contains resources with uncertain ownership")
        owner = self.docker("network", "inspect", "--format", '{{index .Labels "' + self.owner_label + '"}}',
                            self.network, capture=True, check=False, private=True)
        if owner is not None and owner != self.settings["owner"]:
            raise RuntimeError("Worker network is already owned by another environment")
        return owner

    def remove_idle_worker_network(self, name, owner, label=None):
        result = self.docker("network", "inspect", name, capture=True, check=False, private=True)
        if result is None:
            return False
        network, = json.loads(result)
        identifier = network.get("Id", "")
        if (network.get("Name") != name or network.get("Driver") != "bridge"
                or (network.get("Labels") or {}).get(label or self.owner_label) != owner
                or network.get("Containers") or not re.fullmatch(r"[a-f0-9]{64}", identifier)):
            return False
        self.docker("network", "rm", identifier, private=True)
        return True

    def remove_idle_test_project_network(self, name, owner, label=None):
        result = self.docker("network", "inspect", name, capture=True, check=False, private=True)
        if result is None:
            return False
        network, = json.loads(result)
        labels = network.get("Labels") or {}
        identifier = network.get("Id", "")
        if (network.get("Name") != name or network.get("Driver") != "bridge"
                or labels.get("com.docker.compose.project") != name.removesuffix("_default")
                or labels.get("com.docker.compose.network") != "default"
                or labels.get(label or self.owner_label) != owner or network.get("Containers")
                or not re.fullmatch(r"[a-f0-9]{64}", identifier)):
            return False
        self.docker("network", "rm", identifier, private=True)
        return True

    def reclaim_test_networks(self):
        reclaimed = 0
        states = (*self.state.parent.glob("bcr-test-*"), *self.state.parent.glob("ngwi-test-*"))
        for state in sorted(states):
            config = state / "environment.json"
            if (state == self.state or state.is_symlink()
                    or not re.fullmatch(r"(?:bcr|ngwi)-test-[a-z0-9][a-z0-9-]{0,28}", state.name)
                    or config.is_symlink() or not config.is_file()):
                continue
            try:
                settings = read(config)
            except (OSError, ValueError):
                continue
            owner = settings.get("owner", "")
            if (settings.get("project") != state.name or settings.get("checkout") != str(ROOT)
                    or not re.fullmatch(r"[a-f0-9]{32}", owner)):
                continue
            # A stale socket pathname is not evidence of a live owner. Query
            # each owner endpoint read-only and preserve any state with a
            # responding managed process.
            candidate = Stack(state, state.name, isolated=True)
            candidate.settings = settings
            if any(candidate.owner(service) is not None for service in HOST_SERVICES):
                continue
            running = self.docker("ps", "-q", "--filter", f"label=com.docker.compose.project={state.name}", capture=True)
            if not running:
                if self.remove_idle_worker_network(state.name + "-worker", owner, candidate.owner_label):
                    reclaimed += 1
                if self.remove_idle_test_project_network(state.name + "_default", owner, candidate.owner_label):
                    reclaimed += 1
        return reclaimed

    def setup(self, create=False):
        if self.config.exists():
            if self.config.is_symlink() or stat.S_IMODE(self.config.stat().st_mode) != 0o600:
                raise RuntimeError("Persisted local credentials must have mode 0600")
            self.settings = read(self.config)
            if self.settings["project"] != self.project or self.settings["checkout"] != str(ROOT):
                raise RuntimeError("State directory belongs to another project or checkout")
            stored_mode = self.settings.get("execution_mode", "offline")
            if stored_mode not in ("offline", "live"):
                raise RuntimeError("Persisted execution mode is invalid")
            self.execution_mode = self.requested_mode or stored_mode
            if self.execution_mode != stored_mode and any(self.service_locked(name) for name in HOST_SERVICES):
                raise RuntimeError("Cannot change AI execution mode while managed services are running; shut down first")
            if self.execution_mode != stored_mode:
                self.settings["execution_mode"] = self.execution_mode
                save(self.config, self.settings)
            if OPERATOR_TOKEN not in self.settings:
                self.settings[OPERATOR_TOKEN] = secrets.token_hex(32)
                save(self.config, self.settings)
            changed = False
            for key in SECRETS:
                key = self.profile_secret(key)
                if key not in self.settings:
                    self.settings[key] = secrets.token_urlsafe(24)
                    changed = True
            if changed:
                save(self.config, self.settings)
            if not all(re.fullmatch(r"[A-Za-z0-9_-]{6,128}", self.settings.get(self.profile_secret(key), ""))
                       for key in SECRETS):
                raise RuntimeError("Persisted credentials are incomplete or invalid")
            if not re.fullmatch(r"[A-Za-z0-9_-]{64,128}", self.settings.get(OPERATOR_TOKEN, "")):
                raise RuntimeError("Persisted reporting operator credential is invalid")
            missing = [name for name in PORTS if self.profile_port(name) not in self.settings["ports"]]
            if create and missing:
                self.ownership()
                for name in missing:
                    default, overrides = PORTS[name]
                    port = 0 if self.isolated else int(os.environ.get(overrides[0], default))
                    if not self.isolated and (not 1 <= port <= 65535 or port in self.settings["ports"].values()):
                        raise ValueError(f"Invalid or conflicting {name} port")
                    with socket.socket() as listener:
                        listener.bind(("127.0.0.1", port))
                        self.settings["ports"][name] = listener.getsockname()[1]
                save(self.config, self.settings)
            if create and not self.isolated:
                for name, (_, overrides) in PORTS.items():
                    for override in overrides:
                        if override in os.environ and int(os.environ[override]) != self.settings["ports"][self.profile_port(name)]:
                            raise RuntimeError(f"{override} differs from the persisted port")
        elif create:
            if list(self.resources()):
                raise RuntimeError("Compose resources exist without persisted credentials and ownership")
            if self.docker("network", "inspect", self.network, check=False, private=True) == 0:
                raise RuntimeError("Worker network exists without persisted ownership")
            ports = {}
            with ExitStack() as sockets:
                for name, (default, overrides) in PORTS.items():
                    values = {int(os.environ[key]) for key in overrides if key in os.environ and not self.isolated}
                    if not self.isolated and (len(values) > 1 or any(not 1 <= port <= 65535 for port in values)):
                        raise ValueError(f"Invalid or conflicting port overrides for {name}")
                    listener = sockets.enter_context(socket.socket())
                    listener.bind(("127.0.0.1", 0 if self.isolated else next(iter(values), default)))
                    ports[name] = listener.getsockname()[1]
            network_ids = self.docker("network", "ls", "-q", capture=True).splitlines()
            used_subnets = []
            if network_ids:
                networks = json.loads(self.docker("network", "inspect", *network_ids,
                                                  capture=True, private=True))
                used_subnets = [config["Subnet"] for network in networks
                                for config in (network.get("IPAM", {}).get("Config") or [])
                                if config.get("Subnet")]
            route_output = self.cmd(["netstat", "-rn", "-f", "inet"], capture=True, check=False) or ""
            route_subnets = [route for line in route_output.splitlines()
                             if line.split() and line.split()[0] != "default"
                             for route in [parse_ipv4_route(line.split()[0])] if route is not None]
            compose_subnet, worker_subnet = select_local_subnets(used_subnets, route_subnets)
            self.execution_mode = self.requested_mode or "offline"
            self.settings = dict(project=self.project, checkout=str(ROOT), owner=secrets.token_hex(16), ports=ports,
                                 execution_mode=self.execution_mode, compose_subnet=compose_subnet,
                                 worker_subnet=worker_subnet)
            for key in SECRETS:
                self.settings[key] = secrets.token_hex(32)
            self.settings[OPERATOR_TOKEN] = secrets.token_hex(32)
            for key in ("SNAPSHOT_DB_USER", "SNAPSHOT_MINIO_ROOT_USER", "SNAPSHOT_S3_ACCESS_KEY"):
                self.settings[key] = "bcr" + secrets.token_hex(8)
            save(self.config, self.settings)
        else:
            return False
        self.ports = {name: self.settings["ports"].get(self.profile_port(name), default)
                      for name, (default, _) in PORTS.items()}
        self.env = {key: self.settings[self.profile_secret(key)] for key in SECRETS}
        self.env[OPERATOR_TOKEN] = self.settings[OPERATOR_TOKEN]
        cluster_id = base64.urlsafe_b64encode(bytes.fromhex(self.settings["owner"])).decode().rstrip("=")
        self.env.update(SNAPSHOT_KAFKA_CLUSTER_ID=cluster_id, SNAPSHOT_KAFKA_PORT=str(self.ports["kafka"]),
                        BCR_REDIS_PORT=str(self.ports["redis"]), SNAPSHOT_DB_PORT=str(self.ports["postgres"]),
                        SNAPSHOT_MINIO_PORT=str(self.ports["minio"]),
                        SNAPSHOT_MINIO_CONSOLE_PORT=str(self.ports["console"]),
                        SNAPSHOT_DB_URL=f'jdbc:postgresql://127.0.0.1:{self.ports["postgres"]}/snapshots',
                        SNAPSHOT_S3_ENDPOINT=self.url("minio"), SNAPSHOT_S3_BUCKET=self.bucket)
        self.ownership()
        labels = {"labels": {self.owner_label: self.settings["owner"]}}
        compose_network = {**labels}
        if self.settings.get("compose_subnet"):
            compose_network["ipam"] = {"config": [{"subnet": self.settings["compose_subnet"]}]}
        overlay = {"services": dict.fromkeys(SERVICES, labels), "volumes": dict.fromkeys(VOLUMES, labels),
                   "networks": {"default": compose_network}}
        if not self.overlay.exists() or read(self.overlay) != overlay:
            save(self.overlay, overlay)
        return True

    def compose(self, *args, **kwargs):
        try:
            return self.docker("compose", "-p", self.project, "-f", "infrastructure/compose.yaml",
                               "-f", "infrastructure/compose.storage.yaml", "-f", "infrastructure/compose.kafka.yaml",
                               "-f", self.overlay,
                               *args, env=self.env, private=True, **kwargs)
        except (RuntimeError, subprocess.TimeoutExpired) as error:
            raise RuntimeError(f"Compose {args[0]} failed for {self.project}") from error

    def url(self, name):
        scheme = "https" if name == "bank" else "http"
        return f"{scheme}://127.0.0.1:{self.ports[name]}"

    def prerequisites(self):
        for tool in ("java", "docker", "uv", "openssl", "node", "npm"):
            if shutil.which(tool) is None:
                raise RuntimeError(f"Required executable missing: {tool}")
        # Java writes version and properties to stderr.
        result = subprocess.run(["java", "-version"], capture_output=True, text=True, timeout=15, check=True)
        if not re.search(r'version "21(?:[."]|$)', result.stderr):
            raise RuntimeError("Java 21 must be on PATH")
        self.docker("compose", "version")
        engine = self.docker("info", "--format", "{{.Architecture}} {{.OperatingSystem}}", capture=True)
        if not engine.startswith(("aarch64 ", "arm64 ")) or "Docker Desktop" not in engine:
            raise RuntimeError("This workflow requires native ARM64 Docker Desktop")
        endpoint = os.environ.get("DOCKER_HOST") if not os.environ.get("DOCKER_CONTEXT") else None
        if not endpoint:
            endpoint = self.docker("context", "inspect", "--format", "{{.Endpoints.docker.Host}}", capture=True)
        if not endpoint.startswith("unix://") or not Path(endpoint[7:]).is_socket():
            raise RuntimeError("Docker must use an accessible local Unix socket")
        self.socket = endpoint[7:]

    def certificates(self):
        if not self.cert.exists():
            with tempfile.TemporaryDirectory(dir=self.state, prefix=".tls-") as tmp:
                stage = Path(tmp) / "tls"
                stage.mkdir()
                self.cmd(["openssl", "req", "-x509", "-newkey", "rsa:3072", "-nodes", "-sha256",
                          "-days", "3650", "-subj", "/CN=BCR local development CA",
                          "-addext", "basicConstraints=critical,CA:TRUE",
                          "-addext", "keyUsage=critical,keyCertSign,cRLSign",
                          "-keyout", stage / "ca.key", "-out", stage / "ca.crt"])
                self.cmd(["openssl", "req", "-newkey", "rsa:2048", "-nodes", "-subj",
                          "/CN=host.docker.internal", "-keyout", stage / "server.key", "-out", stage / "server.csr"])
                extension = stage / "extensions"
                extension.write_text("subjectAltName=DNS:host.docker.internal,DNS:localhost,IP:127.0.0.1\n"
                                     "extendedKeyUsage=serverAuth\nbasicConstraints=critical,CA:FALSE\n")
                self.cmd(["openssl", "x509", "-req", "-in", stage / "server.csr", "-CA", stage / "ca.crt",
                          "-CAkey", stage / "ca.key", "-CAcreateserial", "-days", "825", "-sha256",
                          "-extfile", extension, "-out", stage / "server.crt"])
                stage.rename(self.cert)
        for name in ("ca", "server"):
            key = self.cert / f"{name}.key"
            crt = self.cert / f"{name}.crt"
            if key.is_symlink() or stat.S_IMODE(key.stat().st_mode) != 0o600:
                raise RuntimeError(f"TLS {name} key must be private")
            if self.cmd(["openssl", "pkey", "-in", key, "-pubout"], capture=True, private=True) != self.cmd(
                    ["openssl", "x509", "-in", crt, "-pubkey", "-noout"], capture=True, private=True):
                raise RuntimeError(f"TLS {name} certificate and key do not match")
            self.cmd(["openssl", "x509", "-in", crt, "-checkend", "86400", "-noout"])
        for option, value in (("-verify_hostname", "host.docker.internal"), ("-verify_ip", "127.0.0.1")):
            self.cmd(["openssl", "verify", "-purpose", "sslserver", "-CAfile", self.ca, option, value,
                      self.cert / "server.crt"])

    def compose_credentials(self, desired_services=None):
        for service, expected in (
            ("postgres", {"POSTGRES_DB": "snapshots", "POSTGRES_USER": self.env["SNAPSHOT_DB_USER"],
                          "POSTGRES_PASSWORD": self.env["SNAPSHOT_DB_PASSWORD"]}),
            ("minio", {"MINIO_ROOT_USER": self.env["SNAPSHOT_MINIO_ROOT_USER"],
                       "MINIO_ROOT_PASSWORD": self.env["SNAPSHOT_MINIO_ROOT_PASSWORD"]}),
        ):
            args = ("--all", "--quiet") if desired_services is not None else ("--quiet",)
            if desired_services is not None:
                desired = desired_services[service].get("environment", {})
                if any(desired.get(key) != value for key, value in expected.items()):
                    raise RuntimeError(f"{service} Compose credentials differ from persisted setup")
            containers = self.compose("ps", *args, service, capture=True).splitlines()
            if desired_services is None and len(containers) != 1:
                raise RuntimeError(f"Could not verify the running {service} container")
            for container in containers:
                actual = json.loads(self.docker("inspect", "--format", "{{json .Config.Env}}", container,
                                                capture=True, private=True))
                if any(f"{key}={value}" not in actual for key, value in expected.items()):
                    raise RuntimeError(f"{service} container credentials differ from persisted setup")

    def infrastructure(self):
        # Compose can reconcile service definitions. Keep data volume changes
        # outside that operation, including changes to the mount destination.
        desired = json.loads(self.compose("config", "--format", "json", capture=True))
        volumes = {name: {"name": f"{self.project}_{name}", "labels": {self.owner_label: self.settings["owner"]}}
                   for name in VOLUMES}
        if desired.get("volumes") != volumes:
            raise RuntimeError("Compose data volume definitions differ from the managed volumes")
        services = desired["services"]
        for service, (volume, target) in DATA_MOUNTS.items():
            mounts = services[service].get("volumes", [])
            if (len(mounts) != 1 or mounts[0].get("read_only") or mounts[0].get("volume") or
                    any(mounts[0].get(key) != value for key, value in
                        (("type", "volume"), ("source", volume), ("target", target)))):
                raise RuntimeError(f"{service} Compose data mount differs from the managed volume")
        for service, mapping in PUBLISHED_PORTS.items():
            ports = services[service].get("ports", [])
            expected = {(target, str(self.ports[name]), "127.0.0.1", "tcp") for target, name in mapping.items()}
            actual = {(port.get("target"), port.get("published"), port.get("host_ip"), port.get("protocol"))
                      for port in ports}
            if len(ports) != len(expected) or actual != expected:
                raise RuntimeError(f"{service} Compose ports differ from persisted loopback bindings")
        self.compose_credentials(services)
        try:
            self.compose("up", "-d", "--wait", "--wait-timeout", "60", *SERVICES, timeout=240, input=b"")
        except DockerNetworkPoolExhausted:
            released = self.reclaim_test_networks()
            if released == 0:
                raise
            print(f"Released {released} verified idle networks from prior local test projects", flush=True)
            self.compose("up", "-d", "--wait", "--wait-timeout", "60", *SERVICES, timeout=240, input=b"")
        self.ownership()
        for service, mapping in PUBLISHED_PORTS.items():
            for inside, outside in mapping.items():
                if self.compose("port", service, inside, capture=True) != f'127.0.0.1:{self.ports[outside]}':
                    raise RuntimeError(f"{service} published port differs from local configuration")
        if self.compose("exec", "-T", "redis", "redis-cli", "ping", capture=True) != "PONG":
            raise RuntimeError("Redis did not answer PING")
        self.compose("exec", "-T", "postgres", "sh", "-ec",
                     'PGPASSWORD="$POSTGRES_PASSWORD" psql -h 127.0.0.1 -U "$POSTGRES_USER" -d snapshots -Atc "SELECT 1"')
        wait_for("MinIO", lambda: http(self.url("minio") + "/minio/health/ready") == b"", 45)
        self.compose_credentials()
        if self.ownership() is None:
            arguments = ["network", "create", "--label", f'{self.owner_label}={self.settings["owner"]}']
            if self.settings.get("worker_subnet"):
                arguments.extend(("--subnet", self.settings["worker_subnet"]))
            arguments.append(self.network)
            self.docker(*arguments, private=True)
        self.prepare_minio()
        self.prepare_kafka()
        self.prepare_incident_database()

    def prepare_kafka(self):
        topics = KAFKA_TOPICS
        if self.classified_smoke or not self.isolated:
            topics += ("ngwi.snapshot.observed.v2", "ngwi.snapshot.failure-stored.v3")
        topics += ("ngwi.run-evidence.observed.v1", "ngwi.run-evidence.stored.v1")
        for topic in topics:
            self.compose("exec", "-T", "kafka", "/opt/kafka/bin/kafka-topics.sh",
                         "--bootstrap-server", KAFKA_INTERNAL, "--create", "--if-not-exists",
                         "--topic", topic, "--partitions", "3", "--replication-factor", "1",
                         "--config", "cleanup.policy=delete", "--config", "retention.ms=259200000",
                         timeout=20)

    def evidence_read_token(self):
        return hmac.new(self.env["SNAPSHOT_API_TOKEN"].encode(),
                        b"ngwi-local-snapshot-evidence-read-v1", "sha256").hexdigest()

    def normalization_environment(self):
        return {"DOM_NORMALIZATION_POLICY_FILE": str(self.state / "dom-normalization.tsv")} if self.normalized_failures else {}

    def prepare_normalization_policies(self):
        if not self.normalized_failures:
            return []
        path = self.state / "dom-normalization.tsv"
        scope = ("mock-bank", "v1", self.revision.name)
        entries = (
            (*scope, "ACCOUNTS", "ul", "accountsList", "", "li", "account-item", ""),
            (*scope, "TRANSACTIONS", "table", "transactionsTable", "tbody", "tr", "transaction-row", "td"),
        )
        data = "".join("\t".join(entry) + "\n" for entry in entries).encode()
        if not path.exists() or path.read_bytes() != data:
            atomic(path, data)
        return [path]

    def classification_environment(self):
        if getattr(self, "runtime_classification", None) is not None:
            return {"FAILURE_RELEASE_CATALOG": str(self.runtime_classification)}
        if self.classified_smoke:
            return {"FAILURE_RELEASE_CATALOG": str(self.state / "release-evidence" / "release.tsv")}
        return {"FAILURE_RELEASE_CATALOG": str(getattr(
            self, "manifests", self.state / "release-evidence") / "release.tsv")}

    def prepare_managed_release(self):
        if self.classified_smoke:
            return self.prepare_classified_smoke_release()
        release = self.state / "repair-release"
        source = existing_release_source(self.revision, release, self.revision.name, RELEASE_FAILURE_POLICIES)
        if source is None:
            source_commit = self.cmd(["git", "rev-parse", "HEAD"], capture=True)
            inventory = []
            for path in REPAIR_INVENTORY:
                file = ROOT / path
                if file.is_symlink() or not file.is_file():
                    raise RuntimeError("Pinned repair source inventory is incomplete")
                inventory.append({"path": path, "sha256": digest(file), "bytes": file.stat().st_size})
            source = {"repository": "bank-script-repair", "commit": source_commit, "files": inventory}
        catalog = provision_release(self.revision, release, self.revision.name, RELEASE_FAILURE_POLICIES, source=source,
                                    repository=ROOT, retain_source=True)
        self.source_commit = source["commit"]
        self.manifests = release
        supplemental = self.prepare_accounts_release(release, source)
        return [catalog, supplemental, self.prepare_transactions_release(release, source)]

    def prepare_accounts_release(self, release, source):
        return self.prepare_scoped_release(release / "accounts", source, ACCOUNTS_SOURCE, ACCOUNTS_POLICY)

    def prepare_transactions_release(self, release, source):
        return self.prepare_scoped_release(release / "transactions", source, TRANSACTIONS_SOURCE,
                                           (RELEASE_FAILURE_POLICIES[1],))

    def prepare_scoped_release(self, directory, source, inventory, policy):
        repo = {"repository": source["repository"], "commit": source["commit"], "files": []}
        for path in inventory:
            content = subprocess.check_output(
                ["git", "--no-replace-objects", "show", f"{source['commit']}:{path}"], cwd=ROOT, timeout=10)
            repo["files"].append({"path": path, "sha256": hashlib.sha256(content).hexdigest(), "bytes": len(content)})
        return provision_release(self.revision, directory, self.revision.name, policy,
                                 source=repo, repository=ROOT)

    def prepare_classified_smoke_release(self):
        if not self.classified_smoke:
            return []
        # This isolated bundle can include uncommitted source. Enroll only the reviewed
        # runtime steps and verify the missing-source outcome without inventing provenance.
        path = provision_release(self.revision, self.state / "release-evidence", self.revision.name, [
            {"operation": "GET_TRANSACTIONS", "reason": "SELECTOR_MISMATCH",
             "id": "transactions.require-marked-rows", "category": "LAYOUT_CANDIDATE"},
            {"operation": "LOGIN", "reason": "AUTHENTICATION_FAILED",
             "id": "login.check-authentication", "category": "AUTHENTICATION"},
        ])
        return [path]

    def behavioral_profile(self):
        source = BANK / "app/validation_layout.py"
        raw = source.read_bytes()
        statement = next(node for node in ast.parse(raw).body if isinstance(node, ast.Assign)
                         and any(isinstance(target, ast.Name) and target.id == "SELECTOR_PROFILE_SCOPE"
                                 for target in node.targets))
        return json.dumps({"description": ast.literal_eval(statement.value),
                           "path": str(source.relative_to(ROOT)), "digest": hashlib.sha256(raw).hexdigest()})

    def incident_environment(self):
        password = hmac.new(self.env["SNAPSHOT_DB_PASSWORD"].encode(), b"ngwi-local-incident-db-v1", "sha256").hexdigest()
        artifact_revision = getattr(getattr(self, "revision", None), "name", "")
        settings = getattr(self, "settings", {})
        configured_manifest = getattr(self, "manifests", self.state / "release-evidence")
        mode = getattr(self, "execution_mode", "offline")
        configured_budget = os.environ.get("LOCAL_AI_BUDGET_MICRO")
        if mode == "live":
            key = os.environ.get("OPENAI_API_KEY", "")
            if not self.pause_ai_workers and (
                    not key or not key.isascii() or not key.isprintable() or any(char.isspace() for char in key)):
                raise RuntimeError("--live-ai requires a privately supplied valid OPENAI_API_KEY")
            if configured_budget is None:
                configured_budget = str(getattr(self, "settings", {}).get("live_ai_budget_micro", ""))
            if not configured_budget.isdecimal() or not 1 <= int(configured_budget) <= LOCAL_AI_RESERVATION_CAP:
                raise RuntimeError(f"--live-ai requires LOCAL_AI_BUDGET_MICRO from 1 to {LOCAL_AI_RESERVATION_CAP}")
            reservation = int(configured_budget)
        else:
            reservation = LOCAL_AI_RESERVATION_CAP
        if mode == "live" and os.environ.get("AI_INVESTIGATION_MODEL", "gpt-6.2-sol") not in ("gpt-6.2-sol", "gpt-5.4-mini"):
            raise RuntimeError("Configured live investigation model is not approved")
        return {
            "INCIDENT_DB_USER": self.incident_user, "INCIDENT_DB_PASSWORD": password,
            "INCIDENT_DB_URL": f'jdbc:postgresql://127.0.0.1:{self.ports["postgres"]}/incidents',
            "INCIDENT_KAFKA_BOOTSTRAP": f'127.0.0.1:{self.ports["kafka"]}', "INCIDENT_KAFKA_ENABLED": "true",
            "FAILURE_SOURCE_MANIFESTS": str(configured_manifest),
            "INCIDENT_DIAGNOSIS_ENABLED": "true",
            "INCIDENT_WORKFLOW_AUTOMATIC": str(os.getenv("DEV_MANUAL_WORKFLOW") != "true").lower(),
            "INCIDENT_INVESTIGATION_ENABLED": "true",
            "INCIDENT_INVESTIGATION_SYNTHETIC_SCOPE": f"mock-bank:{artifact_revision}",
            "INCIDENT_INVESTIGATION_BLOBS": str(configured_manifest / "blobs"),
            "INCIDENT_INVESTIGATION_REPOSITORY": str(ROOT),
            "INCIDENT_INVESTIGATION_ACCOUNTS_CATALOG": str(configured_manifest / "accounts/release.tsv")
                if (configured_manifest / "accounts/release.tsv").is_file() else "",
            "INCIDENT_INVESTIGATION_ACCOUNTS_EDITABLE_FILE": ACCOUNTS_SOURCE[2],
            "INCIDENT_INVESTIGATION_TRANSACTIONS_CATALOG": str(configured_manifest / "transactions/release.tsv")
                if (configured_manifest / "transactions/release.tsv").is_file() else "",
            "INCIDENT_INVESTIGATION_TRANSACTIONS_EDITABLE_FILE": TRANSACTIONS_SOURCE[2],
            "INCIDENT_BEHAVIORAL_TEMPLATE_ROOT": "mock-bank/app/templates/",
            "INCIDENT_BEHAVIORAL_PROFILE": self.behavioral_profile(),
            "INCIDENT_INVESTIGATION_WORKER_TOKEN": settings.get("INVESTIGATION_WORKER_TOKEN", "x" * 48),
            "INCIDENT_INVESTIGATION_OPERATOR_TOKEN": settings.get("INVESTIGATION_OPERATOR_TOKEN", "y" * 48),
            "INCIDENT_INVESTIGATION_DAILY_MICRO": str(reservation),
            "INCIDENT_REPAIR_DAILY_MICRODOLLARS": str(reservation),
            "INCIDENT_AI_GLOBAL_DAILY_MICRODOLLARS": str(reservation),
            "INCIDENT_INVESTIGATION_REQUESTS_PER_MINUTE": "60",
            "INCIDENT_AI_OFFLINE_MODE": str(mode == "offline").lower(),
            "AI_INVESTIGATION_MODEL": os.environ.get("AI_INVESTIGATION_MODEL", "gpt-6.2-sol"),
            "AI_JAVA_REPAIR_MODEL": os.environ.get("AI_JAVA_REPAIR_MODEL", "gpt-6.2-sol"),
            "AI_LLM_MODEL": os.environ.get("AI_JAVA_REPAIR_MODEL", "gpt-6.2-sol"),
            "INCIDENT_JAVA_REPAIR_ENABLED": "true",
            "INCIDENT_VALIDATION_ENABLED": "true",
            "INCIDENT_VALIDATION_WORKER_TOKEN": settings.get("VALIDATION_WORKER_TOKEN", "z" * 48),
            "INCIDENT_REVIEW_ENABLED": "true",
            "INCIDENT_REVIEW_PUBLICATION_MODE": self.publication_mode,
            "INCIDENT_REVIEW_PUBLICATION_REPOSITORY": self.publication_repository,
            "INCIDENT_REVIEW_REVIEWERS": "local-reviewer:" + settings.get("DASHBOARD_REVIEWER_TOKEN", "r" * 48),
            "INCIDENT_REVIEW_PUBLISHER_TOKEN": settings.get("REVIEW_PUBLISHER_TOKEN", "p" * 48),
            "INCIDENT_KNOWLEDGE_ENABLED": "true",
            "INCIDENT_KNOWLEDGE_FAKE": str(mode == "offline").lower(),
            "INCIDENT_REPORTING_ENABLED": os.environ.get("INCIDENT_REPORTING_ENABLED", "true"),
            OPERATOR_TOKEN: self.settings[OPERATOR_TOKEN],
            "INCIDENT_KAFKA_NORMALIZED_FAILURES": str(self.normalized_failures).lower(),
            "INCIDENT_ACTIVATION_FINGERPRINT_POLICY": "3" if self.classified_smoke or not self.isolated else "2" if self.normalized_failures else "1",
            "INCIDENT_KAFKA_CLASSIFIED_FAILURES": str(self.classified_smoke or not self.isolated).lower(),
            "INCIDENT_DIAGNOSIS_SNAPSHOT_URL": self.url("snapshot") + "/internal/v1/snapshots",
            "INCIDENT_DIAGNOSIS_READ_TOKEN": self.evidence_read_token(),
            **self.normalization_environment(),
            **self.classification_environment(),
        }

    def ai_worker_environment(self):
        environment = {
            "AI_EXECUTION_MODE": self.execution_mode,
            "INCIDENT_INVESTIGATION_URL": self.url("incident"),
            "INCIDENT_INVESTIGATION_WORKER_TOKEN": self.settings["INVESTIGATION_WORKER_TOKEN"],
            "INCIDENT_KNOWLEDGE_PROVIDER": "fake" if self.execution_mode == "offline" else "disabled",
            "AI_INVESTIGATION_MODEL": os.environ.get("AI_INVESTIGATION_MODEL", "gpt-6.2-sol"),
            "AI_JAVA_REPAIR_MODEL": os.environ.get("AI_JAVA_REPAIR_MODEL", "gpt-6.2-sol"),
            "AI_LLM_MODEL": os.environ.get("AI_JAVA_REPAIR_MODEL", "gpt-6.2-sol"),
            "AI_LLM_PROVIDER": "openai",
            "PYTHONPATH": str(LOCAL),
        }
        if self.execution_mode == "live":
            if not self.pause_ai_workers:
                environment.update(AI_INVESTIGATION_OPENAI_ENABLED="true", AI_REPAIR_OPENAI_ENABLED="true",
                                   OPENAI_API_KEY=os.environ["OPENAI_API_KEY"])
            embedding_dir = os.environ.get("INCIDENT_EMBEDDING_DIR")
            if not embedding_dir:
                embedding_dir = self.settings.get("embedding_model_dir")
            if not embedding_dir:
                # Reuse the verified model directory from the prior managed
                # worker launch on upgraded local environments.
                try:
                    previous = read(self.state / "knowledge.launch")
                    embedding_dir = previous.get("environment", {}).get("INCIDENT_EMBEDDING_DIR")
                except (OSError, ValueError, AttributeError):
                    embedding_dir = None
            if embedding_dir:
                path = resolve_embedding_model_dir(embedding_dir)
                environment.update(INCIDENT_KNOWLEDGE_PROVIDER="local", INCIDENT_EMBEDDING_DIR=str(path))
                if self.settings.get("embedding_model_dir") != str(path):
                    self.settings["embedding_model_dir"] = str(path)
                    if self.config.exists():
                        save(self.config, self.settings)
        return environment

    def prepare_incident_database(self):
        password = self.incident_environment()["INCIDENT_DB_PASSWORD"]
        # Send the derived local credential over stdin and preserve any existing database.
        sql = f"""SELECT format('CREATE ROLE {self.incident_user} LOGIN PASSWORD %L', '{password}')
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname='{self.incident_user}')
\\gexec
SELECT 'CREATE DATABASE incidents OWNER {self.incident_user}'
WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname='incidents')
\\gexec
SELECT CASE WHEN EXISTS (SELECT FROM pg_database d JOIN pg_roles r ON d.datdba=r.oid
    WHERE d.datname='incidents' AND r.rolname='{self.incident_user}' AND r.rolcanlogin
      AND NOT (r.rolsuper OR r.rolcreatedb OR r.rolcreaterole OR r.rolreplication OR r.rolbypassrls))
    THEN 'ready' ELSE 'invalid' END;
"""
        result = self.compose("exec", "-T", "postgres", "sh", "-ec",
                              'exec psql -XqAt -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d postgres',
                              input=sql.encode(), capture=True)
        if result != "ready":
            raise RuntimeError("Incident database does not have the expected local owner")
        self.compose("exec", "-T", "postgres", "sh", "-ec",
                     'exec psql -Xq -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d incidents',
                     input=b"CREATE EXTENSION IF NOT EXISTS vector;")

    def prepare_minio(self):
        policy = {"Version": "2012-10-17", "Statement": [
            {"Effect": "Allow", "Action": ["s3:GetBucketLocation", "s3:ListBucket"], "Resource": [f"arn:aws:s3:::{self.bucket}"]},
            {"Effect": "Allow", "Action": ["s3:GetObject", "s3:PutObject"], "Resource": [f"arn:aws:s3:::{self.bucket}/*"]},
        ]}
        tag = "bcr-local-minio-client:" + digest(LOCAL / "minio-client.Dockerfile")[:20]
        if self.image(tag) is None:
            self.docker("build", "--platform", "linux/arm64", "-t", tag, "-f",
                        LOCAL / "minio-client.Dockerfile", LOCAL, timeout=300)
        user = self.env["SNAPSHOT_S3_ACCESS_KEY"]
        secret = self.env["SNAPSHOT_S3_SECRET_KEY"]
        # The script travels over stdin. No credential is written to the
        # command log or Docker container arguments.
        preamble = [
            "set -eu",
            f'export MC_HOST_admin=http://{self.env["SNAPSHOT_MINIO_ROOT_USER"]}:{self.env["SNAPSHOT_MINIO_ROOT_PASSWORD"]}@minio:9000',
            f'export MC_HOST_service=http://{user}:{secret}@minio:9000',
        ]

        def client(commands):
            return self.docker("run", "--rm", "-i", "--network", self.project + "_default", tag,
                               input=("\n".join(preamble + commands) + "\n").encode(),
                               timeout=45, private=True, capture=True)

        def inspect_resources():
            output = client([
                f"mc --json anonymous get admin/{self.bucket} || :",
                f"mc --json admin policy info admin {self.bucket} || :",
                f"mc --json admin user info admin {user} || :",
                f"if mc ls service/{self.bucket} >/dev/null 2>&1; then",
                r"""  printf '%s\n' '{"service_access":true}'""",
                "else",
                r"""  printf '%s\n' '{"service_access":false}'""",
                "fi",
            ])
            bucket, stored_policy, account, access = [json.loads(line) for line in output.splitlines()]
            return (
                minio_resource(bucket, "NoSuchBucket"),
                minio_resource(stored_policy, "XMinioAdminNoSuchPolicy"),
                minio_resource(account, "XMinioAdminNoSuchUser"),
                access["service_access"],
            )

        def missing_resources():
            bucket, stored_policy, account, access = inspect_resources()
            if bucket is not None and bucket.get("permission") != "private":
                raise RuntimeError("MinIO bucket is not private")
            if stored_policy is not None and canonical_policy(stored_policy["policyInfo"]["Policy"]) != canonical_policy(policy):
                raise RuntimeError("Existing MinIO service policy differs from the restricted policy")
            if account is not None and (account.get("accessKey") != user or account.get("userStatus") != "enabled"
                    or account.get("policyName", "") not in ("", self.bucket) or account.get("memberOf")):
                raise RuntimeError("Existing MinIO service account has unexpected settings")
            if bucket is not None and stored_policy is not None and account and account.get("policyName") == self.bucket:
                if not access:
                    raise RuntimeError("Persisted MinIO service credentials cannot access the bucket")
                return []
            commands = []
            if bucket is None:
                commands.append(f"mc mb admin/{self.bucket}")
            if stored_policy is None:
                commands.extend([f"printf '%s' '{json.dumps(policy)}' > /tmp/policy.json",
                                 f"mc admin policy create admin {self.bucket} /tmp/policy.json"])
            if account is None:
                commands.append(f"mc admin user add admin {user} {secret}")
            if account is None or not account.get("policyName"):
                commands.append(f"mc admin policy attach admin {self.bucket} --user {user}")
            return commands

        try:
            commands = missing_resources()
            if commands:
                print("Initializing missing MinIO resources", flush=True)
                client(commands)
                if missing_resources():
                    raise RuntimeError("MinIO resources remain incomplete after initialization")
        except (KeyError, ValueError, subprocess.TimeoutExpired) as error:
            raise RuntimeError("MinIO bucket or restricted service credential verification failed") from error

    def image(self, tag):
        value = self.docker("image", "inspect", "--format", "{{.Os}}/{{.Architecture}} {{.Id}}",
                            tag, capture=True, check=False, private=True)
        return value.split()[1] if value and value.startswith("linux/arm64 sha256:") else None

    def build(self, rebuild):
        try:
            cache = read(self.cache_path)
        except (FileNotFoundError, ValueError):
            cache = {}
        groups = cache.get("groups", {})
        outputs = self.state / "build"
        outputs.mkdir(exist_ok=True)
        context = outputs / CONTEXT.name
        keys = build_keys()
        self.app_jars = {}
        self.revision = None
        dirty = []

        for group, key in keys.items():
            record = groups.get(group, {})
            value = record.get("output", "")
            if rebuild or key != record.get("input") or not re.fullmatch(r"[a-f0-9]{64}", value):
                dirty.append(group)
                continue
            if group == "bank-script":
                revision = revision_path(self.artifacts, value)
                if not os.path.lexists(revision):
                    dirty.append(group)
                    continue
                # Verify the immutable revision once, including when the catalog
                # needs repair. Only a missing revision can be rebuilt in place.
                self.revision = publish(revision, self.artifacts, self.catalog, expected=value,
                                        select_catalog=self.isolated)
                continue
            try:
                if group in APPS:
                    jar = outputs / f"{group}-{value}.jar"
                    if not jar.is_symlink() and digest(jar) == value:
                        self.app_jars[group] = jar
                        continue
                elif context_digest(context) == value:
                    continue
            except (OSError, ValueError):
                pass
            dirty.append(group)

        if dirty:
            print("Building Maven outputs: " + ", ".join(dirty), flush=True)
            modules = ",".join(BUILD_GROUPS[group][0] for group in dirty)
            profiles = ",".join(BUILD_PROFILES[group] for group in dirty if group in BUILD_PROFILES)
            args = ["./mvnw", "-pl", modules, "-am", "-Dmaven.test.skip=true",
                    "-Dproject.build.outputTimestamp=2020-01-01T00:00:00Z"]
            if profiles:
                args.append("-P" + profiles)
            self.cmd(args + ["clean", "package"], timeout=900, umask=0o022)
            for group in dirty:
                if group in APPS:
                    jar, = sorted((ROOT / group / "target").glob(group + "-*.jar"))
                    value = digest(jar)
                    path = outputs / f"{group}-{value}.jar"
                    if not path.exists() or path.is_symlink() or digest(path) != value:
                        with tempfile.TemporaryDirectory(dir=outputs, prefix=".app-") as temp:
                            copied = Path(temp) / "service.jar"
                            shutil.copyfile(jar, copied)
                            copied.replace(path)
                    self.app_jars[group] = path
                elif group == "worker-context":
                    value = context_digest(CONTEXT)
                    with tempfile.TemporaryDirectory(dir=outputs, prefix=".context-") as temp:
                        staged = Path(temp) / CONTEXT.name
                        shutil.copytree(CONTEXT, staged)
                        if context_digest(staged) != value:
                            raise RuntimeError("Copied worker build context failed verification")
                        if context.exists():
                            context.rename(Path(temp) / "previous")
                        staged.rename(context)
                else:
                    self.revision = publish(BUNDLE, self.artifacts, self.catalog,
                                            select_catalog=self.isolated)
                    value = self.revision.name
                groups[group] = {"input": keys[group], "output": value}
            cache["groups"] = groups
            save(self.cache_path, cache)

        # BuildKit can export different image IDs for the same context. Keep
        # the tags aligned with the project-scoped cache that pins those IDs.
        context_key = groups["worker-context"]["output"][:24]
        base = f"bcr-local-worker-base:{self.project}-{context_key}"
        base_id = self.image(base)
        if rebuild or not base_id or base_id != cache.get("base_image"):
            print("Building ARM64 worker image", flush=True)
            self.docker("build", "--platform", "linux/arm64", "--tag", base, context, timeout=900)
            base_id = self.image(base)
        if base_id is None:
            raise RuntimeError("Worker base image is missing or has an unexpected platform")
        tls_key = fingerprint([LOCAL / "worker-tls.Dockerfile", self.ca], base_id)
        tls = f"bcr-local-worker-tls:{self.project}-{tls_key[:24]}"
        image = self.image(tls)
        if rebuild or not image or image != cache.get("tls_image"):
            print("Building TLS worker image", flush=True)
            with tempfile.TemporaryDirectory(dir=self.state, prefix=".image-") as temp:
                shutil.copyfile(self.ca, Path(temp) / "ca.crt")
                shutil.copyfile(LOCAL / "worker-tls.Dockerfile", Path(temp) / "Dockerfile")
                self.docker("build", "--platform", "linux/arm64", "--build-arg", f"BASE_IMAGE={base}",
                            "--tag", tls, temp, timeout=300)
            image = self.image(tls)
        if image is None:
            raise RuntimeError("TLS worker image is missing or has an unexpected platform")
        cache.update(base_image=base_id, tls_image=image)
        save(self.cache_path, cache)
        self.image_id = image
        self.venv = self.state / "venv"
        uv = ["uv", "sync", "--locked", "--no-dev", "--project", BANK]
        env = {"UV_PROJECT_ENVIRONMENT": str(self.venv)}
        if rebuild or not (self.venv / "bin/python").is_file() or self.cmd(
                uv + ["--check"], timeout=30, env=env, check=False):
            print("Synchronizing Mock Bank dependencies", flush=True)
            self.cmd(uv, timeout=300, env=env)

    def socket_request(self, name, request):
        with socket.socket(socket.AF_UNIX) as endpoint:
            endpoint.settimeout(1)
            # Connect from the private directory using a relative name to stay
            # below the short Unix socket path limit on macOS.
            previous = Path.cwd()
            try:
                os.chdir(self.state)
                endpoint.connect(self.service_slot(name) + ".sock")
            finally:
                os.chdir(previous)
            endpoint.sendall((request + "\n").encode())
            return endpoint.recv(128).decode().strip()

    def owner(self, name):
        try:
            return self.socket_request(name, "status")
        except (FileNotFoundError, ConnectionRefusedError, ConnectionResetError, TimeoutError, OSError):
            return None

    def service_locked(self, name):
        with (self.state / (self.service_slot(name) + ".lock")).open("a") as lock:
            try:
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                return False
            except BlockingIOError:
                return True

    def check_port(self, name):
        with socket.socket() as listener:
            listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                listener.bind(("127.0.0.1", self.ports[name]))
            except OSError as error:
                raise RuntimeError(f"{name} port is occupied by a process without a verified owner") from error

    def stop_service(self, name):
        if not self.service_locked(name):
            if name in self.ports:
                self.check_port(name)
            return
        spec = self.state / (self.service_slot(name) + ".launch")
        if not spec.exists():
            raise RuntimeError(f"Cannot verify ownership of {name}")
        identity = read(spec)["identity"]
        wait_for(f"{name} ownership", lambda: self.owner(name) == identity or not self.service_locked(name), 5)
        if self.service_locked(name):
            print(f"Stopping {name}", flush=True)
            try:
                self.socket_request(name, "stop " + identity)
            except (FileNotFoundError, ConnectionRefusedError, ConnectionResetError):
                if self.service_locked(name):
                    raise
            wait_for(f"{name} shutdown", lambda: not self.service_locked(name), 23)

    def ready(self, name):
        if name in ("investigation", "coding", "knowledge", "validation", "publisher"):
            return True
        if name == "bank":
            return json.loads(http(self.url(name) + "/admin/layout", ca=self.ca))["version"] in ("v1", "v2")
        if name == "snapshot":
            return isinstance(json.loads(http(self.url(name) + "/internal/v1/snapshots/orphans?limit=1",
                                              token=self.env["SNAPSHOT_API_TOKEN"])), dict)
        if name == "dashboard":
            # Readiness only checks gateway liveness; dependency health is authenticated in the UI.
            return json.loads(http(self.url(name) + "/api/session")).get("authenticated") is False
        return json.loads(http(self.url(name) + "/actuator/health"))["status"] == "UP"

    def dashboard_build(self):
        dashboard = ROOT / "dashboard"
        lock = dashboard / "package-lock.json"
        if not lock.is_file():
            raise RuntimeError("Dashboard package-lock.json is required")
        marker = self.state / "dashboard-build.sha256"
        source = fingerprint([dashboard / "src", dashboard / "index.html", dashboard / "package.json",
                              dashboard / "package-lock.json", dashboard / "vite.config.ts", dashboard / "tsconfig.json"])
        if marker.exists() and marker.read_text().strip() == source and (dashboard / "dist/index.html").is_file():
            return
        if not (dashboard / "node_modules/.package-lock.json").is_file():
            self.cmd(["npm", "ci", "--no-audit", "--no-fund"], cwd=dashboard, timeout=600)
        self.cmd(["npm", "run", "build"], cwd=dashboard, timeout=300)
        atomic(marker, (source + "\n").encode())

    def dashboard_environment(self):
        return {
            "DASHBOARD_PORT": str(self.ports["dashboard"]),
            "DASHBOARD_INCIDENT_URL": self.url("incident"),
            "DASHBOARD_BCR_URL": self.url("bcr"),
            "DASHBOARD_SNAPSHOT_URL": self.url("snapshot"),
            "DASHBOARD_BANK_URL": self.url("bank"),
            "DASHBOARD_BANK_CA": str(self.ca),
            "DASHBOARD_POSTGRES_PORT": str(self.ports["postgres"]),
            "DASHBOARD_KAFKA_PORT": str(self.ports["kafka"]),
            "DASHBOARD_REDIS_PORT": str(self.ports["redis"]),
            "DASHBOARD_MINIO_PORT": str(self.ports["minio"]),
            "DASHBOARD_OPERATOR_TOKEN": self.settings[OPERATOR_TOKEN],
            "DASHBOARD_REVIEWER_TOKEN": self.settings["DASHBOARD_REVIEWER_TOKEN"],
            "DASHBOARD_OPERATOR_PASSWORD": self.settings["DASHBOARD_OPERATOR_PASSWORD"],
            "DASHBOARD_REVIEWER_PASSWORD": self.settings["DASHBOARD_REVIEWER_PASSWORD"],
            "DASHBOARD_EVIDENCE_TOKEN": self.evidence_read_token(),
            "DASHBOARD_EXECUTION_MODE": self.execution_mode,
            "DASHBOARD_PUBLICATION_MODE": self.publication_mode,
            "DASHBOARD_PUBLICATION_REPOSITORY": self.publication_repository,
            "DASHBOARD_MANAGED_STATE": str(self.state),
        }

    def start(self, name, command, environment, inputs, cwd=ROOT):
        environment = {**environment, **observability.environment(self, name)}
        if self.observability_ports and name in ("bank", "dashboard"):
            environment["PYTHONPATH"] = os.pathsep.join((str(ROOT / "ai-platform/src"), str(observability.FILES)))
            inputs = [*inputs, observability.FILES / "bank_asgi.py", ROOT / "ai-platform/src/repair_worker/telemetry.py"]
        spec_path = self.state / (self.service_slot(name) + ".launch")
        spec = {"command": [str(arg) for arg in command], "cwd": str(cwd), "environment": environment}
        spec["fingerprint"] = fingerprint(inputs, json.dumps(spec, sort_keys=True))
        if self.service_locked(name):
            previous = read(spec_path)
            wait_for(f"{name} ownership", lambda: self.owner(name) == previous["identity"], 5)
            if spec["fingerprint"] == previous["fingerprint"] and poll(
                lambda: self.owner(name) == previous["identity"] and self.ready(name), 5
            ):
                location = self.url(name) if name in self.ports else "managed process"
                print(f"{name} already ready at {location}", flush=True)
                return
            self.stop_service(name)
        if name in self.ports:
            self.check_port(name)
        spec["identity"] = secrets.token_hex(24)
        save(spec_path, spec)
        log = self.state / (self.service_slot(name) + ".log")
        host_env = {key: value for key, value in os.environ.items()
                    if key in ("PATH", "HOME", "TMPDIR", "LANG", "LC_ALL")}
        host_env["PYTHONDONTWRITEBYTECODE"] = "1"
        with log.open("ab") as output, (self.state / (self.service_slot(name) + ".lock")).open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            process = subprocess.Popen([sys.executable, "-B", LOCAL / "owner.py", self.service_slot(name), str(lock.fileno())],
                                       cwd=self.state, start_new_session=True, stdin=subprocess.DEVNULL,
                                       stdout=output, stderr=output, pass_fds=(lock.fileno(),), env=host_env)
        try:
            wait_for(f"{name} startup", lambda: self.owner(name) == spec["identity"], 8)
            wait_for(name, lambda: self.owner(name) == spec["identity"] and self.ready(name), 60)
        except RuntimeError as error:
            process.poll()
            raise RuntimeError(f"{error}. See {log}") from error
        location = self.url(name) if name in self.ports else "managed process"
        print(f"{name} ready at {location}", flush=True)

    def simulator_config(self):
        values = {
            "server.port": self.ports["bcr"],
            "bcr.catalog-path": self.catalog,
            "bcr.artifact-root": self.artifacts,
            "bcr.runtime.docker-executable": shutil.which("docker"),
            "bcr.runtime.docker-socket": self.socket,
            "bcr.runtime.seccomp-profile": WORKER / "seccomp.json",
            "bcr.runtime.network": self.network,
            "bcr.runtime.image-id": self.image_id,
            "bcr.runtime.journal-directory": self.state / "journal",
            "bcr.banks.mock-bank.base-uri": f'https://host.docker.internal:{self.ports["bank"]}',
            "bcr.banks.mock-bank.username": "${BCR_BANK_USERNAME}",
            "bcr.banks.mock-bank.password": "${BCR_BANK_PASSWORD}",
            "bcr.banks.mock-bank.launch-timeout": "15s",
            "bcr.banks.mock-bank.navigation-timeout": "15s",
            "bcr.banks.mock-bank.selector-timeout": "5s",
            "bcr.runtime.evidence.enabled": "true",
            "bcr.runtime.evidence.alias-key": "${BCR_EVIDENCE_ALIAS_KEY}",
            "bcr.runtime.evidence.trusted-selectors": self.trusted_selectors,
            "bcr.runtime.evidence.sampler": "redis",
            "bcr.runtime.evidence.redis.host": "127.0.0.1",
            "bcr.runtime.evidence.redis.port": self.ports["redis"],
            "bcr.runtime.evidence.redis.command-timeout": "150ms",
            "bcr.runtime.evidence.redis.namespace": self.project,
            "bcr.runtime.evidence.delivery": "kafka",
            "bcr.runtime.evidence.storage.directory": self.state / "spool",
            "bcr.runtime.evidence.storage.endpoint": self.url("snapshot") + "/internal/v1/snapshots",
            "bcr.runtime.evidence.storage.token": "${SNAPSHOT_API_TOKEN}",
        }
        if not self.classified_smoke:
            values.update({
                "bcr.runtime.evidence.kafka.bootstrap-servers": f'127.0.0.1:{self.ports["kafka"]}',
                "bcr.runtime.evidence.kafka.receipt-group": self.project,
            })
        if self.classified_smoke:
            values.update({
                "bcr.runtime.evidence.delivery": "kafka",
                "bcr.runtime.evidence.failure-classification": "true",
                "bcr.runtime.evidence.kafka.bootstrap-servers": f'127.0.0.1:{self.ports["kafka"]}',
                "bcr.runtime.evidence.kafka.receipt-group": self.project,
            })
        if not self.isolated:
            values["bcr.runtime.evidence.failure-classification"] = "true"
        # The sampler uses bounded Redis commands. Prime Lettuce's lazy connection
        # during service startup for both managed and disposable stacks so the
        # first eligible successful run does not lose its evidence reservation.
        values["bcr.runtime.evidence.redis.warmup"] = "true"
        path = self.state / "bcr.properties"
        data = "".join(f"{key}={value}\n" for key, value in values.items()).encode()
        if not path.exists() or path.read_bytes() != data:
            atomic(path, data)
        return path

    def up(self, rebuild=False):
        self.runtime_classification = None
        self.publication_mode, self.publication_repository, token_path = publication_configuration(self.isolated)
        self.pause_ai_workers = not self.isolated and os.environ.get("DEV_PAUSE_AI_WORKERS") == "true"
        self.prerequisites()
        self.setup(create=True)
        self.preflight_mode()
        if self.pause_ai_workers:
            self.stop_service("investigation")
            self.stop_service("coding")
        self.certificates()
        print("Starting Redis, PostgreSQL, MinIO and Kafka", flush=True)
        self.infrastructure()
        try:
            self.observability_ports = observability.start(self, self.enable_observability or os.getenv("DEV_OBSERVABILITY") == "on")
        except (OSError, RuntimeError, ValueError, subprocess.SubprocessError):
            print("Optional observability unavailable; application startup continues.", flush=True)
            self.observability_ports = None
        self.build(rebuild)
        self.dashboard_build()
        policy_inputs = self.prepare_normalization_policies()
        if self.isolated:
            # Incident Manager always validates its pinned source/release
            # configuration at startup, even when classified incidents are
            # disabled for the smoke stack. Give ordinary isolated smoke runs
            # their own verified synthetic release instead of pointing at a
            # nonexistent release-evidence directory.
            release_inputs = (self.prepare_classified_smoke_release() if self.classified_smoke
                              else self.prepare_managed_release())
        else:
            # Preserve an attestation for a newly built candidate, then run the
            # platform against the artifact already authorized by the ledger.
            self.prepare_managed_release()
            self.select_managed_artifact()
            release_inputs = self.prepare_managed_release()
        primary = Path(self.classification_environment()["FAILURE_RELEASE_CATALOG"])
        if primary.is_file():
            # Add reviewed runtime policies without rewriting immutable release attestations.
            rows = primary.read_text(encoding="ascii").splitlines()
            accounts = primary.parent / "accounts/release.tsv"
            scoped = accounts.read_text(encoding="ascii").splitlines() if accounts.is_file() else []
            digests = [row.split("\t")[1] for row in rows if row.startswith("source\t")]
            terminal = ["\t".join(("step", digest, *policy))
                        for digest in digests for policy in TERMINAL_FAILURE_POLICIES]
            combined = ("\n".join(dict.fromkeys([*rows, *(row for row in scoped if row.startswith("step\t")),
                                                      *terminal])) + "\n").encode("ascii")
            self.runtime_classification = self.state / "runtime-classification.tsv"
            if not self.runtime_classification.exists() or self.runtime_classification.read_bytes() != combined:
                atomic(self.runtime_classification, combined)
            release_inputs = [*release_inputs, self.runtime_classification]
        base_environment = self.ai_worker_environment() if not self.isolated else None
        bank_entry = "bank_asgi:app" if self.observability_ports else "app.managed_server:app"
        bank_log = ["--no-access-log"] if self.observability_ports else []
        self.start("bank", [self.venv / "bin/python", "-m", "uvicorn", bank_entry, "--host", "127.0.0.1",
                            "--port", self.ports["bank"], "--ssl-certfile", self.cert / "server.crt",
                            "--ssl-keyfile", self.cert / "server.key", "--no-proxy-headers", *bank_log],
                   {"MOCK_BANK_SESSION_SECRET": self.env["MOCK_BANK_SESSION_SECRET"]},
                   [BANK / "app", BANK / "pyproject.toml", BANK / "uv.lock", BANK / ".python-version",
                    self.venv / "pyvenv.cfg", self.cert / "server.crt", self.cert / "server.key"], BANK)
        snapshot_env = {key: value for key, value in self.env.items() if key in (
            "SNAPSHOT_DB_USER", "SNAPSHOT_DB_PASSWORD", "SNAPSHOT_DB_URL", "SNAPSHOT_API_TOKEN",
            "SNAPSHOT_S3_ENDPOINT", "SNAPSHOT_S3_BUCKET", "SNAPSHOT_S3_ACCESS_KEY", "SNAPSHOT_S3_SECRET_KEY")}
        snapshot_env.update(SNAPSHOT_TRUSTED_SELECTORS=self.trusted_selectors, SNAPSHOT_KAFKA_ENABLED="true",
                            SNAPSHOT_KAFKA_NORMALIZED_FAILURES=str(self.normalized_failures).lower(),
                            SNAPSHOT_EVIDENCE_READ_TOKEN=self.evidence_read_token(),
                            SNAPSHOT_KAFKA_BOOTSTRAP=f'127.0.0.1:{self.ports["kafka"]}')
        snapshot_env.update(SNAPSHOT_KAFKA_RUN_EVIDENCE="true",
                            SNAPSHOT_KAFKA_CLASSIFIED_FAILURES=str(self.classified_smoke or not self.isolated).lower(),
                            **self.normalization_environment(), **self.classification_environment())
        self.start("snapshot", ["java", "-jar", self.app_jars["snapshot-service"],
                                f'--server.port={self.ports["snapshot"]}'],
                   snapshot_env, [self.app_jars["snapshot-service"], *policy_inputs, *release_inputs])
        config = self.simulator_config()
        self.start("bcr", ["java", "-jar", self.app_jars["bank-connectivity-runtime"],
                            f"--spring.config.additional-location={config.as_uri()}"],
                   {"BCR_BANK_USERNAME": "demo_user", "BCR_BANK_PASSWORD": "demo_password",
                    "BCR_EVIDENCE_ALIAS_KEY": self.env["BCR_EVIDENCE_ALIAS_KEY"],
                    "SNAPSHOT_API_TOKEN": self.env["SNAPSHOT_API_TOKEN"],
                    "BCR_EVIDENCE_RUN_TIMELINE": "true",
                    **self.classification_environment()},
                   [self.app_jars["bank-connectivity-runtime"], config, WORKER / "seccomp.json", *release_inputs])
        incident_environment = self.incident_environment()
        proof_inputs = []
        for profile, setting, proof_name in (
                ("accounts", "PARSER_FIXTURE_PROOF", "parser-fixture-proof.json"),
                ("transactions", "TRANSACTIONS_FIXTURE_PROOF", "transactions-fixture-proof.json")):
            if not incident_environment.get(f"INCIDENT_INVESTIGATION_{profile.upper()}_CATALOG"):
                continue
            proof = self.state / proof_name
            try:
                result = self.cmd([self.venv / "bin/python", "-B", LOCAL / "parser_fixture.py", ROOT, profile],
                                  capture=True, timeout=10, check=False)
            except subprocess.TimeoutExpired:
                result = None
            if isinstance(result, str) and result:
                data = result.encode("ascii")
                if not proof.exists() or proof.read_bytes() != data:
                    atomic(proof, data)
                incident_environment[f"INCIDENT_INVESTIGATION_{setting}"] = str(proof)
                proof_inputs.append(proof)
            else:
                print("Reviewed parser fixture proof unavailable. Dependent coding packages will block.", flush=True)
        self.start("incident", ["java", "-jar", self.app_jars["incident-manager"],
                                f'--server.port={self.ports["incident"]}'],
                   incident_environment, [self.app_jars["incident-manager"], *policy_inputs, *release_inputs, *proof_inputs])
        if not self.isolated:
            bank_image, java_image = self.validation_images()
            manifest = self.manifests
            ai_inputs = [ROOT / "ai-platform/pyproject.toml", ROOT / "ai-platform/uv.lock",
                     *sorted((ROOT / "ai-platform/src/repair_worker").glob("*.py")), LOCAL / "demo_models.py"]
            python = ROOT / "ai-platform/.venv/bin/python"
            common = [python, "-B", "-m"]
            if not self.pause_ai_workers:
                self.start("investigation", common + ["repair_worker.investigation"], base_environment, ai_inputs)
                self.start("coding", common + ["repair_worker.java_repair"], base_environment, ai_inputs)
            if base_environment["INCIDENT_KNOWLEDGE_PROVIDER"] in ("fake", "local"):
                self.start("knowledge", common + ["repair_worker.knowledge", "worker"], base_environment, ai_inputs)
            validation_command = [python, "-B", ROOT / "infrastructure/validation/managed_worker.py", "--repo", ROOT, "--manifests", manifest,
                              "--repository", "bank-script-repair", "--port", self.ports["incident"],
                              "--bank-image", bank_image, "--java-image", java_image]
            self.start("validation", validation_command,
                   {"INCIDENT_VALIDATION_WORKER_TOKEN": self.settings["VALIDATION_WORKER_TOKEN"]},
                   [ROOT / "infrastructure/validation/worker.py", *sorted((ROOT / "infrastructure/validation").glob("*.py")),
                    *release_inputs])
            publisher_command = [ROOT / "ai-platform/.venv/bin/python", "-B", ROOT / "infrastructure/review/publisher.py", "--repo", ROOT,
                             "--manifests", manifest, "--repository", "bank-script-repair", "--port",
                             self.ports["incident"], "--publication-mode", self.publication_mode]
            if self.publication_mode == "GITHUB":
                publisher_command += ["--github-repository", self.publication_repository, "--github-token-file", token_path]
                # Include metadata for rotation without putting the token in the launch specification.
                token_stat = token_path.stat()
                publisher_inputs = [str(token_stat.st_ino), str(token_stat.st_mtime_ns)]
                publisher_environment = {"C20_GITHUB_TOKEN_REVISION": ":".join(publisher_inputs)}
            else:
                publisher_command += ["--local-remote", self.publisher_remote(), "--fake-pr-store",
                                      self.state / "fake-pulls.json"]
                publisher_environment = {}
            self.start("publisher", publisher_command,
                   {**publisher_environment, "INCIDENT_REVIEW_PUBLISHER_TOKEN": self.settings["REVIEW_PUBLISHER_TOKEN"]},
                       [ROOT / "infrastructure/review/publisher.py", ROOT / "infrastructure/review/review.py", *release_inputs])
        self.start("dashboard", [sys.executable, "-B", ROOT / "dashboard/gateway.py"],
                   self.dashboard_environment(), [ROOT / "dashboard/gateway.py", *sorted((ROOT / "dashboard/dist").rglob("*"))])
        print(f"Execution mode: {self.execution_mode} (Git publication {self.publication_mode})", flush=True)

    def preflight_mode(self):
        if self.execution_mode not in ("offline", "live"):
            raise RuntimeError("Unknown execution mode")
        if self.execution_mode == "live":
            key = os.environ.get("OPENAI_API_KEY", "")
            budget = os.environ.get("LOCAL_AI_BUDGET_MICRO", "")
            if not budget:
                budget = str(getattr(self, "settings", {}).get("live_ai_budget_micro", ""))
            if not self.pause_ai_workers and (
                    not key or not key.isascii() or not key.isprintable() or any(char.isspace() for char in key)):
                raise RuntimeError("--live-ai requires a privately supplied valid OPENAI_API_KEY")
            if not budget.isdecimal() or not 1 <= int(budget) <= LOCAL_AI_RESERVATION_CAP:
                raise RuntimeError(f"--live-ai requires LOCAL_AI_BUDGET_MICRO from 1 to {LOCAL_AI_RESERVATION_CAP}")
            models = (os.environ.get("AI_INVESTIGATION_MODEL", "gpt-6.2-sol"),
                      os.environ.get("AI_JAVA_REPAIR_MODEL", "gpt-6.2-sol"))
            rates = {"gpt-6.2-sol": 56000, "gpt-5.4-mini": 24000}
            if any(model not in rates for model in models):
                raise RuntimeError("Configured live model is not approved")
            if int(budget) < max(rates[model] for model in models):
                raise RuntimeError("LOCAL_AI_BUDGET_MICRO is below the configured model's minimum reservation")
            self.ai_budget_micro = int(budget)
            if getattr(self, "settings", None) is not None and self.config.exists():
                if self.settings.get("live_ai_budget_micro") != self.ai_budget_micro:
                    self.settings["live_ai_budget_micro"] = self.ai_budget_micro
                    save(self.config, self.settings)
            print(f"Live OpenAI mode selected; combined durable reservation cap: {budget} microdollars",
                  flush=True)

    def incident_db(self, query):
        return self.compose("exec", "-T", "postgres", "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
                            "-U", self.env["SNAPSHOT_DB_USER"], "-d", "incidents", "-c", query,
                            capture=True, timeout=15)

    def managed_activation(self):
        return self.incident_db("SELECT r.state||'|'||r.epoch||'|'||coalesce(r.pending_change::text,'')||'|'||"
                                "coalesce(a.artifact_revision,'')||'|'||coalesce(a.artifact_digest,'') "
                                "FROM script_registration r LEFT JOIN script_activation a "
                                "ON (a.bank_id,a.script_version,a.epoch)=(r.bank_id,r.script_version,r.epoch) "
                                "WHERE r.bank_id='mock-bank' AND r.script_version='v1'")

    def select_managed_artifact(self):
        """Bind platform processes to the immutable artifact currently authorized by Activation Ledger."""
        row = self.managed_activation()
        if not row:
            raise RuntimeError("No active mock-bank/v1 registration; explicitly activate a verified artifact first")
        fields = row.split("|")
        if len(fields) != 5 or fields[0] != "ACTIVE" or fields[2]:
            raise RuntimeError("Mock Bank activation is not in a stable ACTIVE state")
        _, epoch, _, revision, digest_value = fields
        if not epoch.isdecimal() or int(epoch) < 1 or not re.fullmatch(r"[a-f0-9]{64}", digest_value):
            raise RuntimeError("Mock Bank activation ledger identity is invalid")
        if revision != digest_value:
            raise RuntimeError("Mock Bank activation revision and digest do not match")
        active = revision_path(self.artifacts, revision)
        try:
            valid = not active.is_symlink() and active.is_dir() and verify(active) == digest_value
        except (OSError, ValueError):
            valid = False
        if not valid:
            raise RuntimeError("Ledger-authorized Mock Bank artifact is missing or failed integrity verification")
        release = self.state / "repair-release"
        source = existing_release_source(active, release, digest_value, RELEASE_FAILURE_POLICIES)
        if source is None:
            raise RuntimeError("Ledger-authorized artifact has no previously verified source attestation")
        self.revision = active
        self.revision = publish(active, self.artifacts, self.catalog, expected=digest_value)
        print(f"Using Activation Ledger artifact epoch {epoch}: {digest_value}", flush=True)

    def activate_managed_script(self, revision=None):
        """Explicitly activate a previously built and verified artifact; never called by startup."""
        if self.isolated:
            raise RuntimeError("Explicit managed activation is unavailable in isolated test environments")
        if not revision or not re.fullmatch(r"[a-f0-9]{64}", revision):
            raise RuntimeError("Explicit activation requires a full artifact digest")
        target = revision_path(self.artifacts, revision)
        if target.is_symlink() or not target.is_dir() or verify(target) != revision:
            raise RuntimeError("Requested activation artifact is missing or failed integrity verification")
        row = self.managed_activation()
        if not row:
            expected_epoch, active_digest = 0, None
        else:
            fields = row.split("|")
            if len(fields) != 5 or fields[0] != "ACTIVE" or fields[2]:
                raise RuntimeError("Cannot activate while the existing activation is not stable")
            expected_epoch = int(fields[1])
            active_digest = fields[4]
            if active_digest == revision:
                self.select_managed_artifact()
                print("Requested artifact is already active; no epoch change", flush=True)
                return
        source = existing_release_source(target, self.state / "repair-release", revision, RELEASE_FAILURE_POLICIES)
        if source is None:
            raise RuntimeError("Requested activation artifact has no pre-existing verified source attestation")
        self.revision = target
        self.manifests = self.state / "repair-release"
        self.source_commit = existing_release_source(target, self.manifests, revision,
                                                     RELEASE_FAILURE_POLICIES)["commit"]
        change = str(uuid.uuid4())
        activation = ["java", "-jar", self.app_jars["incident-manager"], "activation"]
        # The one-shot Activation Ledger CLI only needs operator database
        # connectivity; keep this path independent of paid worker credentials.
        mode = self.execution_mode
        self.execution_mode = "offline"
        try:
            env = self.incident_environment()
        finally:
            self.execution_mode = mode
        for feature in ("INVESTIGATION", "JAVA_REPAIR", "VALIDATION", "REVIEW", "KNOWLEDGE"):
            env[f"INCIDENT_{feature}_ENABLED"] = "false"
        env["INCIDENT_WORKFLOW_AUTOMATIC"] = "false"
        if active_digest is not None:
            # Validate the current active artifact and its attestation before staging a change.
            self.select_managed_artifact()
            self.revision = target
        self.cmd(activation + ["begin", "mock-bank", "v1", str(expected_epoch), change, revision, revision],
                 env=env, timeout=30)
        publish(target, self.artifacts, self.catalog, expected=revision)
        self.cmd(activation + ["confirm", "mock-bank", "v1", change, revision, revision],
                 env=env, timeout=30)
        print("Explicitly activated verified synthetic mock-bank/v1 artifact", flush=True)

    def validation_images(self):
        from pathlib import Path as _Path
        sys.path.insert(0, str(ROOT / "infrastructure/validation"))
        try:
            from worker import reactor_poms, TREE
        finally:
            sys.path.pop(0)
        groups = read(self.cache_path)["groups"]
        base = f"bcr-local-worker-base:{self.project}-{groups['worker-context']['output'][:24]}"
        bank_tag, java_tag = f"c12-bank:{self.project}", f"c12-java:{self.project}"
        archive = subprocess.run(["git", "-C", str(ROOT), "archive", self.source_commit, "--",
                                  "mock-bank/app", "mock-bank/pyproject.toml", "mock-bank/uv.lock"],
                                 capture_output=True, timeout=30, check=True).stdout
        with tempfile.TemporaryDirectory(prefix="managed-bank-image-", dir=self.state) as folder:
            context = Path(folder)
            extract_trusted_archive(archive, context)
            for relative in VALIDATION_BANK_OVERLAYS:
                target = context / relative
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes((ROOT / relative).read_bytes())
            self.docker("build", "-f", ROOT / "infrastructure/validation/MockBank.Dockerfile", "-t", bank_tag,
                        context, timeout=300)
        archive = subprocess.run(["git", "-C", str(ROOT), "archive", self.source_commit, "--", *reactor_poms(ROOT, self.source_commit), *TREE,
                                  "infrastructure/validation/Java.Dockerfile"],
                                 capture_output=True, timeout=30, check=True).stdout
        self.docker("build", "-f", "infrastructure/validation/Java.Dockerfile", "--build-arg", f"WORKER_IMAGE={base}",
                    "-t", java_tag, "-", input=archive, timeout=400)
        return bank_tag, java_tag

    def publisher_remote(self):
        remote = self.state / "publisher-remote.git"
        if not remote.exists():
            self.cmd(["git", "clone", "--bare", "--no-local", ROOT, remote], timeout=60)
        result = self.cmd(["git", "-C", remote, "rev-parse", "refs/heads/main"], capture=True)
        if result != self.source_commit:
            raise RuntimeError("Local simulated publisher main differs from the pinned source revision")
        return remote

    def down(self):
        if self.setup():
            try:
                observability.stop(self)
            except (OSError, RuntimeError, ValueError, subprocess.SubprocessError):
                print("Optional observability did not stop cleanly.", flush=True)
            for service in reversed(HOST_SERVICES):
                self.stop_service(service)
            if self.isolated:
                # Remove only this run's containers and bridges. Compose keeps named volumes.
                self.compose("down", "-t", "15", *SERVICES, timeout=65)
                owner = self.ownership()
                if owner is not None and not self.remove_idle_worker_network(self.network, owner):
                    raise RuntimeError("Could not safely remove the isolated worker network")
            else:
                self.compose("stop", "-t", "15", *SERVICES, timeout=65)
            print("Local services stopped", flush=True)

    def status(self):
        if not self.setup():
            print("Local environment has not been provisioned")
            return
        print(self.compose("ps", "-a", *SERVICES, capture=True), flush=True)
        if self.setup():
            print(f"Execution mode: {self.execution_mode}", flush=True)
        for name in HOST_SERVICES:
            owned = self.service_locked(name)
            try:
                ready = owned and self.owner(name) == read(self.state / (self.service_slot(name) + ".launch"))["identity"] and self.ready(name)
            except (OSError, HTTPError):
                ready = False
            location = self.url(name) if name in self.ports else "managed process"
            print(f"{name}: " + (f"ready at {location}" if ready else ("unready" if owned else "stopped")))
        observability.status(self)

    def logs(self, service):
        if service in observability.SERVICES:
            config = observability.settings(self)
            if config:
                print(observability.compose(self, config, "logs", "--tail", "100", service, capture=True))
            return
        if service in SERVICES:
            if self.setup():
                output = self.compose("logs", "--no-color", "--tail", "100", service, capture=True)
                for value in self.env.values():
                    output = output.replace(value, "[redacted]")
                print(output)
            return
        # Host logs can be inspected while the stack is stopped. Read the persisted slot
        # without running setup or provisioning any resources.
        self.settings = read(self.config) if self.config.exists() else {}
        for name in ((service,) if service else ("setup", *HOST_SERVICES)):
            path = self.state / (self.service_slot(name) + ".log")
            if path.exists():
                with path.open("rb") as stream:
                    stream.seek(max(0, path.stat().st_size - 65536))
                    print(f"== {name} ==")
                    output = stream.read().decode(errors="replace")
                    if self.settings:
                        for key in (*SECRETS, LEGACY_ALIAS_KEY, OPERATOR_TOKEN):
                            if self.settings.get(key):
                                output = output.replace(self.settings[key], "[redacted]")
                        launch = self.state / (self.service_slot(name) + ".launch")
                        if launch.is_file():
                            for secret in read(launch).get("environment", {}).values():
                                if isinstance(secret, str) and len(secret) >= 12:
                                    output = output.replace(secret, "[redacted]")
                    if os.environ.get("OPENAI_API_KEY"):
                        output = output.replace(os.environ["OPENAI_API_KEY"], "[redacted]")
                    print("\n".join(output.replace("demo_password", "[redacted]").splitlines()[-100:]))

    def activate_synthetic_script(self, installed):
        bank, version = installed["bankId"], installed["scriptVersion"]
        revision, artifact = installed["artifactRevision"], installed["artifactDigest"]
        change = str(uuid.uuid4())
        activation = ["java", "-jar", self.app_jars["incident-manager"], "activation"]
        env = self.incident_environment()
        # The activation CLI disables diagnosis, so omit features that depend on its application beans.
        env.update({f"INCIDENT_{feature}_ENABLED": "false" for feature in
                    ("INVESTIGATION", "JAVA_REPAIR", "VALIDATION", "REVIEW", "KNOWLEDGE")})
        self.cmd(activation + ["begin", bank, version, "0", change, revision, artifact], env=env, timeout=30)
        self.cmd(activation + ["confirm", bank, version, change, revision, artifact], env=env, timeout=30)

    def smoke_kafka(self, run=None):
        scripts = json.loads(http(self.url("bcr") + "/api/v1/scripts"))
        installed = next(script for script in scripts if script["bankId"] == "mock-bank" and script["isDefault"])
        self.activate_synthetic_script(installed)
        bank, version = installed["bankId"], installed["scriptVersion"]
        revision, artifact = installed["artifactRevision"], installed["artifactDigest"]
        if self.classified_smoke:
            self.smoke_classified_runs(run)
            return
        endpoint = self.url("snapshot") + "/internal/v1/snapshots"
        token = self.env["SNAPSHOT_API_TOKEN"]
        if self.normalized_failures:
            operation, role = "GET_TRANSACTIONS", "TRANSACTIONS"
            query = urlencode(dict(bankId=bank, scriptVersion=version, artifactDigest=artifact, operation=operation,
                                   pageRole=role, before=datetime.datetime.now(datetime.timezone.utc).isoformat()))
            baseline = json.loads(wait_for("stored transaction baseline", lambda: http(endpoint + "/baseline?" + query,
                                                                                       token=token), 30))
            source = http(f'{endpoint}/{baseline["run"]["runId"]}/{baseline["observationNo"]}/html', token=token)
            rows = list(re.finditer(rb'<tr class="transaction-row">.*?</tr>', source))
            if len(rows) < 3:
                raise RuntimeError("Expected a stored multi-row transaction baseline")
            # Transaction evidence contains only canonical attribute tokens and element markup.
            variants = (source[:rows[0].start()] + source[row.end():] for row in rows[:2])
            expected_finding, expected_incidents, policy = "DATA_VARIATION_ONLY", 2, 2
        else:
            operation, role = "LOGIN", "LOGIN_FORM"
            variants = (b"<body><form></form></body>",)
            expected_finding, expected_incidents, policy = "STRUCTURE_CHANGED", 1, 1

        def projection(node, depth=0):
            current = (depth, node.tag, *(node.get(name, "") for name in ("id", "class", "name")))
            yield "\t".join(map(str, current))
            for child in node:
                yield from projection(child, depth + 1)

        run_ids = []
        for html in variants:
            run_id = str(uuid.uuid4())
            run_ids.append(run_id)
            event = {"schemaVersion": 1, "eventId": f"observed/{run_id}/0", "observation": {
                "run": {"runId": run_id, "bankId": bank, "scriptVersion": version,
                        "artifactRevision": revision, "artifactDigest": artifact},
                "observationNo": 0, "observedAt": datetime.datetime.now(datetime.timezone.utc).isoformat(),
                "operation": operation, "pageRole": role, "outcome": "FAILURE",
                "projection": "\n".join(projection(ElementTree.fromstring(html))),
                "structuralSha256": hashlib.sha256(b"ngwi-html-structure-v1\n" + html).hexdigest(),
            }}
            self.compose("exec", "-T", "kafka", "/opt/kafka/bin/kafka-console-producer.sh",
                         "--bootstrap-server", KAFKA_INTERNAL, "--topic", KAFKA_TOPICS[0],
                         "--property", "parse.key=true", "--producer-property", "acks=all",
                         input=(bank + "\t" + json.dumps(event) + "\n").encode(), timeout=20)
            wait_for("Kafka snapshot storage", lambda: http(f"{endpoint}/{run_id}/0/html", token=token) == html, 30)

        def incident_published():
            anchors = ", ".join(f"'{run_id}'" for run_id in run_ids)
            sql = f"""SELECT count(*) FROM incident_outbox o JOIN diagnosis_job j USING (job_id)
                JOIN incident i USING (incident_id) WHERE i.anchor_run_id IN ({anchors}) AND o.sent_at IS NOT NULL
                AND i.fingerprint_version={policy} AND i.failure_count=1
                AND j.notified_at IS NOT NULL AND j.state='COMPLETED'
                AND j.result->>'finding'='{expected_finding}' AND j.result->>'ruleVersion'='3'"""
            return self.compose("exec", "-T", "postgres", "psql", "-XAt", "-U", self.incident_user, "-d", "incidents",
                                "-c", sql, capture=True) == str(expected_incidents)

        wait_for("read-only incident diagnosis", incident_published, 45)

    def smoke_classified_runs(self, run):
        bank_data = self.url("bank") + "/admin/data"
        runs = []
        try:
            for mode in ("marked-footer", "marked-footer-expanded", "marked-footer-unrelated"):
                http(bank_data, {"mode": mode}, method="PUT", ca=self.ca)
                outcome = run()
                failure = outcome.get("scriptFailure") or {}
                if (outcome["status"] != "SCRIPT_FAILURE" or failure.get("operation") != "GET_TRANSACTIONS"
                        or failure.get("failureReason") != "SELECTOR_MISMATCH"):
                    raise RuntimeError(f"Unexpected classified worker result for {mode}")
                runs.append(str(uuid.UUID(outcome["runId"])))
        finally:
            http(bank_data, {"mode": "default"}, method="PUT", ca=self.ca)

        def delivered():
            sql = f"""SELECT count(DISTINCT e.run_id), count(DISTINCT i.incident_id),
                count(DISTINCT e.content_sha256),
                count(DISTINCT i.incident_id) FILTER (WHERE i.failure_count=2
                    AND j.failure_context->>'step'='transactions.require-marked-rows'
                    AND j.preparation_status='SOURCE_MISSING' AND j.baseline_ref IS NOT NULL),
                count(DISTINCT i.incident_id) FILTER (WHERE i.failure_count=1 AND j.failure_context IS NULL
                    AND j.preparation_status='INELIGIBLE')
                FROM incident_evidence e JOIN incident i USING (incident_id) JOIN diagnosis_job j USING (incident_id)
                WHERE e.run_id IN ('{runs[0]}','{runs[1]}','{runs[2]}') AND i.fingerprint_version=3"""
            return self.compose("exec", "-T", "postgres", "psql", "-XAt", "-U", self.incident_user, "-d", "incidents",
                                "-c", sql, capture=True) == "3|2|3|1|1"

        wait_for("classified worker grouping and unrelated failure isolation", delivered, 50)
        print("Classified smoke passed: different transaction counts coalesced, unrelated failure remained separate")

    def verify_run_evidence(self, run_id, terminal, expect_html):
        endpoint = self.url("snapshot") + f"/internal/v1/snapshots/runs/{uuid.UUID(run_id)}/evidence"
        token = self.evidence_read_token()

        def persisted():
            payload = http(endpoint, token=token)
            view = json.loads(payload)
            return (payload, view) if (not expect_html or any(
                ref["availability"] == "METADATA_MATCHED" for ref in view["references"])) else None

        payload, view = wait_for("ordered run evidence", persisted, 40)
        manifest = view["manifest"]
        events = [entry["event"] for entry in view["timeline"]]
        kinds = [event["kind"] for event in events]
        if (view["coverage"] != "BEST_EFFORT" or manifest["terminal"] != terminal
                or manifest["run"]["runId"] != run_id
                or [event["sequence"] for event in events] != list(range(len(events)))
                or "NAVIGATION_STARTED" not in kinds or "DOCUMENT_CHANGED" not in kinds
                or kinds.index("NAVIGATION_STARTED") >= kinds.index("DOCUMENT_CHANGED")
                or any(marker in payload for marker in
                       (b"demo_user", b"demo_password", b"synthetic-private-evidence", b"host.docker.internal"))):
            raise RuntimeError("Run evidence did not preserve order, identity or privacy")
        try:
            http(endpoint)
        except HTTPError as error:
            if error.code != 401:
                raise
        else:
            raise RuntimeError("Run evidence read unexpectedly allowed without authentication")
        print(f"Run evidence smoke: {terminal}, {len(events)} events, {len(view['references'])} references, "
              f"{len(payload)} response bytes, truncated={manifest['trace']['truncated']}", flush=True)
        return view

    def evidence_success_cooldown(self, operation):
        digest = hashlib.sha256()
        for part in (self.project, "mock-bank", "v1", self.revision.name, operation):
            encoded = part.encode()
            digest.update(len(encoded).to_bytes(4, "big"))
            digest.update(encoded)
        key = "ngwi:snapshot-sampling:v2:{" + digest.hexdigest() + "}:reservation"
        return self.compose("exec", "-T", "redis", "redis-cli", "GET", key, capture=True) == "delivered"

    def smoke_evidence_variations(self, run, bank_data, endpoint, token):
        for operation in ("LOGIN", "GET_ACCOUNTS", "GET_TRANSACTIONS"):
            wait_for(f"Redis success cooldown for {operation}", lambda: self.evidence_success_cooldown(operation), 30)
        try:
            for mode, lengths in (("evidence-intermediate", None), ("evidence-paginated", [2, 2]),
                                  ("evidence-hierarchy", [5, 5])):
                http(bank_data, {"mode": mode}, method="PUT", ca=self.ca)
                started = time.monotonic()
                result = run()
                elapsed = time.monotonic() - started
                if lengths is None:
                    failure = result.get("scriptFailure") or {}
                    if (result["status"] != "SCRIPT_FAILURE" or failure.get("operation") != "GET_TRANSACTIONS"
                            or failure.get("failureReason") != "SELECTOR_MISMATCH"):
                        raise RuntimeError("Intermediate document did not preserve the original script failure")
                else:
                    accounts = (result.get("snapshot") or {}).get("accounts", [])
                    if result["status"] != "SUCCESS" or [len(a["transactions"]) for a in accounts] != lengths:
                        raise RuntimeError(f"Unexpected banking result for synthetic {mode} evidence")
                view = self.verify_run_evidence(result["runId"], result["status"], lengths is None)
                no_reservation = {step["event"]["operation"] for step in view["timeline"]
                                  if step["event"]["kind"] == "CAPTURE_NOT_RESERVED"}
                if lengths is not None and (view["references"] or no_reservation !=
                                            {"LOGIN", "GET_ACCOUNTS", "GET_TRANSACTIONS"}):
                    raise RuntimeError("Expected explicit success capture omissions during the Redis cooldown")
                changes = {step["event"]["document"] for step in view["timeline"]
                           if step["event"]["kind"] == "DOCUMENT_CHANGED" and step["event"]["frameRole"] == "MAIN"}
                if len(changes) < (3 if lengths is None else 4):
                    raise RuntimeError(f"Missing document transitions for synthetic {mode} evidence")
                if lengths is None:
                    ref = next(ref["observation"] for ref in view["references"]
                               if ref["availability"] == "METADATA_MATCHED" and ref["observation"]["outcome"] == "FAILURE")
                    html = http(f"{endpoint}/{result['runId']}/{ref['observationNo']}/html", token=token)
                    if not any(step["link"] == "LINKED" and step["observationNo"] == ref["observationNo"]
                               for step in view["timeline"]):
                        raise RuntimeError("Failure snapshot was not linked to its timeline capture")
                    if b"<nav>" not in html or b"<table" in html:
                        raise RuntimeError("Sanitized failure did not retain the intermediate-page structure")
                    if b"synthetic-private-evidence" in html or b"?part=" in html or b"data-session=" in html:
                        raise RuntimeError("Synthetic private evidence escaped HTML sanitization")
                print(f"Run evidence banking wall time ({mode}): {elapsed:.3f}s", flush=True)
        finally:
            http(bank_data, {"mode": "default"}, method="PUT", ca=self.ca)

    def smoke(self):
        bank_admin = self.url("bank") + "/admin/layout"
        endpoint = self.url("snapshot") + "/internal/v1/snapshots"
        token = self.env["SNAPSHOT_API_TOKEN"]

        def layout(version):
            response = http(bank_admin, {"version": version}, method="PUT", ca=self.ca)
            if json.loads(response)["version"] != version:
                raise RuntimeError("Mock Bank did not change layout")

        def run():
            try:
                return json.loads(http(self.url("bcr") + "/api/v1/runs", {"bankId": "mock-bank"}, timeout=65),
                                  parse_float=Decimal)
            except HTTPError as error:
                raise RuntimeError(f"BCR smoke request returned HTTP {error.code}. See {self.state / 'bcr.log'}") from error

        def evidence(run_id, selector):
            for number in range(16):
                try:
                    html = http(f"{endpoint}/{run_id}/{number}/html", token=token)
                except HTTPError as error:
                    if error.code != 404:
                        raise
                    continue
                if any(credential in html for credential in (b"demo_password", b"demo_user")):
                    raise RuntimeError("Snapshot exposed a synthetic banking credential")
                if selector in html:
                    return True
            return False

        try:
            layout("v1")
            runs = []
            accepted = None
            for _ in range(3):
                result = run()
                snapshot = result.get("snapshot") or {}
                accounts = snapshot.get("accounts", [])
                if (result["status"] != "SUCCESS" or snapshot.get("totalBalance") != Decimal("32950.50")
                        or snapshot.get("currency") != "USD" or len(accounts) != 2
                        or sum(len(account["transactions"]) for account in accounts) != 10):
                    raise RuntimeError("V1 did not return the expected accounts and transactions")
                runs.append(result["runId"])
                # The first request can finish before Lettuce's cold connection
                # is usable within the sampling budget. Retry only in this stack.
                accepted = poll(lambda: next((run_id for run_id in runs if evidence(run_id, b"loginForm")), None), 8)
                if accepted:
                    break
            if not accepted:
                raise RuntimeError("No V1 login evidence was stored after three successful runs")
            query = urlencode(dict(bankId="mock-bank", scriptVersion="v1", artifactDigest=self.revision.name,
                                   operation="LOGIN", pageRole="LOGIN_FORM",
                                   before=datetime.datetime.now(datetime.timezone.utc).isoformat().replace("+00:00", "Z")))
            def matches_baseline():
                metadata = json.loads(http(endpoint + "/baseline?" + query, token=token))
                return (metadata["run"]["runId"] == accepted and metadata["outcome"] == "SUCCESS"
                        and metadata["structuralSha256"] and metadata["contentSha256"])

            wait_for("persisted success metadata", matches_baseline, 40)
            if self.run_evidence_smoke:
                self.verify_run_evidence(accepted, "SUCCESS", True)
            layout("v2")
            result = run()
            failure = result.get("scriptFailure") or {}
            if (result["status"] != "SCRIPT_FAILURE" or failure.get("operation") != "LOGIN"
                    or failure.get("failureReason") != "SELECTOR_MISMATCH"):
                raise RuntimeError("V2 did not return LOGIN / SELECTOR_MISMATCH")
            wait_for("persisted failure HTML", lambda: evidence(result["runId"], b"sign-in-form"), 40)
            if self.run_evidence_smoke:
                self.verify_run_evidence(result["runId"], "SCRIPT_FAILURE", True)
        finally:
            layout("v1")
        if run()["status"] != "SUCCESS":
            raise RuntimeError("V1 did not succeed after restoration")
        self.smoke_kafka(run)
        bank_data = self.url("bank") + "/admin/data"
        try:
            for mode, lengths in (("single", [1]), ("expanded", [6, 5, 0]), ("reordered", [5, 5]), ("empty", [])):
                http(bank_data, {"mode": mode}, method="PUT", ca=self.ca)
                result = run()
                snapshot = result.get("snapshot") or {}
                accounts = snapshot.get("accounts", [])
                if result["status"] != "SUCCESS" or [len(account["transactions"]) for account in accounts] != lengths:
                    raise RuntimeError(f"Unexpected banking result for synthetic {mode} data")
                if mode == "reordered" and accounts[0]["transactions"][0]["transactionId"] != "TX-005":
                    raise RuntimeError("Synthetic reversed transactions were not returned in page order")
        finally:
            http(bank_data, {"mode": "default"}, method="PUT", ca=self.ca)
        if self.run_evidence_smoke:
            self.smoke_evidence_variations(run, bank_data, endpoint, token)
        print("Smoke passed: HTTPS worker, V1 and V2, dynamic data, Kafka, MinIO, read-only incident diagnosis")


def main():
    parser = argparse.ArgumentParser(prog="./dev.sh")
    parser.add_argument("command", choices=("up", "down", "restart", "status", "logs", "test", "activate"))
    parser.add_argument("service", choices=("setup", *SERVICES, *HOST_SERVICES, *observability.SERVICES, LEGACY_RUNTIME), nargs="?")
    parser.add_argument("--rebuild", action="store_true")
    parser.add_argument("--live-ai", action="store_true", help="Explicitly enable bounded OpenAI worker execution")
    parser.add_argument("--observability", action="store_true", help="Start the local observability stack")
    parser.add_argument("--revision", help="Full immutable artifact digest for explicit script activation")
    args = parser.parse_args()
    if (args.service and args.command != "logs" or args.rebuild and args.command != "up"
            or args.live_ai and args.command != "up"
            or args.revision and args.command != "activate"
            or args.command == "activate" and not args.revision):
        parser.error("Use --revision with activate, a service with logs, or --rebuild/--live-ai with up")
    os.umask(0o077)
    base = Path(os.environ.get("DEV_STATE_DIR", ROOT / ".local/dev")).resolve()
    local_state = (ROOT / ".local").resolve()
    if (base == ROOT or ROOT in base.parents) and local_state not in base.parents:
        parser.error("DEV_STATE_DIR inside the checkout must be under the ignored .local directory")
    project = os.environ.get("DEV_PROJECT")
    if project is None:
        config = base / "environment.json"
        project = "ngwi-dev" if config.is_file() and read(config).get("project") == "ngwi-dev" else "bcr-dev"
    testing = args.command == "test"
    if testing:
        project = "bcr-test-" + secrets.token_hex(5)
        base = base.parent / project
    stack = Stack(base, project, testing, "live" if args.live_ai else None)
    stack.enable_observability = args.observability
    # Maven's target directories are shared between profiles in one checkout.
    lock_dir = ROOT / ".local"
    lock_dir.mkdir(mode=0o700, exist_ok=True)
    with (lock_dir / "dev.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        try:
            if testing:
                print(f"Isolated smoke state: {base}", flush=True)
                try:
                    stack.cmd(["npm", "test"], cwd=ROOT / "dashboard", timeout=180)
                    stack.cmd([sys.executable, "-B", LOCAL / "dashboard_test.py"], timeout=60)
                    try:
                        stack.up()
                    except DockerNetworkPoolExhausted:
                        if not stack.reclaim_test_networks():
                            raise
                        print("Released idle worker networks from earlier smoke tests; retrying startup", flush=True)
                        stack.up()
                    stack.smoke()
                finally:
                    stack.down()
            elif args.command == "logs":
                stack.logs("bcr" if args.service == LEGACY_RUNTIME else args.service)
            elif args.command == "restart":
                stack.down()
                stack.up()
            elif args.command == "up":
                stack.up(args.rebuild)
            elif args.command == "activate":
                if not stack.setup(create=False):
                    raise RuntimeError("Managed environment is not initialized; start it before explicit activation")
                stack.prerequisites()
                stack.infrastructure()
                stack.build(False)
                stack.activate_managed_script(args.revision)
            else:
                getattr(stack, args.command)()
        except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
            # HTTP failures can carry a request URL but no headers or evidence.
            print(f"Local {args.command} failed: {error}. Logs: {stack.log_path.parent}", file=sys.stderr)
            return 1
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except BlockingIOError:
        sys.exit("Another local environment command holds the checkout lock")
    except (OSError, ValueError) as error:
        sys.exit(f"Local environment setup failed: {error}")
