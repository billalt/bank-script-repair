"""Build and publish a verified, immutable Mock Bank artifact."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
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


def publish(bundle, root, catalog, expected=None, select_catalog=True):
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
        if not select_catalog:
            return revision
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


def provision_release(bundle, destination, declared_digest, steps, source=None, repository=None, retain_source=False):
    """Install release metadata supplied by a trusted builder for the exact verified JAR set."""
    value = verify(bundle)
    if value != declared_digest:
        raise ValueError("Release metadata does not match the bundle")
    step_rows = []
    seen = set()
    for step in steps:
        operation, reason, name, category = (step[k] for k in ("operation", "reason", "id", "category"))
        approved = {
            ("SELECTOR_MISMATCH", "LAYOUT_CANDIDATE"),
            ("AUTHENTICATION_FAILED", "AUTHENTICATION"),
            ("BROWSER_START_FAILED", "INFRASTRUCTURE"), ("CLEANUP_FAILED", "INFRASTRUCTURE"),
        }
        if (operation not in {"LOGIN", "GET_ACCOUNTS", "GET_TRANSACTIONS", "START_BROWSER", "CLEANUP"}
                or (reason, category) not in approved or not re.fullmatch(r"[a-z][a-z0-9.-]{0,63}", name)
                or name in seen or len(seen) >= 64):
            raise ValueError("Invalid or duplicate reviewed failure step")
        seen.add(name)
        step_rows.append("\t".join(("step", value, operation, reason, name, category)))
    manifest = None
    source_row = None
    blobs = {}
    if source is not None:
        repo_id, commit = source["repository"], source["commit"]
        if (repository is None or not re.fullmatch(r"[a-z][a-z0-9._-]{0,63}", repo_id)
                or not re.fullmatch(r"(?:[a-f0-9]{40}|[a-f0-9]{64})", commit)):
            raise ValueError("Invalid source revision")
        def git_read(*arguments):
            try:
                env = dict(os.environ, GIT_NO_LAZY_FETCH="1", GIT_TERMINAL_PROMPT="0")
                return subprocess.run(["git", "--no-replace-objects", "-C", str(repository), *arguments],
                                      capture_output=True, check=True, timeout=10, env=env).stdout
            except (OSError, subprocess.SubprocessError) as error:
                raise ValueError("Cannot verify release source against local Git objects") from error
        if git_read("cat-file", "-t", commit).strip() != b"commit":
            raise ValueError("Source revision must identify a commit")
        files = source["files"]
        if not 1 <= len(files) <= 8:
            raise ValueError("Invalid source inventory size")
        rows = ["\t".join(("source-v1", value, repo_id, commit))]
        paths = set()
        total = 0
        for entry in files:
            path, sha, size = entry["path"], entry["sha256"], entry["bytes"]
            if (not re.fullmatch(r"(?:[A-Za-z0-9_][-A-Za-z0-9_.]{0,63}/){0,20}[A-Za-z0-9_][-A-Za-z0-9_]{0,63}\.java", path)
                    or not re.fullmatch(r"[a-f0-9]{64}", sha) or type(size) is not int or not 0 < size <= 256*1024
                    or path in paths):
                raise ValueError("Invalid source inventory entry")
            total += size
            paths.add(path)
            ref = f"{commit}:{path}"
            tree = git_read("ls-tree", commit, "--", path)
            if not re.fullmatch(rb"100(?:644|755) blob [a-f0-9]{40,64}\t" + re.escape(path.encode()) + rb"\n", tree):
                raise ValueError("Source path must identify a regular committed file")
            if total > 256*1024 or int(git_read("cat-file", "-s", ref)) != size:
                raise ValueError("Source inventory exceeds its verified bounds")
            blob = git_read("cat-file", "blob", ref)
            if len(blob) != size or hashlib.sha256(blob).hexdigest() != sha:
                raise ValueError("Source blob does not match the release attestation")
            if retain_source:
                blobs[sha] = blob
            rows.append("\t".join((path, sha, str(size))))
        manifest = ("\n".join(rows) + "\n").encode("ascii")
        if len(manifest) > 8192:
            raise ValueError("Source manifest exceeds its limit")
        manifest_hash = hashlib.sha256(manifest).hexdigest()
        source_row = "\t".join(("source", value, repo_id, commit, manifest_hash))

    destination.mkdir(mode=0o700, parents=True, exist_ok=True)
    if destination.is_symlink() or destination.stat().st_uid != os.getuid() or destination.stat().st_mode & 0o022:
        raise ValueError("Release directory must be controlled by the publisher")
    catalog = destination / "release.tsv"
    with (destination / ".release.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if catalog.is_symlink() or (catalog.exists() and catalog.stat().st_size > 16*1024**2):
            raise ValueError("Release catalog exceeds its limit")
        existing = catalog.read_text().splitlines() if catalog.exists() else []
        entries = sorted(step_rows + ([source_row] if source_row else []))
        prior = [line for line in existing if line.split("\t")[1:2] == [value]]
        if prior and sorted(prior) != entries:
            raise ValueError("Published release metadata is immutable")
        if blobs:
            directory = destination / "blobs"
            directory.mkdir(mode=0o700, exist_ok=True)
            if directory.is_symlink() or directory.stat().st_uid != os.getuid() or directory.stat().st_mode & 0o022:
                raise ValueError("Source blob directory must be controlled by the publisher")
            for sha, blob in blobs.items():
                path = directory / f"{sha}.java"
                if path.is_symlink():
                    raise ValueError("Invalid source blob")
                if not path.exists():
                    atomic(path, blob)
                elif not path.is_file() or path.stat().st_size != len(blob) or path.read_bytes() != blob:
                    raise ValueError("Published source blob does not match")
        if manifest is not None:
            path = destination / f"{manifest_hash}.tsv"
            if not path.exists():
                atomic(path, manifest)
            elif path.is_symlink() or path.read_bytes() != manifest:
                raise ValueError("Published source manifest does not match")
        if not prior:
            data = ("\n".join(existing + entries) + "\n").encode("ascii")
            if len(data) > 16*1024**2:
                raise ValueError("Release catalog exceeds its limit")
            atomic(catalog, data)
    return catalog


def existing_release_source(bundle, destination, declared_digest, steps):
    """Return the verified immutable source attestation already published for this artifact.

    A rebuild can change the checkout commit while leaving the exact bank artifact
    unchanged. In that case the original attestation remains authoritative and must
    be reused, rather than rebound to the newer commit.
    """
    value = verify(bundle)
    if value != declared_digest:
        raise ValueError("Release metadata does not match the bundle")
    destination = Path(destination)
    if destination.is_symlink():
        raise ValueError("Release directory must be controlled by the publisher")
    catalog = destination / "release.tsv"
    if not os.path.lexists(catalog):
        return None
    if catalog.is_symlink() or not catalog.is_file() or catalog.stat().st_size > 16 * 1024**2:
        raise ValueError("Release catalog exceeds its limit")
    try:
        rows = catalog.read_text(encoding="ascii").splitlines()
    except (OSError, UnicodeError) as error:
        raise ValueError("Published release metadata is invalid") from error
    prior = [row for row in rows if len(row.split("\t")) > 1 and row.split("\t")[1] == value]
    if not prior:
        return None
    source_rows = [row.split("\t") for row in prior if row.startswith("source\t")]
    if len(source_rows) != 1:
        raise ValueError("Published release source attestation is incomplete")
    source_row = source_rows[0]
    if len(source_row) != 5 or source_row[0] != "source":
        raise ValueError("Published release source attestation is invalid")
    expected_steps = sorted("\t".join(("step", value, *(step[key] for key in
                                ("operation", "reason", "id", "category")))) for step in steps)
    prior_steps = sorted(row for row in prior if row.startswith("step\t"))
    if prior_steps != expected_steps or len(prior) != len(expected_steps) + 1:
        raise ValueError("Published release metadata is immutable")
    manifest_hash = source_row[4]
    if not re.fullmatch(r"[a-f0-9]{64}", manifest_hash):
        raise ValueError("Published source manifest reference is invalid")
    manifest_path = destination / f"{manifest_hash}.tsv"
    if manifest_path.is_symlink() or not manifest_path.is_file() or manifest_path.stat().st_size > 8192:
        raise ValueError("Published source manifest is missing or invalid")
    manifest = manifest_path.read_bytes()
    if hashlib.sha256(manifest).hexdigest() != manifest_hash:
        raise ValueError("Published source manifest hash does not match")
    try:
        manifest_rows = [line.split("\t") for line in manifest.decode("ascii").splitlines()]
    except UnicodeError as error:
        raise ValueError("Published source manifest is invalid") from error
    header = ["source-v1", value, source_row[2], source_row[3]]
    if not manifest_rows or manifest_rows[0] != header:
        raise ValueError("Published source manifest does not match its attestation")
    files = []
    for row in manifest_rows[1:]:
        if len(row) != 3:
            raise ValueError("Published source manifest is invalid")
        path, sha, size = row
        if not size.isdecimal():
            raise ValueError("Published source manifest is invalid")
        files.append({"path": path, "sha256": sha, "bytes": int(size)})
    return {"repository": source_row[2], "commit": source_row[3], "files": files}


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("command", choices=["prepare", "verify", "publish", "attest"])
    parser.add_argument("bundle", type=Path)
    parser.add_argument("root", type=Path, nargs="?")
    parser.add_argument("catalog", type=Path, nargs="?")
    parser.add_argument("--repository", type=Path)
    parser.add_argument("--retain-source-blobs", action="store_true")
    args = parser.parse_args()
    if args.command == "publish":
        if args.root is None or args.catalog is None:
            parser.error("publish requires an artifact root and catalog")
        print(publish(args.bundle, args.root, args.catalog))
    elif args.command == "attest":
        if args.root is None or args.catalog is None or args.repository is None:
            parser.error("attest requires a release directory, trusted build metadata, and --repository")
        if args.catalog.stat().st_size > 16384:
            parser.error("build metadata exceeds its limit")
        metadata = json.loads(args.catalog.read_text())
        print(provision_release(args.bundle, args.root, metadata["bundleDigest"], metadata["steps"],
                                metadata["source"], args.repository, args.retain_source_blobs))
    else:
        print((prepare if args.command == "prepare" else verify)(args.bundle))
