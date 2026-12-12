"""Local development stack. All mutable state belongs to one checkout and profile."""
import argparse
import base64
from contextlib import ExitStack
import datetime
from decimal import Decimal
import fcntl
import hashlib
import hmac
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
import time
import uuid
from xml.etree import ElementTree
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import HTTPRedirectHandler, HTTPSHandler, ProxyHandler, Request, build_opener

from artifact import atomic, digest, provision_release, publish, revision_path

ROOT = Path.cwd()
LOCAL = ROOT / "infrastructure/local"
BANK = ROOT / "mock-bank"
WORKER = ROOT / "infrastructure/ngwi-worker"
CONTEXT = ROOT / "ngwi-worker/target/docker"
BUNDLE = ROOT / "bank-scripts/mock-bank-v1/target/artifact-bundle"
API = "bank-scripts/bank-script-api"
SCRIPT_MODULE = "bank-scripts/mock-bank-v1"
# Maven may rebuild upstream modules in the selected reactor. Only selected
# outputs are promoted into the local cache.
BUILD_GROUPS = {
    "snapshot-service": ("snapshot-service", "hintsdk", API),
    "incident-manager": ("incident-manager", "hintsdk", API),
    "ngwi-simulator": ("ngwi-simulator", "ngwi-worker", "hintsdk", API),
    "worker-context": ("ngwi-worker", "hintsdk", API),
    "bank-script": (SCRIPT_MODULE, "hintsdk", API),
}
BUILD_PROFILES = {"worker-context": "docker-worker", "bank-script": "artifact-bundle"}
APPS = ("snapshot-service", "ngwi-simulator", "incident-manager")
SERVICES = ("redis", "postgres", "minio", "kafka")
HOST_SERVICES = ("bank", "snapshot", "ngwi", "incident", "dashboard")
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
    "ngwi": (18080, ("DEV_NGWI_PORT",)), "redis": (16380, ("DEV_REDIS_PORT", "NGWI_REDIS_PORT")),
    "postgres": (15433, ("SNAPSHOT_DB_PORT",)), "minio": (29000, ("SNAPSHOT_MINIO_PORT",)),
    "console": (29001, ("SNAPSHOT_MINIO_CONSOLE_PORT",)),
    "kafka": (19092, ("SNAPSHOT_KAFKA_PORT",)),
    "incident": (18083, ("DEV_INCIDENT_PORT",)),
    "dashboard": (18084, ("DEV_DASHBOARD_PORT",)),
}
SECRETS = ("SNAPSHOT_DB_USER", "SNAPSHOT_DB_PASSWORD", "SNAPSHOT_MINIO_ROOT_USER",
           "SNAPSHOT_MINIO_ROOT_PASSWORD", "SNAPSHOT_S3_ACCESS_KEY", "SNAPSHOT_S3_SECRET_KEY",
           "SNAPSHOT_API_TOKEN", "NGWI_EVIDENCE_ALIAS_KEY", "MOCK_BANK_SESSION_SECRET",
           "DASHBOARD_OPERATOR_PASSWORD", "DASHBOARD_REVIEWER_PASSWORD", "DASHBOARD_REVIEWER_TOKEN")
OPERATOR_TOKEN = "INCIDENT_INVESTIGATION_OPERATOR_TOKEN"
LABEL = "local.ngwi.owner"
SELECTORS = "loginForm,sign-in-form,accountsList,transactionsTable"
NORMALIZATION_SELECTORS = (
    "totalBalance,amount,transaction-row,transaction-id,transaction-date,transaction-description,"
    "transaction-amount,transaction-type,transaction-currency,account-item,account-type,number,"
    "account-number,balance,account-balance,account-currency,transactions-link"
)
BUCKET = "ngwi-snapshots"
KAFKA_TOPICS = ("ngwi.snapshot.observed.v1", "ngwi.snapshot.observed.dlq.v1",
                "ngwi.snapshot.stored.v1", "ngwi.snapshot.failure-stored.v1",
                "ngwi.incident.diagnosis-requested.v1", "ngwi.incident.failure.dlq.v1", "ngwi.snapshot.failure-stored.v2")
KAFKA_INTERNAL = "127.0.0.1:19092"


def save(path, value):
    atomic(path, (json.dumps(value, indent=2, sort_keys=True) + "\n").encode())


def read(path):
    return json.loads(path.read_text())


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
    jars = [directory / "ngwi-worker.jar", *sorted((directory / "lib").glob("*.jar"))]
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


class Stack:
    def __init__(self, state, project, isolated=False):
        self.state = state
        self.project = project
        self.isolated = isolated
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
                                    "{{index " + location + ' "' + LABEL + '"}}', item,
                                    capture=True, private=True, check=item in found)
                if owner is not None:
                    yield owner

    def ownership(self):
        for owner in self.resources():
            if owner != self.settings["owner"]:
                raise RuntimeError("Compose project contains resources with uncertain ownership")
        owner = self.docker("network", "inspect", "--format", '{{index .Labels "' + LABEL + '"}}',
                            self.network, capture=True, check=False, private=True)
        if owner is not None and owner != self.settings["owner"]:
            raise RuntimeError("Worker network is already owned by another environment")
        return owner

    def remove_idle_worker_network(self, name, owner):
        result = self.docker("network", "inspect", name, capture=True, check=False, private=True)
        if result is None:
            return False
        network, = json.loads(result)
        identifier = network.get("Id", "")
        if (network.get("Name") != name or network.get("Driver") != "bridge"
                or (network.get("Labels") or {}).get(LABEL) != owner
                or network.get("Containers") or not re.fullmatch(r"[a-f0-9]{64}", identifier)):
            return False
        self.docker("network", "rm", identifier, private=True)
        return True

    def reclaim_test_networks(self):
        reclaimed = 0
        for state in sorted(self.state.parent.glob("ngwi-test-*")):
            config = state / "environment.json"
            if (state == self.state or state.is_symlink() or not re.fullmatch(r"ngwi-test-[a-f0-9]{10}", state.name)
                    or config.is_symlink() or not config.is_file()
                    or any((state / f"{service}.sock").exists() for service in HOST_SERVICES)):
                continue
            try:
                settings = read(config)
            except (OSError, ValueError):
                continue
            owner = settings.get("owner", "")
            if (settings.get("project") != state.name or settings.get("checkout") != str(ROOT)
                    or not re.fullmatch(r"[a-f0-9]{32}", owner)):
                continue
            running = self.docker("ps", "-q", "--filter", f"label=com.docker.compose.project={state.name}", capture=True)
            if not running and self.remove_idle_worker_network(state.name + "-worker", owner):
                reclaimed += 1
                if reclaimed == 2:
                    break
        return reclaimed

    def setup(self, create=False):
        if self.config.exists():
            if self.config.is_symlink() or stat.S_IMODE(self.config.stat().st_mode) != 0o600:
                raise RuntimeError("Persisted local credentials must have mode 0600")
            self.settings = read(self.config)
            if self.settings["project"] != self.project or self.settings["checkout"] != str(ROOT):
                raise RuntimeError("State directory belongs to another project or checkout")
            if OPERATOR_TOKEN not in self.settings:
                self.settings[OPERATOR_TOKEN] = secrets.token_hex(32)
                save(self.config, self.settings)
            changed = False
            for key in ("DASHBOARD_OPERATOR_PASSWORD", "DASHBOARD_REVIEWER_PASSWORD", "DASHBOARD_REVIEWER_TOKEN"):
                if key not in self.settings:
                    self.settings[key] = secrets.token_urlsafe(24)
                    changed = True
            if changed:
                save(self.config, self.settings)
            if not all(re.fullmatch(r"[A-Za-z0-9_-]{6,128}", self.settings.get(key, "")) for key in SECRETS):
                raise RuntimeError("Persisted credentials are incomplete or invalid")
            if not re.fullmatch(r"[A-Za-z0-9_-]{64,128}", self.settings.get(OPERATOR_TOKEN, "")):
                raise RuntimeError("Persisted reporting operator credential is invalid")
            missing = [name for name in PORTS if name not in self.settings["ports"]]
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
                        if override in os.environ and int(os.environ[override]) != self.settings["ports"][name]:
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
            self.settings = dict(project=self.project, checkout=str(ROOT), owner=secrets.token_hex(16), ports=ports)
            for key in SECRETS:
                self.settings[key] = secrets.token_hex(32)
            self.settings[OPERATOR_TOKEN] = secrets.token_hex(32)
            for key in ("SNAPSHOT_DB_USER", "SNAPSHOT_MINIO_ROOT_USER", "SNAPSHOT_S3_ACCESS_KEY"):
                self.settings[key] = "ngwi" + secrets.token_hex(8)
            save(self.config, self.settings)
        else:
            return False
        self.ports = {**{name: default for name, (default, _) in PORTS.items()}, **self.settings["ports"]}
        self.env = {key: self.settings[key] for key in SECRETS}
        self.env[OPERATOR_TOKEN] = self.settings[OPERATOR_TOKEN]
        cluster_id = base64.urlsafe_b64encode(bytes.fromhex(self.settings["owner"])).decode().rstrip("=")
        self.env.update(SNAPSHOT_KAFKA_CLUSTER_ID=cluster_id, SNAPSHOT_KAFKA_PORT=str(self.ports["kafka"]),
                        NGWI_REDIS_PORT=str(self.ports["redis"]), SNAPSHOT_DB_PORT=str(self.ports["postgres"]),
                        SNAPSHOT_MINIO_PORT=str(self.ports["minio"]),
                        SNAPSHOT_MINIO_CONSOLE_PORT=str(self.ports["console"]),
                        SNAPSHOT_DB_URL=f'jdbc:postgresql://127.0.0.1:{self.ports["postgres"]}/snapshots',
                        SNAPSHOT_S3_ENDPOINT=self.url("minio"), SNAPSHOT_S3_BUCKET=BUCKET)
        self.ownership()
        labels = {"labels": {LABEL: self.settings["owner"]}}
        overlay = {"services": dict.fromkeys(SERVICES, labels), "volumes": dict.fromkeys(VOLUMES, labels),
                   "networks": {"default": labels}}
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
                          "-days", "3650", "-subj", "/CN=NGWI local development CA",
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
        volumes = {name: {"name": f"{self.project}_{name}", "labels": {LABEL: self.settings["owner"]}}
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
            self.docker("network", "create", "--label", f'{LABEL}={self.settings["owner"]}', self.network,
                        private=True)
        self.prepare_minio()
        self.prepare_kafka()
        self.prepare_incident_database()

    def prepare_kafka(self):
        topics = KAFKA_TOPICS
        if self.classified_smoke:
            topics += ("ngwi.snapshot.observed.v2", "ngwi.snapshot.failure-stored.v3")
        if self.run_evidence_smoke:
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
        if not self.classified_smoke:
            return {}
        return {"FAILURE_RELEASE_CATALOG": str(self.state / "release-evidence" / "release.tsv")}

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

    def incident_environment(self):
        password = hmac.new(self.env["SNAPSHOT_DB_PASSWORD"].encode(), b"ngwi-local-incident-db-v1", "sha256").hexdigest()
        return {
            "INCIDENT_DB_USER": "ngwi_incident", "INCIDENT_DB_PASSWORD": password,
            "INCIDENT_DB_URL": f'jdbc:postgresql://127.0.0.1:{self.ports["postgres"]}/incidents',
            "INCIDENT_KAFKA_BOOTSTRAP": f'127.0.0.1:{self.ports["kafka"]}', "INCIDENT_KAFKA_ENABLED": "true",
            "INCIDENT_DIAGNOSIS_ENABLED": "true",
            "INCIDENT_REPORTING_ENABLED": os.environ.get("INCIDENT_REPORTING_ENABLED", "true"),
            OPERATOR_TOKEN: self.settings[OPERATOR_TOKEN],
            "INCIDENT_KAFKA_NORMALIZED_FAILURES": str(self.normalized_failures).lower(),
            "INCIDENT_ACTIVATION_FINGERPRINT_POLICY": "3" if self.classified_smoke else "2" if self.normalized_failures else "1",
            "INCIDENT_KAFKA_CLASSIFIED_FAILURES": str(self.classified_smoke).lower(),
            "INCIDENT_DIAGNOSIS_SNAPSHOT_URL": self.url("snapshot") + "/internal/v1/snapshots",
            "INCIDENT_DIAGNOSIS_READ_TOKEN": self.evidence_read_token(),
            **self.normalization_environment(),
            **self.classification_environment(),
        }

    def prepare_incident_database(self):
        password = self.incident_environment()["INCIDENT_DB_PASSWORD"]
        # Send the derived local credential over stdin and preserve any existing database.
        sql = f"""SELECT format('CREATE ROLE ngwi_incident LOGIN PASSWORD %L', '{password}')
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname='ngwi_incident')
\\gexec
SELECT 'CREATE DATABASE incidents OWNER ngwi_incident'
WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname='incidents')
\\gexec
SELECT CASE WHEN EXISTS (SELECT FROM pg_database d JOIN pg_roles r ON d.datdba=r.oid
    WHERE d.datname='incidents' AND r.rolname='ngwi_incident' AND r.rolcanlogin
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
            {"Effect": "Allow", "Action": ["s3:GetBucketLocation", "s3:ListBucket"], "Resource": [f"arn:aws:s3:::{BUCKET}"]},
            {"Effect": "Allow", "Action": ["s3:GetObject", "s3:PutObject"], "Resource": [f"arn:aws:s3:::{BUCKET}/*"]},
        ]}
        tag = "ngwi-local-minio-client:" + digest(LOCAL / "minio-client.Dockerfile")[:20]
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
                f"mc --json anonymous get admin/{BUCKET} || :",
                f"mc --json admin policy info admin {BUCKET} || :",
                f"mc --json admin user info admin {user} || :",
                f"if mc ls service/{BUCKET} >/dev/null 2>&1; then",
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
                    or account.get("policyName", "") not in ("", BUCKET) or account.get("memberOf")):
                raise RuntimeError("Existing MinIO service account has unexpected settings")
            if bucket is not None and stored_policy is not None and account and account.get("policyName") == BUCKET:
                if not access:
                    raise RuntimeError("Persisted MinIO service credentials cannot access the bucket")
                return []
            commands = []
            if bucket is None:
                commands.append(f"mc mb admin/{BUCKET}")
            if stored_policy is None:
                commands.extend([f"printf '%s' '{json.dumps(policy)}' > /tmp/policy.json",
                                 f"mc admin policy create admin {BUCKET} /tmp/policy.json"])
            if account is None:
                commands.append(f"mc admin user add admin {user} {secret}")
            if account is None or not account.get("policyName"):
                commands.append(f"mc admin policy attach admin {BUCKET} --user {user}")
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
                self.revision = publish(revision, self.artifacts, self.catalog, expected=value)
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
                    self.revision = publish(BUNDLE, self.artifacts, self.catalog)
                    value = self.revision.name
                groups[group] = {"input": keys[group], "output": value}
            cache["groups"] = groups
            save(self.cache_path, cache)

        # BuildKit can export different image IDs for the same context. Keep
        # the tags aligned with the project-scoped cache that pins those IDs.
        context_key = groups["worker-context"]["output"][:24]
        base = f"ngwi-local-worker-base:{self.project}-{context_key}"
        base_id = self.image(base)
        if rebuild or not base_id or base_id != cache.get("base_image"):
            print("Building ARM64 worker image", flush=True)
            self.docker("build", "--platform", "linux/arm64", "--tag", base, context, timeout=900)
            base_id = self.image(base)
        if base_id is None:
            raise RuntimeError("Worker base image is missing or has an unexpected platform")
        tls_key = fingerprint([LOCAL / "worker-tls.Dockerfile", self.ca], base_id)
        tls = f"ngwi-local-worker-tls:{self.project}-{tls_key[:24]}"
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
                endpoint.connect(name + ".sock")
            finally:
                os.chdir(previous)
            endpoint.sendall((request + "\n").encode())
            return endpoint.recv(128).decode().strip()

    def owner(self, name):
        try:
            return self.socket_request(name, "status")
        except (FileNotFoundError, ConnectionRefusedError):
            return None

    def service_locked(self, name):
        with (self.state / (name + ".lock")).open("a") as lock:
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
            self.check_port(name)
            return
        spec = self.state / (name + ".launch")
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
            "DASHBOARD_NGWI_URL": self.url("ngwi"),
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
        }

    def start(self, name, command, environment, inputs, cwd=ROOT):
        spec_path = self.state / (name + ".launch")
        spec = {"command": [str(arg) for arg in command], "cwd": str(cwd), "environment": environment}
        spec["fingerprint"] = fingerprint(inputs, json.dumps(spec, sort_keys=True))
        if self.service_locked(name):
            previous = read(spec_path)
            wait_for(f"{name} ownership", lambda: self.owner(name) == previous["identity"], 5)
            if spec["fingerprint"] == previous["fingerprint"] and poll(
                lambda: self.owner(name) == previous["identity"] and self.ready(name), 5
            ):
                print(f"{name} already ready at {self.url(name)}", flush=True)
                return
            self.stop_service(name)
        self.check_port(name)
        spec["identity"] = secrets.token_hex(24)
        save(spec_path, spec)
        log = self.state / (name + ".log")
        host_env = {key: value for key, value in os.environ.items()
                    if key in ("PATH", "HOME", "TMPDIR", "LANG", "LC_ALL")}
        host_env["PYTHONDONTWRITEBYTECODE"] = "1"
        with log.open("ab") as output, (self.state / (name + ".lock")).open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            process = subprocess.Popen([sys.executable, "-B", LOCAL / "owner.py", name, str(lock.fileno())],
                                       cwd=self.state, start_new_session=True, stdin=subprocess.DEVNULL,
                                       stdout=output, stderr=output, pass_fds=(lock.fileno(),), env=host_env)
        try:
            wait_for(f"{name} startup", lambda: self.owner(name) == spec["identity"], 8)
            wait_for(name, lambda: self.owner(name) == spec["identity"] and self.ready(name), 60)
        except RuntimeError as error:
            process.poll()
            raise RuntimeError(f"{error}. See {log}") from error
        print(f"{name} ready at {self.url(name)}", flush=True)

    def simulator_config(self):
        values = {
            "server.port": self.ports["ngwi"],
            "ngwi.catalog-path": self.catalog,
            "ngwi.artifact-root": self.artifacts,
            "ngwi.runtime.docker-executable": shutil.which("docker"),
            "ngwi.runtime.docker-socket": self.socket,
            "ngwi.runtime.seccomp-profile": WORKER / "seccomp.json",
            "ngwi.runtime.network": self.network,
            "ngwi.runtime.image-id": self.image_id,
            "ngwi.runtime.journal-directory": self.state / "journal",
            "ngwi.banks.mock-bank.base-uri": f'https://host.docker.internal:{self.ports["bank"]}',
            "ngwi.banks.mock-bank.username": "${NGWI_BANK_USERNAME}",
            "ngwi.banks.mock-bank.password": "${NGWI_BANK_PASSWORD}",
            "ngwi.banks.mock-bank.launch-timeout": "15s",
            "ngwi.banks.mock-bank.navigation-timeout": "15s",
            "ngwi.banks.mock-bank.selector-timeout": "5s",
            "ngwi.runtime.evidence.enabled": "true",
            "ngwi.runtime.evidence.alias-key": "${NGWI_EVIDENCE_ALIAS_KEY}",
            "ngwi.runtime.evidence.trusted-selectors": self.trusted_selectors,
            "ngwi.runtime.evidence.sampler": "redis",
            "ngwi.runtime.evidence.redis.host": "127.0.0.1",
            "ngwi.runtime.evidence.redis.port": self.ports["redis"],
            "ngwi.runtime.evidence.redis.command-timeout": "150ms",
            "ngwi.runtime.evidence.redis.namespace": self.project,
            "ngwi.runtime.evidence.delivery": "storage",
            "ngwi.runtime.evidence.storage.directory": self.state / "spool",
            "ngwi.runtime.evidence.storage.endpoint": self.url("snapshot") + "/internal/v1/snapshots",
            "ngwi.runtime.evidence.storage.token": "${SNAPSHOT_API_TOKEN}",
        }
        if self.classified_smoke:
            values.update({
                "ngwi.runtime.evidence.delivery": "kafka",
                "ngwi.runtime.evidence.failure-classification": "true",
                "ngwi.runtime.evidence.kafka.bootstrap-servers": f'127.0.0.1:{self.ports["kafka"]}',
                "ngwi.runtime.evidence.kafka.receipt-group": self.project,
            })
        path = self.state / "ngwi.properties"
        data = "".join(f"{key}={value}\n" for key, value in values.items()).encode()
        if not path.exists() or path.read_bytes() != data:
            atomic(path, data)
        return path

    def up(self, rebuild=False):
        self.prerequisites()
        self.setup(create=True)
        self.certificates()
        print("Starting Redis, PostgreSQL, MinIO and Kafka", flush=True)
        self.infrastructure()
        self.build(rebuild)
        self.dashboard_build()
        policy_inputs = self.prepare_normalization_policies()
        release_inputs = self.prepare_classified_smoke_release()
        self.start("bank", [self.venv / "bin/python", "-m", "uvicorn", "app.main:app", "--host", "127.0.0.1",
                            "--port", self.ports["bank"], "--ssl-certfile", self.cert / "server.crt",
                            "--ssl-keyfile", self.cert / "server.key", "--no-proxy-headers"],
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
        snapshot_env.update(SNAPSHOT_KAFKA_RUN_EVIDENCE=str(self.run_evidence_smoke).lower(),
                            SNAPSHOT_KAFKA_CLASSIFIED_FAILURES=str(self.classified_smoke).lower(),
                            **self.normalization_environment(), **self.classification_environment())
        self.start("snapshot", ["java", "-jar", self.app_jars["snapshot-service"],
                                f'--server.port={self.ports["snapshot"]}'],
                   snapshot_env, [self.app_jars["snapshot-service"], *policy_inputs, *release_inputs])
        config = self.simulator_config()
        self.start("ngwi", ["java", "-jar", self.app_jars["ngwi-simulator"],
                            f"--spring.config.additional-location={config.as_uri()}"],
                   {"NGWI_BANK_USERNAME": "demo_user", "NGWI_BANK_PASSWORD": "demo_password",
                    "NGWI_EVIDENCE_ALIAS_KEY": self.env["NGWI_EVIDENCE_ALIAS_KEY"],
                    "SNAPSHOT_API_TOKEN": self.env["SNAPSHOT_API_TOKEN"],
                    "NGWI_EVIDENCE_RUN_TIMELINE": str(self.run_evidence_smoke).lower(),
                    **self.classification_environment()},
                   [self.app_jars["ngwi-simulator"], config, WORKER / "seccomp.json", *release_inputs])
        self.start("incident", ["java", "-jar", self.app_jars["incident-manager"],
                                f'--server.port={self.ports["incident"]}'],
                   self.incident_environment(), [self.app_jars["incident-manager"], *policy_inputs, *release_inputs])
        self.start("dashboard", [sys.executable, "-B", ROOT / "dashboard/gateway.py"],
                   self.dashboard_environment(), [ROOT / "dashboard/gateway.py", *sorted((ROOT / "dashboard/dist").rglob("*"))])

    def down(self):
        if self.setup():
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
        for name in HOST_SERVICES:
            owned = self.service_locked(name)
            try:
                ready = owned and self.owner(name) == read(self.state / (name + ".launch"))["identity"] and self.ready(name)
            except (OSError, HTTPError):
                ready = False
            print(f"{name}: " + (f"ready at {self.url(name)}" if ready else ("unready" if owned else "stopped")))

    def logs(self, service):
        if service in SERVICES:
            if self.setup():
                output = self.compose("logs", "--no-color", "--tail", "100", service, capture=True)
                for value in self.env.values():
                    output = output.replace(value, "[redacted]")
                print(output)
            return
        for name in ((service,) if service else ("setup", *HOST_SERVICES)):
            path = self.state / (name + ".log")
            if path.exists():
                with path.open("rb") as stream:
                    stream.seek(max(0, path.stat().st_size - 65536))
                    print(f"== {name} ==")
                    output = stream.read().decode(errors="replace")
                    if self.config.exists():
                        settings = read(self.config)
                        for key in (*SECRETS, OPERATOR_TOKEN):
                            output = output.replace(settings[key], "[redacted]")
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
        scripts = json.loads(http(self.url("ngwi") + "/api/v1/scripts"))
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
            return self.compose("exec", "-T", "postgres", "psql", "-XAt", "-U", "ngwi_incident", "-d", "incidents",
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
            return self.compose("exec", "-T", "postgres", "psql", "-XAt", "-U", "ngwi_incident", "-d", "incidents",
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
                return json.loads(http(self.url("ngwi") + "/api/v1/runs", {"bankId": "mock-bank"}, timeout=65),
                                  parse_float=Decimal)
            except HTTPError as error:
                raise RuntimeError(f"NGWI smoke request returned HTTP {error.code}. See {self.state / 'ngwi.log'}") from error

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
    parser.add_argument("command", choices=("up", "down", "restart", "status", "logs", "test"))
    parser.add_argument("service", choices=("setup", *SERVICES, *HOST_SERVICES), nargs="?")
    parser.add_argument("--rebuild", action="store_true")
    args = parser.parse_args()
    if args.service and args.command != "logs" or args.rebuild and args.command != "up":
        parser.error("A service is valid for logs and --rebuild is valid for up")
    os.umask(0o077)
    base = Path(os.environ.get("DEV_STATE_DIR", ROOT / ".local/dev")).resolve()
    local_state = (ROOT / ".local").resolve()
    if (base == ROOT or ROOT in base.parents) and local_state not in base.parents:
        parser.error("DEV_STATE_DIR inside the checkout must be under the ignored .local directory")
    project = os.environ.get("DEV_PROJECT", "ngwi-dev")
    testing = args.command == "test"
    if testing:
        project = "ngwi-test-" + secrets.token_hex(5)
        base = base.parent / project
    stack = Stack(base, project, testing)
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
                stack.logs(args.service)
            elif args.command == "restart":
                stack.down()
                stack.up()
            elif args.command == "up":
                stack.up(args.rebuild)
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
