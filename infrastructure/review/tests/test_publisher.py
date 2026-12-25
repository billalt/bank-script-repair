import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
import uuid
from unittest.mock import patch as mock_patch

HERE = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(HERE), str(HERE.parent / "validation" / "tests")]
from publisher import ApiError, GitHubPulls, LocalPulls, PublishError, ROOT, git, github_token, publish, run
from mock_github import MockGitHub
sys.path.insert(0, str(HERE.parent / "local"))
from dev import publication_configuration
from fixtures import candidate
from worker import STAGES


class PublisherTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory(prefix="c13-unit-")
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.remote = self.root / "remote.git"
        self.base = git(ROOT, "rev-parse", "HEAD").decode().strip()
        git(self.root, "clone", "--bare", "--no-local", "--", str(ROOT), str(self.remote))
        git(self.remote, "update-ref", "refs/heads/main", self.base)
        ids = {key: str(uuid.uuid4()) for key in ("job", "investigation", "incident")}
        _, patch = candidate(ROOT, self.root / "manifests", self.base, "selector", {**ids, "epoch": 1})
        self.claim = {"candidate": patch, "incident": {"id": ids["incident"], "bank": "mock", "version": "v1", "epoch": 1,
                                                      "operation": "LOGIN", "pageRole": "LOGIN_FORM"},
                      "approval": {"decision": "APPROVE", "epoch": 1,
                                   "branch": "repair/" + ids["job"], "publicationState": "RUNNING",
                                   "candidateHash": "a" * 64, "diffSha": patch["diffSha256"],
                                   "sourceCommit": self.base, "reviewer": "engineer",
                                   "decidedAt": "2026-01-01T00:00:00Z", "run": str(uuid.uuid4()),
                                   "report": {"code": "OK", "passed": list(STAGES)}}}
        self.pull_file = self.root / "pulls.json"
        self.ref = "refs/heads/" + self.claim["approval"]["branch"]

    def run_publish(self, verify=lambda: None, adapter=None):
        return publish(self.claim, ROOT, self.root / "manifests", "bank-script-repair",
                       str(self.remote), adapter or LocalPulls(self.pull_file), verify)

    def run_github(self, mock, verify=lambda: None, destination=None):
        with mock.transport():
            return publish(self.claim, ROOT, self.root / "manifests", "bank-script-repair", str(self.remote),
                           GitHubPulls(mock.repository, "test_token_" + "x" * 24), verify,
                           mode="GITHUB", destination=destination or mock.repository)

    def github_claim(self):
        repository = "test-owner/repairs"
        self.claim["approval"].update(publicationMode="GITHUB", publicationRepository=repository)
        return MockGitHub(repository, self.remote, lose_create_response=True)

    def test_verify_outage_defers_without_marking_stale_or_creating_refs(self):
        mock = self.github_claim()

        def outage():
            raise ApiError(503)

        with self.assertRaises(ApiError) as error:
            self.run_github(mock, outage)
        self.assertEqual(503, error.exception.status)
        self.assertEqual([], mock.requests)
        self.assertFalse(git(self.remote, "for-each-ref", "refs/heads/repair", "refs/heads/repair-base"))

    def test_poll_recovers_after_unavailable_api_and_exits_on_bad_credentials(self):
        with mock_patch("publisher.publish_one", side_effect=[
            ApiError(503), None, ApiError(401)
        ]) as work, mock_patch("publisher.sleep") as pause:
            with self.assertRaisesRegex(ApiError, "401"):
                run(None, {})
            self.assertEqual(3, work.call_count)
            self.assertEqual([2, 2], [call.args[0] for call in pause.call_args_list])

    def test_github_creates_pinned_review_base_and_reconciles_lost_response(self):
        mock = self.github_claim()
        main = git(self.remote, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                   "commit-tree", self.base + "^{tree}", "-p", self.base, "-m", "Advance main").decode().strip()
        git(self.remote, "update-ref", "refs/heads/main", main)
        self.assertNotEqual(main, self.base)
        with self.assertRaisesRegex(PublishError, "GITHUB_FAILED") as error:
            self.run_github(mock)
        commit, url = self.run_github(mock)
        self.assertEqual(commit, error.exception.commit)
        self.assertEqual((commit, url), self.run_github(mock))
        self.assertEqual(["GET", "POST", "GET", "GET"], mock.requests)
        pull = next(iter(mock.pulls.values()))
        self.assertEqual("repair-base/" + self.base, pull["base"]["ref"])
        self.assertEqual(self.base, pull["base"]["sha"])
        self.assertEqual(self.base, git(self.remote, "rev-parse", commit + "^").decode().strip())
        self.assertEqual(main, mock.ref("main")["sha"])
        pull["base"]["sha"] = main
        with self.assertRaisesRegex(PublishError, "SOURCE_CONFLICT"):
            self.run_github(mock)
        pull["base"]["sha"] = self.base
        pull["head"]["repo"] = {"full_name": "test-owner/another-repository"}
        with self.assertRaisesRegex(PublishError, "SOURCE_CONFLICT"):
            self.run_github(mock)

    def test_github_rejects_wrong_destination_moved_review_base_or_incompatible_main(self):
        mock = self.github_claim()
        with self.assertRaisesRegex(PublishError, "STALE"):
            self.run_github(mock, destination="another/repo")
        git(self.remote, "update-ref", "refs/heads/repair-base/" + self.base, self.base + "^")
        with self.assertRaisesRegex(PublishError, "SOURCE_CONFLICT"):
            self.run_github(mock)
        git(self.remote, "update-ref", "-d", "refs/heads/repair-base/" + self.base)
        git(self.remote, "update-ref", "refs/heads/main", self.base + "^")
        with self.assertRaisesRegex(PublishError, "SOURCE_CONFLICT"):
            self.run_github(mock)
        self.assertEqual([], mock.requests)
        self.assertEqual(b"", git(self.remote, "for-each-ref", self.ref))

    def test_github_does_not_accept_simulated_approval(self):
        mock = MockGitHub("test-owner/repairs", self.remote)
        with self.assertRaisesRegex(PublishError, "STALE"):
            self.run_github(mock)
        self.assertEqual([], mock.requests)
        self.assertEqual(b"", git(self.remote, "for-each-ref", "refs/heads/repair-base"))

    def test_private_token_file(self):
        path = self.root / "credential"
        path.write_text("test_token_" + "x" * 24 + "\n")
        path.chmod(0o600)
        self.assertTrue(github_token(path).startswith("test_token_"))
        alias = self.root / "alias"
        alias.symlink_to(path)
        with self.assertRaises(ValueError):
            github_token(alias)
        path.chmod(0o644)
        with self.assertRaises(ValueError):
            github_token(path)

    def test_managed_mode_is_explicit_and_isolated_runs_ignore_github_settings(self):
        path = self.root / "credential"
        path.touch(mode=0o600)
        with mock_patch.dict(os.environ, {}, clear=True):
            self.assertEqual(("SIMULATED", "", None), publication_configuration(False))
            os.environ.update(DEV_PUBLICATION_MODE="GITHUB", DEV_GITHUB_REPOSITORY="test-owner/repairs",
                              DEV_GITHUB_TOKEN_FILE=str(path))
            self.assertEqual(("GITHUB", "test-owner/repairs", path.resolve()), publication_configuration(False))
            self.assertEqual(("SIMULATED", "", None), publication_configuration(True))
            os.environ["DEV_GITHUB_REPOSITORY"] = "https://github.com/test-owner/repairs"
            with self.assertRaisesRegex(ValueError, "OWNER/REPO"):
                publication_configuration(False)

    def test_replay_creates_one_exact_commit_and_pull(self):
        commit, url = self.run_publish()
        self.assertEqual((commit, url), self.run_publish())
        self.assertEqual(1, len(json.loads(self.pull_file.read_text())))
        self.assertEqual(self.base, git(self.remote, "rev-parse", commit + "^").decode().strip())
        self.assertEqual(self.base, git(self.remote, "rev-parse", "main").decode().strip())
        self.assertEqual(commit, git(self.remote, "rev-parse", self.ref).decode().strip())

    def test_fake_adapter_preserves_independent_prs(self):
        pulls = LocalPulls(self.pull_file)
        first = pulls.open("repair/one", "a", "m1", "Title", "Body")
        second = pulls.open("repair/two", "b", "m2", "Title", "Body")
        self.assertNotEqual(first, second)
        self.assertEqual(first, pulls.open("repair/one", "a", "m1", "Title", "Body"))
        self.assertEqual(2, len(json.loads(self.pull_file.read_text())))

    def test_stale_approval_never_creates_a_branch(self):
        def expire():
            raise ApiError(409)

        with self.assertRaisesRegex(PublishError, "STALE"):
            self.run_publish(verify=expire)
        self.assertFalse(self.pull_file.exists())
        self.assertEqual(b"", git(self.remote, "for-each-ref", self.ref))

    def test_conflicting_branch_and_moved_main_are_rejected(self):
        git(self.remote, "update-ref", self.ref, self.base)
        with self.assertRaisesRegex(PublishError, "SOURCE_CONFLICT"):
            self.run_publish()
        git(self.remote, "update-ref", "refs/heads/main", self.base + "^")
        with self.assertRaisesRegex(PublishError, "SOURCE_CONFLICT"):
            self.run_publish()
        self.assertEqual(self.base, git(self.remote, "rev-parse", self.ref).decode().strip())

    def test_modified_diff_cannot_use_prior_approval(self):
        self.claim["candidate"]["diff"] += "\n"
        with self.assertRaisesRegex(PublishError, "STALE"):
            self.run_publish()
        self.assertFalse(self.pull_file.exists())
