import json
from pathlib import Path
import sys
import tempfile
import unittest
import uuid

HERE = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(HERE), str(HERE.parent / "validation" / "tests")]
from publisher import ApiError, LocalPulls, PublishError, ROOT, git, publish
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
