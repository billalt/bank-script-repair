import copy
import difflib
import json
from pathlib import Path
import subprocess
import sys
import tempfile
from time import monotonic
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from fixtures import LOGIN, candidate
from worker import ROOT, Invalid, apply_patch, check_records, command, digest, expected_snapshot, pinned_workspace


class WorkerTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="c12-unit-")
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        revision = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
        self.original = self.root / "original"
        self.patched = self.root / "patched"
        _, self.patch = candidate(ROOT, self.root / "manifests", revision, "selector", {})
        self.verified = pinned_workspace(ROOT, self.root / "manifests", "bank-script-repair", self.patch, self.original)

    def test_applies_patch_without_changing_pinned_source(self):
        apply_patch(self.original, self.patched, self.verified, self.patch)
        self.assertEqual(self.patch["files"][0]["originalSha256"], digest((self.original / LOGIN).read_bytes()))
        self.assertEqual(self.patch["files"][0]["candidateSha256"], digest((self.patched / LOGIN).read_bytes()))

    def test_rejects_unlisted_and_unauthorized_changes(self):
        def diff(path):
            old = (self.original / path).read_text().splitlines(keepends=True)
            return "".join(difflib.unified_diff(old, [*old, "\n"], fromfile="a/" + path, tofile="b/" + path))

        self.patch["diff"] += diff("pom.xml")
        self.patch["diffSha256"] = digest(self.patch["diff"].encode())
        with self.assertRaisesRegex(Invalid, "PATCH_REJECTED"):
            apply_patch(self.original, self.patched, self.verified, self.patch)
        self.assertEqual((self.original / "pom.xml").read_bytes(), (self.patched / "pom.xml").read_bytes())

    def test_rejects_mismatched_candidate_hash(self):
        self.patch["files"][0]["candidateSha256"] = "0" * 64
        with self.assertRaisesRegex(Invalid, "PATCH_REJECTED"):
            apply_patch(self.original, self.patched, self.verified, self.patch)

    def test_rejects_wrong_original_digest_in_verified_revision(self):
        manifests = self.root / "manifests"
        source = self.patch["source"]
        manifest = (manifests / (source["manifestSha256"] + ".tsv")).read_bytes()
        manifest = manifest.replace(self.patch["files"][0]["originalSha256"].encode(), b"0" * 64)
        source["manifestSha256"] = digest(manifest)
        (manifests / (source["manifestSha256"] + ".tsv")).write_bytes(manifest)
        with self.assertRaisesRegex(Invalid, "SOURCE_UNVERIFIED"):
            pinned_workspace(ROOT, manifests, "bank-script-repair", self.patch, self.root / "wrong-original")

    def test_deadline_and_output_limits_kill_local_child(self):
        with self.assertRaisesRegex(Invalid, "TIMEOUT"):
            command([sys.executable, "-c", "import time; time.sleep(10)"], monotonic() + .2)
        with self.assertRaisesRegex(Invalid, "EXECUTION_FAILED"):
            command([sys.executable, "-c", "print('x'*1000)"], monotonic() + 5, limit=100)

    def test_record_oracle_distinguishes_missing_duplicate_and_incorrect(self):
        expected = expected_snapshot()
        check_records((0, expected), expected)
        for category in ("MISSING_RECORDS", "DUPLICATE_RECORDS", "INCORRECT_RECORDS"):
            candidate_value = copy.deepcopy(expected)
            tx = candidate_value["accounts"][0]["transactions"]
            if category == "MISSING_RECORDS":
                tx.pop()
            elif category == "DUPLICATE_RECORDS":
                tx.append(tx[0])
            else:
                tx[0]["amount"] += 1
            with self.assertRaisesRegex(Invalid, category):
                check_records((0, candidate_value), expected)

    def test_mandatory_report_counts_only_executed_methods_in_expected_class(self):
        from worker import report_cases

        valid = '<testsuite name="b.Unit"><testcase classname="b.Unit" name="exercise(String)[1]"/></testsuite>'
        self.assertEqual({"exercise": 1}, report_cases(valid, "Unit"))
        for bad in (valid.replace("/>", "><skipped/></testcase>"),
                    valid.replace('classname="b.Unit"', 'classname="b.Other"'),
                    '<testsuite name="b.Unit"/>'):
            with self.subTest(report=bad), self.assertRaisesRegex(Invalid, "TESTS_FAILED"):
                report_cases(bad, "Unit")

    def test_reviewed_profile_rejects_altered_companion_or_application_binding(self):
        from worker import checked_profile, SELECTOR_PROFILE, digest
        profile = json.loads(SELECTOR_PROFILE.read_bytes())
        application = "application-only-diff"
        candidate = {"files": [profile["file"]], "diff": application + profile["diff"],
                     "applicationDiffSha256": digest(application.encode()),
                     "validationProfileDigest": digest(SELECTOR_PROFILE.read_bytes())}
        self.assertEqual(profile, checked_profile(candidate, "SELECTOR"))
        for tampered in (dict(candidate, diff=application), dict(candidate, applicationDiffSha256="a" * 64),
                         dict(candidate, files=[]), dict(candidate, validationProfileDigest="b" * 64)):
            with self.assertRaisesRegex(Invalid, "PATCH_REJECTED"):
                checked_profile(tampered, "SELECTOR")

    def test_selector_oracle_matches_the_real_mock_bank_v2_login_form(self):
        from fixtures import LOGIN_EDIT
        layout = (ROOT / "mock-bank/app/validation_layout.py").read_text()
        template = (ROOT / "mock-bank/app/templates/v2/login.html").read_text()
        self.assertIn('REPLACEMENT_FORM = "sign-in-form"', layout)
        self.assertIn('<form id="sign-in-form"', template)
        self.assertIn(", #sign-in-form", LOGIN_EDIT[1])
        self.assertIn('V1Selectors.LOGIN_BUTTON + ", #submit-login"', LOGIN_EDIT[1])
        self.assertIn('V1Selectors.USERNAME + ", #sign-in-username"', LOGIN_EDIT[1])
        self.assertIn('V1Selectors.PASSWORD + ", #sign-in-password"', LOGIN_EDIT[1])
        self.assertNotIn(".nth(", LOGIN_EDIT[1])
        self.assertNotIn('form.locator("button")', LOGIN_EDIT[1])

    def test_selector_validation_profile_changes_v2_without_changing_its_controls(self):
        from jinja2 import Environment, FileSystemLoader

        sys.path.insert(0, str(ROOT / "mock-bank"))
        from app.validation_layout import configure_selector_profile

        environment = Environment(loader=FileSystemLoader(ROOT / "mock-bank/app/templates"))
        configure_selector_profile(environment, "selector")
        for route in ("v1", "v2"):
            markup, _, _ = environment.loader.get_source(environment, f"{route}/login.html")
            self.assertIn('id="sign-in-form"', markup)
            self.assertIn('id="username"', markup)
            self.assertIn('id="password"', markup)
            self.assertIn('id="loginBtn"', markup)
            self.assertNotIn('id="sign-in-username"', markup)
            self.assertNotIn('id="sign-in-password"', markup)
            self.assertNotIn('id="submit-login"', markup)

    def test_suite_integration_server_receives_the_same_selector_profile(self):
        launcher = (ROOT / "infrastructure/validation/bank.py").read_text()
        self.assertIn('variant, str(port), sys.argv[2]', launcher)
        self.assertIn('profile == "integration" and len(sys.argv) > 3', launcher)
        self.assertIn('configure_selector_profile(templates.env, sys.argv[3])', launcher)

    def test_nonroot_validation_image_makes_private_context_code_readable(self):
        dockerfile = (ROOT / "infrastructure/validation/MockBank.Dockerfile").read_text()
        self.assertLess(dockerfile.index("RUN chmod -R a+rX /bank"), dockerfile.index("USER 65534:65534"))
