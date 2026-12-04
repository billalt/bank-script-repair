"""Build and publish a verified, immutable Mock Bank artifact."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import tempfile
from zipfile import BadZipFile, ZipFile


SCRIPT = "local.bankscriptrepair.mockbank.v1.MockBankV1Script"
MAX_MANIFEST = 256 * 1024


def digest(path):
    with path.open("rb") as source:
        sha = hashlib.sha256()
        for block in iter(lambda: source.read(1024 * 1024), b""):
            sha.update(block)
        return sha.hexdigest()


def sync(directory):
    fd = os.open(directory, os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def atomic(path, data):
    fd, name = tempfile.mkstemp(dir=path.parent, prefix=".write-")
    try:
        with os.fdopen(fd, "wb") as out:
            out.write(data)
            out.flush()
            os.fsync(out.fileno())
        os.replace(name, path)
        sync(path.parent)
    finally:
        Path(name).unlink(missing_ok=True)


def jars(bundle):
    if bundle.is_symlink() or not bundle.is_dir():
        raise ValueError("Bundle must be a real directory")
    files = []
    for path in sorted(bundle.rglob("*")):
        relative = path.relative_to(bundle).as_posix()
        if path.is_symlink():
            raise ValueError("Bundle contains a symlink")
        if relative in {"bundle.sha256", "artifact.digest"} and path.is_file():
            continue
        if relative == "lib" and path.is_dir():
            continue
        if len(path.name) > 128 or not path.is_file() or not re.fullmatch(r"(?:lib/)?[A-Za-z0-9][A-Za-z0-9_.-]*\.jar", relative):
            raise ValueError("Invalid bundle inventory")
        if path.name == "bank-script-api.jar" or path.name.startswith("bank-script-api-"):
            raise ValueError("Bundle contains the shared API")
        files.append(path)
    roots = [path for path in files if path.parent == bundle]
    if len(roots) != 1 or roots[0].name != "mock-bank-v1.jar":
        raise ValueError("Bundle must contain the script JAR")
    total = 0
    for path in files:
        size = path.stat().st_size
        total += size
        if size > 256 * 1024**2 or total > 384 * 1024**2:
            raise ValueError("Bundle exceeds worker size limits")
    return roots + [path for path in files if path.parent != bundle]


def manifest(bundle):
    entries = []
    for path in jars(bundle):
        try:
            with ZipFile(path) as jar:
                names = jar.namelist()
                if path.parent == bundle and SCRIPT.replace(".", "/") + ".class" not in names:
                    raise ValueError("Script JAR is missing its entry point")
                if any(re.search(r"(?:^|/)local/bankscriptrepair/bankscript/api/", name) for name in names):
                    raise ValueError("Bundle contains shared API classes")
                if "META-INF/MANIFEST.MF" in names and re.search(
                    rb"(?im)^class-path:", jar.read("META-INF/MANIFEST.MF")
                ):
                    raise ValueError("Bundle declares a manifest Class-Path")
        except BadZipFile as error:
            raise ValueError("Bundle contains an invalid JAR") from error
        entries.append(f"{digest(path)}  {path.relative_to(bundle).as_posix()}\n")
    data = "".join(entries).encode()
    if len(data) > MAX_MANIFEST:
        raise ValueError("Bundle manifest exceeds worker size limits")
    return data


def read_manifest(bundle):
    path = bundle / "bundle.sha256"
    if bundle.is_symlink() or path.is_symlink() or not path.is_file():
        raise ValueError("Bundle manifest must be a regular file")
    with path.open("rb") as source:
        data = source.read(MAX_MANIFEST + 1)
    if len(data) > MAX_MANIFEST:
        raise ValueError("Bundle manifest exceeds worker size limits")
    return data


def verify(bundle):
    expected = manifest(bundle)
    if read_manifest(bundle) != expected:
        raise ValueError("Bundle manifest does not match its JARs")
    value = hashlib.sha256(expected).hexdigest()
    reported = bundle / "artifact.digest"
    if reported.exists() and reported.read_text().strip() != value:
        raise ValueError("Artifact digest does not match the manifest")
    return value


def prepare(bundle):
    data = manifest(bundle)
    atomic(bundle / "bundle.sha256", data)
    value = hashlib.sha256(data).hexdigest()
    atomic(bundle / "artifact.digest", value.encode() + b"\n")
    return value


def revision_path(root, value):
    return root / "mock-bank/v1" / value


def publish(bundle, root, catalog, expected=None):
    value = hashlib.sha256(read_manifest(bundle)).hexdigest()
    if expected is not None and value != expected:
        raise ValueError("Published revision does not match its expected digest")
    revision = revision_path(root, value)
    revisions = revision.parent
    revisions.mkdir(parents=True, exist_ok=True)
    catalog.parent.mkdir(parents=True, exist_ok=True)
    with catalog.with_name(catalog.name + ".lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if not os.path.lexists(revision):
            jars(bundle)  # Bound staging I/O before copying any bundle bytes.
            with tempfile.TemporaryDirectory(dir=revisions, prefix=".publish-") as tmp:
                staged = Path(tmp) / "bundle"
                shutil.copytree(bundle, staged, symlinks=True)
                if verify(staged) != value:
                    raise ValueError("Published copy failed verification")
                (staged / "artifact.digest").unlink(missing_ok=True)
                for path in staged.rglob("*"):
                    if not path.is_file():
                        continue
                    path.chmod(0o444)
                    with path.open("rb") as source:
                        os.fsync(source.fileno())
                for directory in (staged / "lib", staged):
                    if directory.exists():
                        directory.chmod(0o755)
                        sync(directory)
                os.rename(staged, revision)
                sync(revisions)
        elif verify(revision) != value or (bundle != revision and verify(bundle) != value) or any(
            directory.exists() and directory.stat().st_mode & 0o005 != 0o005
            for directory in (revision, revision / "lib")
        ):
            raise ValueError("Existing revision failed verification")
        document = json.loads(catalog.read_text()) if catalog.exists() else {"banks": []}
        banks = document["banks"]
        bank = next((entry for entry in banks if entry["bankId"] == "mock-bank"), None)
        if bank is None:
            bank = {"bankId": "mock-bank", "defaultVersion": "v1", "scripts": []}
            banks.append(bank)
        scripts = bank["scripts"]
        record = {
            "scriptVersion": "v1",
            "implementationClass": SCRIPT,
            "artifactRevision": value,
            "bundleLocation": f"mock-bank/v1/{value}",
            "artifactDigest": value,
        }
        old = next((entry for entry in scripts if entry["scriptVersion"] == "v1"), None)
        if old != record:
            if old is None:
                scripts.append(record)
            else:
                scripts[scripts.index(old)] = record
            atomic(catalog, (json.dumps(document, indent=2) + "\n").encode())
        return revision


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("command", choices=["prepare", "verify", "publish"])
    parser.add_argument("bundle", type=Path)
    parser.add_argument("root", type=Path, nargs="?")
    parser.add_argument("catalog", type=Path, nargs="?")
    args = parser.parse_args()
    if args.command == "publish":
        if args.root is None or args.catalog is None:
            parser.error("publish requires an artifact root and catalog")
        print(publish(args.bundle, args.root, args.catalog))
    else:
        print((prepare if args.command == "prepare" else verify)(args.bundle))
