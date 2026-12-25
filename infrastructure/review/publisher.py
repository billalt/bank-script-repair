"""Publish a reviewed, immutable candidate as a single Git commit and pull request."""

import argparse
import base64
from datetime import datetime
import fcntl
import http.client
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import tempfile
from time import sleep
from urllib.parse import urlencode
import uuid

from review import ApiError, Client

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "validation"))
import accounts_validation
import transactions_validation
from worker import DIGEST, ROOT, Invalid, apply_patch, checked_profile, digest, pinned_workspace


class PublishError(Exception):
    def __init__(self, reason, commit=None):
        super().__init__(reason)
        self.commit = commit


def git(path, *args, data=None, env=None):
    # The publisher only needs the operator's explicit data and a Git binary.
    shell_env = {"PATH": os.environ["PATH"], "GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_NOSYSTEM": "1",
                 "GIT_TERMINAL_PROMPT": "0", "GIT_NO_REPLACE_OBJECTS": "1", **(env or {})}
    try:
        result = subprocess.run(["git", "-C", str(path), *args], input=data,
                                capture_output=True, timeout=20, env=shell_env)
    except (OSError, subprocess.TimeoutExpired) as error:
        raise PublishError("GIT_FAILED") from error
    if result.returncode:
        raise PublishError("GIT_FAILED")
    return result.stdout


class LocalPulls:
    """File-backed fake GitHub adapter for a disposable local Git remote."""

    def __init__(self, store):
        self.store = store

    def open(self, branch, commit, marker, title, body):
        lock = self.store.with_name(self.store.name + ".lock")
        with lock.open("a", encoding="utf-8") as handle:
            fcntl.flock(handle, fcntl.LOCK_EX)
            pulls = json.loads(self.store.read_text()) if self.store.exists() else {}
            prior = pulls.get(branch)
            if prior:
                if prior["commit"] != commit or prior["marker"] != marker:
                    raise PublishError("SOURCE_CONFLICT")
                return prior["url"]
            url = f"https://example.invalid/local/repairs/pull/{len(pulls) + 1}"
            pulls[branch] = {"commit": commit, "marker": marker, "title": title, "body": body, "url": url}
            with tempfile.NamedTemporaryFile(mode="w", dir=self.store.parent, delete=False) as temporary:
                path = Path(temporary.name)
                try:
                    json.dump(pulls, temporary)
                    temporary.flush()
                    os.fsync(temporary.fileno())
                    os.replace(path, self.store)
                finally:
                    path.unlink(missing_ok=True)
            return url


class GitHubPulls:
    def __init__(self, repo, token):
        self.repo = repo
        self.token = token

    def request(self, method, suffix="", data=None):
        connection = http.client.HTTPSConnection("api.github.com", timeout=15)
        try:
            connection.request(method, f"/repos/{self.repo}/pulls" + suffix,
                               body=None if data is None else json.dumps(data),
                               headers={"Authorization": "Bearer " + self.token,
                                        "User-Agent": "bank-script-repair-c13",
                                        "Accept": "application/vnd.github+json", "Content-Type": "application/json",
                                        "X-GitHub-Api-Version": "2022-11-28"})
            response = connection.getresponse()
            raw = response.read(262145)
            if len(raw) > 262144 or response.status not in (200, 201):
                raise PublishError("GITHUB_FAILED")
            return json.loads(raw)
        except (OSError, http.client.HTTPException, ValueError) as error:
            raise PublishError("GITHUB_FAILED") from error
        finally:
            connection.close()

    def open(self, branch, commit, marker, title, body, *, base, revision):
        if base != "repair-base/" + revision:
            raise PublishError("SOURCE_CONFLICT")
        query = urlencode({"state": "all", "head": self.repo.split("/")[0] + ":" + branch})
        existing = self.request("GET", "?" + query)
        if not isinstance(existing, list):
            raise PublishError("GITHUB_FAILED")
        if existing:
            if len(existing) != 1:
                raise PublishError("SOURCE_CONFLICT")
            pull = existing[0]
        else:
            # A lost POST response is reconciled using the same head and marker on the next attempt.
            pull = self.request("POST", data={"title": title, "head": branch, "base": base, "body": body,
                                              "maintainer_can_modify": False})
        try:
            url = pull["html_url"]
            if (pull["head"]["sha"] != commit or pull["head"]["ref"] != branch
                    or pull["base"]["ref"] != base or pull["base"]["sha"] != revision
                    or any(pull[side]["repo"]["full_name"].casefold() != self.repo.casefold()
                           for side in ("head", "base"))
                    or marker not in (pull["body"] or "").splitlines()
                    or not re.fullmatch(r"https://github\.com/" + re.escape(self.repo) + r"/pull/[1-9][0-9]{0,11}",
                                        url, re.IGNORECASE)):
                raise PublishError("SOURCE_CONFLICT")
            return url
        except (AttributeError, KeyError, TypeError) as error:
            raise PublishError("GITHUB_FAILED") from error


def one_ref(path, remote, ref, env):
    text = git(path, "ls-remote", "--refs", remote, ref, env=env).decode().strip()
    if not text:
        return None
    sha, name = text.split("\t")
    if name != ref or not re.fullmatch(r"[a-f0-9]{40}|[a-f0-9]{64}", sha):
        raise PublishError("GIT_FAILED")
    return sha


def create_ref(checkout, remote, ref, commit, env):
    prior = one_ref(checkout, remote, ref, env)
    if prior == commit:
        return
    if prior is not None:
        raise PublishError("SOURCE_CONFLICT")
    try:
        git(checkout, "push", f"--force-with-lease={ref}:", remote, f"{commit}:{ref}", env=env)
    except PublishError:
        observed = one_ref(checkout, remote, ref, env)
        if observed != commit:
            raise PublishError("SOURCE_CONFLICT" if observed else "GIT_FAILED") from None


def approved(claim):
    candidate, approval = claim["candidate"], claim["approval"]
    job = str(uuid.UUID(candidate["job"]))
    required = {"SOURCE", "PATCH", "ORIGINAL", "COMPILE", "TESTS", "TARGET", "PRESERVATION", "AUTHENTICATION", "FAILURE"}
    if (approval["decision"] != "APPROVE" or approval["publicationState"] != "RUNNING"
            or approval["branch"] != "repair/" + job
            or approval["sourceCommit"] != candidate["source"]["commit"]
            or approval["epoch"] != candidate["epoch"] or claim["incident"]["epoch"] != candidate["epoch"]
            or claim["incident"]["id"] != candidate["incident"] or not DIGEST.fullmatch(approval["candidateHash"])
            or approval["diffSha"] != candidate["diffSha256"]
            or candidate["diffSha256"] != digest(candidate["diff"].encode())
            or approval["report"]["code"] != "OK" or set(approval["report"]["passed"]) != required):
        raise PublishError("STALE")
    return job, approval["branch"]


def pr_description(claim, commit, marker):
    c, a, i = claim["candidate"], claim["approval"], claim["incident"]
    # Data from repair findings remains inert Markdown in the outgoing description.
    summary = re.sub(r"[<>@`]", "", c["summary"]).replace("\n", " ").replace("\r", " ")
    paths = "\n".join("- " + file["path"] for file in c["files"])
    stages = ", ".join(a["report"]["passed"])
    return f"""{marker}
## Incident

{i['id']} · {i['bank']} {i['version']} · {i['operation']} / {i['pageRole']} · activation {i['epoch']}

## Proposed changes

    {summary}

{paths}

## Validation

C12 run {a['run']} passed {stages}.

## Candidate

Repair {c['job']} · investigation {c['investigation']}
Source {c['source']['commit']} · candidate commit {commit}
Patch SHA-256 {c['diffSha256']}
Reviewed by {a['reviewer']}.
"""


def publish(claim, repo, manifests, repository, remote, pulls, verify, network_env=None,
            mode="SIMULATED", destination=None):
    job, branch = approved(claim)
    candidate = claim["candidate"]
    approval = claim["approval"]
    if (approval.get("publicationMode", "SIMULATED") != mode or approval.get("publicationRepository") != destination
            or mode not in ("SIMULATED", "GITHUB")):
        raise PublishError("STALE")
    revision = candidate["source"]["commit"]
    base = f"repair-base/{revision}" if mode == "GITHUB" else "main"
    base_ref = "refs/heads/" + base
    branch_ref = "refs/heads/" + branch
    try:
        with tempfile.TemporaryDirectory(prefix="c13-") as directory:
            root = Path(directory)
            if accounts_validation.profile_matches(candidate):
                accounts_validation.checked_profile(candidate)
                source_manifests = manifests / "accounts"
            elif transactions_validation.profile_matches(candidate):
                transactions_validation.checked_profile(candidate)
                source_manifests = manifests / "transactions"
            else:
                checked_profile(candidate)
                source_manifests = manifests
            verified = pinned_workspace(repo, source_manifests, repository, candidate, root / "base")
            apply_patch(root / "base", root / "patched", verified, candidate)
            git(root, "clone", "--no-local", "--no-checkout", "--", str(repo), "checkout")
            checkout = root / "checkout"
            if mode == "GITHUB":
                # Validate against the destination history before creating any review refs.
                git(checkout, "fetch", "--no-tags", "--", remote, "refs/heads/main", env=network_env)
                try:
                    git(checkout, "merge-base", "--is-ancestor", revision, "FETCH_HEAD")
                except PublishError:
                    raise PublishError("SOURCE_CONFLICT") from None
            git(checkout, "checkout", "--detach", revision)
            git(checkout, "apply", "--index", "-", data=candidate["diff"].encode())
            names = set(git(checkout, "diff", "--cached", "--name-only", "-z").decode().strip("\0").split("\0"))
            if names != {file["path"] for file in candidate["files"]} or any(
                    digest((checkout / file["path"]).read_bytes()) != file["candidateSha256"]
                    for file in candidate["files"]):
                raise PublishError("PATCH_INVALID")
            tree = git(checkout, "write-tree").decode().strip()
            timestamp = f"{int(datetime.fromisoformat(approval['decidedAt']).timestamp())} +0000"
            identity = {"GIT_AUTHOR_NAME": "Bank Script Repair", "GIT_COMMITTER_NAME": "Bank Script Repair",
                        "GIT_AUTHOR_EMAIL": "repair@example.invalid", "GIT_COMMITTER_EMAIL": "repair@example.invalid",
                        "GIT_AUTHOR_DATE": timestamp, "GIT_COMMITTER_DATE": timestamp}
            commit = git(checkout, "commit-tree", tree, "-p", revision, "-m", "Repair bank script for " + job,
                         env=identity).decode().strip()
            prior = one_ref(checkout, remote, branch_ref, network_env)
            if prior is not None and prior != commit:
                raise PublishError("SOURCE_CONFLICT")
            verify()
            if mode == "GITHUB":
                create_ref(checkout, remote, base_ref, revision, network_env)
            if one_ref(checkout, remote, base_ref, network_env) != revision:
                raise PublishError("SOURCE_CONFLICT")
            verify()
            create_ref(checkout, remote, branch_ref, commit, network_env)
            try:
                if (one_ref(checkout, remote, base_ref, network_env) != revision
                        or one_ref(checkout, remote, branch_ref, network_env) != commit):
                    raise PublishError("SOURCE_CONFLICT")
                verify()
                marker = f"<!-- c13-candidate:{job}/{approval['candidateHash']} -->"
                target = {"base": base, "revision": revision} if mode == "GITHUB" else {}
                url = pulls.open(branch, commit, marker, f"Bank script repair {job}",
                                 pr_description(claim, commit, marker), **target)
                return commit, url
            except PublishError as error:
                raise PublishError(str(error), commit) from error
            except ApiError as error:
                if error.status == 409:
                    raise PublishError("STALE", commit) from error
                raise
    except (Invalid, OSError, ValueError) as error:
        raise PublishError("PATCH_INVALID") from error
    except ApiError as error:
        if error.status == 409:
            raise PublishError("STALE") from error
        raise


def publish_one(api, config):
    query = {"mode": config.get("mode", "SIMULATED")}
    if config.get("destination"):
        query["repository"] = config["destination"]
    claim = api.call("publisher/claim?" + urlencode(query), method="POST")
    if claim is None:
        return None
    if not os.environ.get("C19_ENDPOINT"):
        return publish_claim(api, config, claim)
    from repair_worker import telemetry
    job = claim["candidate"]["job"]
    with telemetry.span("publisher.run", link=telemetry.anchor("candidate", job), entity=job) as event:
        result = publish_claim(api, config, claim)
        event.outcome = "ok" if result["publicationState"] == "PUBLISHED" else "failed"
        return result


def publish_claim(api, config, claim):
    job = str(uuid.UUID(claim["candidate"]["job"]))
    path = f"publisher/{job}/"
    lease = {"key": claim["key"]}
    try:
        commit, url = publish(claim, **config,
                              verify=lambda: api.call(path + "verify", method="POST", data=lease))
        result = {"commit": commit, "prUrl": url, "error": None}
    except PublishError as error:
        result = {"commit": error.commit, "prUrl": None, "error": str(error)}
    return api.call(path + "finish", method="POST", data={**lease, **result})


def github_token(path):
    try:
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        with os.fdopen(fd, "rb") as stream:
            info = os.fstat(stream.fileno())
            if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077:
                raise ValueError
            token = stream.read(258).decode("ascii").removesuffix("\n")
            if not re.fullmatch(r"[A-Za-z0-9_]{20,256}", token):
                raise ValueError
            return token
    except (OSError, ValueError) as error:
        raise ValueError("Use a private, owner-only GitHub token file with one token") from error


def run(api, config, *, once=False):
    deferred = False
    while True:
        try:
            result = publish_one(api, config)
        except ApiError as error:
            if once or not (error.retryable or error.status == 409):
                raise
            if not deferred:
                print(f"Publication polling deferred (API status {error.status})", flush=True)
            deferred = True
            sleep(2)
            continue
        deferred = False
        if result is not None:
            print(json.dumps({key: result[key] for key in ("publicationState", "branch", "commit", "prUrl", "error")}),
                  flush=True)
        if once:
            return
        if result is None:
            sleep(2)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=ROOT)
    parser.add_argument("--manifests", type=Path, required=True)
    parser.add_argument("--repository", default="bank-script-repair")
    parser.add_argument("--port", type=int, default=8083)
    parser.add_argument("--once", action="store_true")
    parser.add_argument("--publication-mode", choices=("SIMULATED", "GITHUB"), default="SIMULATED")
    parser.add_argument("--local-remote", type=Path)
    parser.add_argument("--github-repository", metavar="OWNER/REPO")
    parser.add_argument("--github-token-file", type=Path)
    parser.add_argument("--fake-pr-store", type=Path)
    args = parser.parse_args()
    api = Client(args.port, os.environ["INCIDENT_REVIEW_PUBLISHER_TOKEN"])
    if args.publication_mode == "GITHUB":
        if (args.fake_pr_store or args.local_remote or not args.github_token_file
                or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9-]*/[A-Za-z0-9_.-]+", args.github_repository or "")
                or args.github_repository.endswith(("/.", "/..", ".git"))):
            parser.error("Configure one explicit GitHub repository")
        try:
            token = github_token(args.github_token_file)
        except ValueError as error:
            parser.error(str(error))
        remote = f"https://github.com/{args.github_repository}.git"
        pulls = GitHubPulls(args.github_repository, token)
        value = base64.b64encode(("x-access-token:" + token).encode()).decode()
        net = {"GIT_CONFIG_COUNT": "2", "GIT_CONFIG_KEY_0": "http.https://github.com/.extraheader",
               "GIT_CONFIG_VALUE_0": "Authorization: Basic " + value,
               "GIT_CONFIG_KEY_1": "http.followRedirects", "GIT_CONFIG_VALUE_1": "false"}
    else:
        if not args.fake_pr_store or not args.local_remote or args.github_repository or args.github_token_file:
            parser.error("SIMULATED mode requires --local-remote and --fake-pr-store")
        remote = str(args.local_remote.resolve(strict=True))
        if git(Path(remote), "rev-parse", "--is-bare-repository").strip() != b"true":
            parser.error("Local mode requires a bare Git remote")
        pulls, net = LocalPulls(args.fake_pr_store), None
    config = {"repo": args.repo.resolve(strict=True), "manifests": args.manifests.resolve(strict=True),
              "repository": args.repository, "remote": remote, "pulls": pulls, "network_env": net,
              "mode": args.publication_mode, "destination": args.github_repository}
    run(api, config, once=args.once)


if __name__ == "__main__":
    main()
