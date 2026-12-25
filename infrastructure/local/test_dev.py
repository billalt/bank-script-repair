"""Focused tests for local automation that need neither Docker nor Maven."""
from contextlib import redirect_stdout
import hashlib
import io
import json
from pathlib import Path
import socket
import tempfile
import tarfile
import unittest
from zipfile import ZipFile
from unittest.mock import Mock, patch

import dev

import artifact
from artifact import SCRIPT, prepare, publish, verify
from dev import Stack


class ArtifactTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.bundle = self.root / "bundle"
        self.bundle.mkdir()
        (self.bundle / "lib").mkdir()
        self.catalog = self.root / "catalog.json"
        self.catalog.write_text(json.dumps({"banks": [{"bankId": "other", "scripts": [{"scriptVersion": "v9"}]}]}))
        self.script = self.bundle / "mock-bank-v1.jar"
        self.write_script("first")

    def write_script(self, contents):
        with ZipFile(self.script, "w") as jar:
            jar.writestr(SCRIPT.replace(".", "/") + ".class", contents)

    def test_publish_is_idempotent_and_preserves_revisions_and_other_banks(self):
        first = prepare(self.bundle)
        path = publish(self.bundle, self.root / "artifacts", self.catalog)
        catalog = self.catalog.stat().st_ino
        self.assertEqual(path, publish(self.bundle, self.root / "artifacts", self.catalog))
        self.assertEqual(catalog, self.catalog.stat().st_ino)
        self.write_script("second")
        second = prepare(self.bundle)
        self.assertNotEqual(first, second)
        self.assertNotEqual(path, publish(self.bundle, self.root / "artifacts", self.catalog))
        self.assertEqual(first, verify(path))
        self.assertTrue(path.stat().st_mode & 0o005)
        self.assertEqual("other", json.loads(self.catalog.read_text())["banks"][0]["bankId"])

    def test_release_uses_verified_git_blobs_and_refuses_rebinding(self):
        value = prepare(self.bundle)
        code = b"class Example {}\n"
        sha = hashlib.sha256(code).hexdigest()
        steps = [{"operation": "GET_TRANSACTIONS", "reason": "SELECTOR_MISMATCH",
                  "id": "transactions.rows", "category": "LAYOUT_CANDIDATE"}]
        source = {"repository": "bank-source", "commit": "a"*40,
                  "files": [{"path": "java/Example.java", "sha256": sha, "bytes": len(code)}]}
        destination = self.root / "releases"
        def git_result(args, **kwargs):
            outputs = {"-t": b"commit\n", "-s": str(len(code)).encode(), "blob": code,
                       "ls-tree": b"100644 blob "+b"b"*40+b"\tjava/Example.java\n"}
            return Mock(stdout=outputs[args[5] if args[4]=="cat-file" else args[4]])

        with patch.object(artifact.subprocess, "run", side_effect=git_result):
            self.assertIsNone(artifact.existing_release_source(self.bundle, destination, value, steps))
            catalog = artifact.provision_release(self.bundle, destination, value, steps, source, self.root)
            before = catalog.read_bytes()
            reused = artifact.existing_release_source(self.bundle, destination, value, steps)
            self.assertEqual(source, reused)
            self.assertEqual(catalog, artifact.provision_release(
                self.bundle, destination, value, steps, reused, self.root, retain_source=True))
            self.assertEqual(before, catalog.read_bytes())
            self.assertIn(("source\t" + value + "\tbank-source\t" + "a"*40).encode(), before)
            self.assertEqual(catalog, artifact.provision_release(self.bundle, destination, value, steps, source, self.root))
            self.assertEqual(catalog, artifact.provision_release(
                self.bundle, destination, value, steps, source, self.root, retain_source=True))
            blob = destination / "blobs" / f"{sha}.java"
            self.assertEqual(code, blob.read_bytes())
            self.assertEqual(0o600, blob.stat().st_mode & 0o777)
            with self.assertRaisesRegex(ValueError, "immutable"):
                artifact.provision_release(self.bundle, destination, value, [], source, self.root)
            self.assertEqual(before, catalog.read_bytes())
            with self.assertRaisesRegex(ValueError, "does not match the bundle"):
                artifact.provision_release(self.bundle, destination, "d"*64, steps, source, self.root)
            wrong_source = dict(source, files=[dict(source["files"][0], sha256="c"*64)])
            with self.assertRaisesRegex(ValueError, "Source blob does not match"):
                artifact.provision_release(self.bundle, destination, value, steps, wrong_source, self.root)

    def test_cached_revision_is_verified_once_and_must_match_expected_digest(self):
        value = prepare(self.bundle)
        revision = publish(self.bundle, self.root / "artifacts", self.catalog)
        with patch.object(artifact, "verify", wraps=verify) as verify_once:
            self.assertEqual(revision, publish(revision, self.root / "artifacts", self.catalog, expected=value))
            verify_once.assert_called_once_with(revision)
        with self.assertRaisesRegex(ValueError, "expected digest"):
            publish(revision, self.root / "artifacts", self.catalog, expected="0" * 64)

    def test_candidate_publish_can_preserve_catalog_selection(self):
        first = prepare(self.bundle)
        active = publish(self.bundle, self.root / "artifacts", self.catalog)
        before = self.catalog.read_bytes()
        self.write_script("platform-upgrade")
        candidate = prepare(self.bundle)
        staged = publish(self.bundle, self.root / "artifacts", self.catalog,
                         expected=candidate, select_catalog=False)
        self.assertNotEqual(first, candidate)
        self.assertEqual(candidate, verify(staged))
        self.assertEqual(before, self.catalog.read_bytes())
        bank = next(item for item in json.loads(before)["banks"] if item["bankId"] == "mock-bank")
        self.assertEqual(active.name, bank["scripts"][0]["artifactRevision"])

    def test_rejects_tampered_bundle_without_publishing(self):
        prepare(self.bundle)
        self.write_script("tampered")
        original = self.catalog.read_bytes()
        with self.assertRaises(ValueError):
            publish(self.bundle, self.root / "artifacts", self.catalog)
        self.assertEqual(original, self.catalog.read_bytes())
        self.assertEqual([], list((self.root / "artifacts/mock-bank/v1").iterdir()))

    def test_rejects_shared_api_classes(self):
        library = self.bundle / "lib/dependency.jar"
        with ZipFile(library, "w") as jar:
            jar.writestr("local/bankscriptrepair/bankscript/api/BankScript.class", "shared")
        with self.assertRaisesRegex(ValueError, "shared API"):
            prepare(self.bundle)

    def test_rejects_manifest_class_path(self):
        with ZipFile(self.bundle / "lib/dependency.jar", "w") as jar:
            jar.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nClass-Path: extra.jar\r\n")
        with self.assertRaisesRegex(ValueError, "Class-Path"):
            prepare(self.bundle)


class LifecycleTest(unittest.TestCase):
    def _managed_artifact_fixture(self, state):
        bundle = state / "bundle"
        (bundle / "lib").mkdir(parents=True)
        with ZipFile(bundle / "mock-bank-v1.jar", "w") as jar:
            jar.writestr(SCRIPT.replace(".", "/") + ".class", "synthetic")
        digest_value = prepare(bundle)
        revision = publish(bundle, state / "artifacts", state / "catalog.json")
        return bundle, revision, digest_value

    def test_platform_selects_active_ledger_artifact_not_new_build_candidate(self):
        with tempfile.TemporaryDirectory() as temp:
            state = Path(temp)
            stack = Stack(state, "bcr-dev-test")
            _, active, active_digest = self._managed_artifact_fixture(state)
            (state / "catalog.json").write_text(json.dumps({"banks": [{"bankId": "mock-bank", "defaultVersion": "v1",
                "scripts": [{"scriptVersion": "v1", "artifactRevision": "b" * 64, "artifactDigest": "b" * 64,
                             "implementationClass": SCRIPT, "bundleLocation": "mock-bank/v1/" + "b" * 64}]}]}))
            stack.incident_db = Mock(return_value=f"ACTIVE|1||{active_digest}|{active_digest}")
            source = {"repository": "bank-script-repair", "commit": "a" * 40, "files": []}
            with patch.object(dev, "existing_release_source", return_value=source) as attestation:
                stack.select_managed_artifact()
            self.assertEqual(active, stack.revision)
            self.assertEqual(active_digest, json.loads(stack.catalog.read_text())["banks"][0]["scripts"][0]["artifactDigest"])
            attestation.assert_called_once()

    def test_managed_selection_fails_closed_for_digest_mismatch_tampering_or_missing_attestation(self):
        with tempfile.TemporaryDirectory() as temp:
            state = Path(temp)
            stack = Stack(state, "bcr-dev-test")
            _, active, active_digest = self._managed_artifact_fixture(state)
            original_catalog = stack.catalog.read_bytes()
            stack.incident_db = Mock(return_value=f"ACTIVE|1||{active_digest}|{'f' * 64}")
            with self.assertRaisesRegex(RuntimeError, "revision and digest"):
                stack.select_managed_artifact()
            self.assertEqual(original_catalog, stack.catalog.read_bytes())

            stack.incident_db.return_value = f"ACTIVE|1||{active_digest}|{active_digest}"
            with patch.object(dev, "existing_release_source", return_value=None):
                with self.assertRaisesRegex(RuntimeError, "source attestation"):
                    stack.select_managed_artifact()
            self.assertEqual(original_catalog, stack.catalog.read_bytes())

            script = next(active.glob("*.jar"))
            script.chmod(0o644)
            script.write_bytes(b"tampered")
            with patch.object(dev, "existing_release_source", return_value={"commit": "a" * 40}):
                with self.assertRaisesRegex(RuntimeError, "integrity verification"):
                    stack.select_managed_artifact()
            self.assertEqual(original_catalog, stack.catalog.read_bytes())

    def test_managed_startup_rejects_partial_activation_before_starting_services(self):
        with tempfile.TemporaryDirectory() as temp:
            stack = Stack(Path(temp), "bcr-dev-test")
            for name in ("prerequisites", "setup", "preflight_mode", "certificates", "infrastructure", "build",
                         "dashboard_build", "prepare_managed_release"):
                setattr(stack, name, Mock())
            stack.isolated = False
            stack.prepare_normalization_policies = Mock(return_value=[])
            stack.select_managed_artifact = Mock(side_effect=RuntimeError("transitioning"))
            stack.ai_worker_environment = Mock(return_value={})
            stack.start = Mock()
            with self.assertRaisesRegex(RuntimeError, "transitioning"):
                stack.up()
            stack.start.assert_not_called()

    def test_explicit_script_activation_is_separate_from_startup(self):
        with tempfile.TemporaryDirectory() as temp:
            state = Path(temp)
            stack = Stack(state, "bcr-dev-test")
            _, active, active_digest = self._managed_artifact_fixture(state)
            candidate_bundle = state / "candidate"
            (candidate_bundle / "lib").mkdir(parents=True)
            with ZipFile(candidate_bundle / "mock-bank-v1.jar", "w") as jar:
                jar.writestr(SCRIPT.replace(".", "/") + ".class", "candidate")
            candidate_digest = prepare(candidate_bundle)
            candidate = publish(candidate_bundle, state / "artifacts", state / "catalog.json", select_catalog=False)
            stack.incident_db = Mock(return_value=f"ACTIVE|1||{active_digest}|{active_digest}")
            stack.app_jars = {"incident-manager": state / "incident-manager.jar"}
            stack.settings = {key: "x" * 48 for key in dev.SECRETS}
            stack.settings[dev.OPERATOR_TOKEN] = "o" * 64
            stack.env = {key: "x" * 48 for key in dev.SECRETS}
            stack.env.update(SNAPSHOT_DB_PASSWORD="db", SNAPSHOT_API_TOKEN="token")
            stack.ports = {name: default for name, (default, _) in dev.PORTS.items()}
            stack.select_managed_artifact = Mock()
            stack.cmd = Mock()
            source = {"repository": "bank-script-repair", "commit": "a" * 40, "files": []}
            with patch.object(dev, "existing_release_source", return_value=source):
                stack.activate_managed_script(candidate_digest)
            self.assertEqual(["begin", "confirm"], [call.args[0][4] for call in stack.cmd.call_args_list])
            self.assertEqual(candidate_digest, json.loads(stack.catalog.read_text())["banks"][0]["scripts"][0]["artifactDigest"])
            self.assertEqual(active_digest, verify(active))
            self.assertEqual(candidate_digest, verify(candidate))

    def test_explicit_activation_rejects_candidate_without_existing_source_attestation(self):
        with tempfile.TemporaryDirectory() as temp:
            state = Path(temp)
            stack = Stack(state, "bcr-dev-test")
            _, _, _ = self._managed_artifact_fixture(state)
            candidate_bundle = state / "candidate"
            (candidate_bundle / "lib").mkdir(parents=True)
            with ZipFile(candidate_bundle / "mock-bank-v1.jar", "w") as jar:
                jar.writestr(SCRIPT.replace(".", "/") + ".class", "candidate")
            candidate_digest = prepare(candidate_bundle)
            publish(candidate_bundle, state / "artifacts", state / "catalog.json", select_catalog=False)
            stack.incident_db = Mock(return_value="ACTIVE|1||" + "a" * 64 + "|" + "a" * 64)
            with patch.object(dev, "existing_release_source", return_value=None):
                with self.assertRaisesRegex(RuntimeError, "pre-existing verified source attestation"):
                    stack.activate_managed_script(candidate_digest)

    def test_snapshot_policy_trusts_only_reviewed_synthetic_v2_login_selector_literals(self):
        self.assertTrue({"loginForm", "sign-in-form", "sign-in-username", "sign-in-password", "submit-login"}
                        .issubset(set(dev.SELECTORS.split(","))))

    def test_embedding_directory_is_the_prepared_model_directory(self):
        with tempfile.TemporaryDirectory() as temp:
            model = Path(temp) / "pinned-revision"
            model.mkdir()
            (model / "config.json").write_text("{}")
            (model / "model.safetensors").write_bytes(b"fixture")
            self.assertEqual(model.resolve(), dev.resolve_embedding_model_dir(str(model)))
            (model / "model.safetensors").unlink()
            with self.assertRaisesRegex(RuntimeError, "not prepared"):
                dev.resolve_embedding_model_dir(str(model))

    def test_live_ai_workers_share_the_explicit_local_embedding_configuration(self):
        with tempfile.TemporaryDirectory() as temp:
            model = Path(temp) / "pinned-revision"
            model.mkdir()
            (model / "config.json").write_text("{}")
            (model / "model.safetensors").write_bytes(b"fixture")
            stack = Stack(Path(temp) / "state", "bcr-test", requested_mode="live")
            stack.settings = {"INVESTIGATION_WORKER_TOKEN": "t" * 48}
            stack.ports = {"incident": 18083}
            values = {"OPENAI_API_KEY": "sk-test-not-real", "INCIDENT_EMBEDDING_DIR": str(model)}
            with patch.dict("os.environ", values, clear=True):
                environment = stack.ai_worker_environment()
            self.assertEqual("local", environment["INCIDENT_KNOWLEDGE_PROVIDER"])
            self.assertEqual(str(model.resolve()), environment["INCIDENT_EMBEDDING_DIR"])
            self.assertEqual("true", environment["AI_INVESTIGATION_OPENAI_ENABLED"])
            self.assertEqual("true", environment["AI_REPAIR_OPENAI_ENABLED"])
            self.assertEqual("gpt-6.2-sol", environment["AI_INVESTIGATION_MODEL"])
            self.assertEqual("gpt-6.2-sol", environment["AI_LLM_MODEL"])

    def test_live_workers_reuse_prepared_embedding_directory_and_persist_it(self):
        with tempfile.TemporaryDirectory() as temp:
            state = Path(temp) / "state"
            state.mkdir(mode=0o700)
            model = Path(temp) / "pinned-revision"
            model.mkdir()
            (model / "config.json").write_text("{}")
            (model / "model.safetensors").write_bytes(b"fixture")
            stack = Stack(state, "bcr-test", requested_mode="live")
            stack.settings = {"INVESTIGATION_WORKER_TOKEN": "t" * 48}
            stack.ports = {"incident": 18083}
            dev.save(stack.config, {"embedding_model_dir": ""})
            dev.save(state / "knowledge.launch", {"environment": {
                "INCIDENT_EMBEDDING_DIR": str(model), "OPENAI_API_KEY": "fixture-secret-must-not-be-logged"}})
            with patch.dict("os.environ", {"OPENAI_API_KEY": "sk-test-not-real"}, clear=True):
                environment = stack.ai_worker_environment()
            self.assertEqual(str(model.resolve()), environment["INCIDENT_EMBEDDING_DIR"])
            self.assertEqual(str(model.resolve()), dev.read(stack.config)["embedding_model_dir"])
            self.assertEqual("local", environment["INCIDENT_KNOWLEDGE_PROVIDER"])

    def test_offline_workers_keep_fake_embeddings_even_with_local_path_configured(self):
        with tempfile.TemporaryDirectory() as temp:
            stack = Stack(Path(temp), "bcr-test")
            stack.settings = {"INVESTIGATION_WORKER_TOKEN": "t" * 48}
            stack.ports = {"incident": 18083}
            with patch.dict("os.environ", {"INCIDENT_EMBEDDING_DIR": "/unused/model"}, clear=True):
                environment = stack.ai_worker_environment()
            self.assertEqual("fake", environment["INCIDENT_KNOWLEDGE_PROVIDER"])
            self.assertNotIn("INCIDENT_EMBEDDING_DIR", environment)
            self.assertNotIn("OPENAI_API_KEY", environment)
            self.assertNotIn("AI_REPAIR_OPENAI_ENABLED", environment)

    def test_pinned_archive_extraction_is_safe_and_python_311_compatible(self):
        archive = io.BytesIO()
        with tarfile.open(fileobj=archive, mode="w") as bundle:
            member = tarfile.TarInfo("mock-bank/app/main.py")
            payload = b"synthetic"
            member.size = len(payload)
            bundle.addfile(member, io.BytesIO(payload))
        with tempfile.TemporaryDirectory() as temp:
            dev.extract_trusted_archive(archive.getvalue(), temp)
            self.assertEqual(b"synthetic", (Path(temp) / "mock-bank/app/main.py").read_bytes())

        unsafe = io.BytesIO()
        with tarfile.open(fileobj=unsafe, mode="w") as bundle:
            member = tarfile.TarInfo("../escape")
            payload = b"unsafe"
            member.size = len(payload)
            bundle.addfile(member, io.BytesIO(payload))
        with tempfile.TemporaryDirectory() as temp:
            with self.assertRaisesRegex(RuntimeError, "unsafe path"):
                dev.extract_trusted_archive(unsafe.getvalue(), temp)

    def test_normal_managed_runtime_uses_kafka_ordered_evidence_and_worker_features(self):
        with tempfile.TemporaryDirectory() as temp:
            stack = Stack(Path(temp), "bcr-dev-test")
            stack.ports = {name: default for name, (default, _) in dev.PORTS.items()}
            stack.socket = "/fixture/docker.sock"
            stack.image_id = "sha256:" + "a" * 64
            stack.settings = {key: "t" * 48 for key in dev.SECRETS}
            stack.settings[dev.OPERATOR_TOKEN] = "o" * 64
            stack.env = {"SNAPSHOT_DB_PASSWORD": "db", "SNAPSHOT_API_TOKEN": "snapshot"}
            stack.revision = Path(temp) / ("a" * 64)
            stack.manifests = Path(temp) / "release"
            stack.simulator_config()
            config = (Path(temp) / "bcr.properties").read_text()
            self.assertIn("bcr.runtime.evidence.delivery=kafka", config)
            self.assertIn("bcr.runtime.evidence.kafka.bootstrap-servers=", config)
            self.assertIn("bcr.runtime.evidence.redis.warmup=true", config)
            env = stack.incident_environment()
            for feature in ("INCIDENT_INVESTIGATION_ENABLED", "INCIDENT_JAVA_REPAIR_ENABLED",
                            "INCIDENT_VALIDATION_ENABLED", "INCIDENT_REVIEW_ENABLED", "INCIDENT_KNOWLEDGE_ENABLED",
                            "INCIDENT_WORKFLOW_AUTOMATIC"):
                self.assertEqual("true", env[feature])

    def test_existing_runtime_slot_and_credentials_are_reused_without_rewriting_state(self):
        with tempfile.TemporaryDirectory() as temp:
            stack = Stack(Path(temp), "ngwi-existing")
            ports = {name: default for name, (default, _) in dev.PORTS.items()}
            ports[dev.LEGACY_RUNTIME] = ports.pop("bcr") + 100
            settings = {key: "fixture-value" for key in (*dev.SECRETS, dev.OPERATOR_TOKEN)}
            settings[dev.LEGACY_ALIAS_KEY] = settings.pop("BCR_EVIDENCE_ALIAS_KEY")
            settings[dev.OPERATOR_TOKEN] = "o" * 64
            settings.update(project=stack.project, checkout=str(dev.ROOT), ports=ports, owner="a" * 32)
            dev.save(stack.config, settings)
            before = stack.config.read_bytes()
            stack.ownership = Mock()

            self.assertTrue(stack.setup())
            self.assertEqual(before, stack.config.read_bytes())
            self.assertEqual(18180, stack.ports["bcr"])
            self.assertEqual(dev.LEGACY_RUNTIME, stack.service_slot("bcr"))
            self.assertEqual(dev.LEGACY_LABEL, stack.owner_label)
            self.assertEqual("ngwi_incident", stack.incident_user)
            self.assertEqual("ngwi-snapshots", stack.env["SNAPSHOT_S3_BUCKET"])
            self.assertEqual(settings[dev.LEGACY_ALIAS_KEY], stack.env["BCR_EVIDENCE_ALIAS_KEY"])

            (stack.state / "ngwi.log").write_text("runtime ready with fixture-value\n")
            inspector = Stack(stack.state, stack.project)
            output = io.StringIO()
            with redirect_stdout(output):
                inspector.logs("bcr")
            self.assertIn("runtime ready with [redacted]", output.getvalue())
            self.assertEqual(before, stack.config.read_bytes())

    def test_isolated_runtime_warms_redis_before_bounded_evidence_reservations(self):
        with tempfile.TemporaryDirectory() as temp:
            stack = Stack(Path(temp), "bcr-test-smoke", isolated=True)
            stack.ports = {name: default for name, (default, _) in dev.PORTS.items()}
            stack.socket = "/fixture/docker.sock"
            stack.image_id = "sha256:" + "a" * 64
            stack.simulator_config()
            config = (Path(temp) / "bcr.properties").read_text()
            self.assertIn("bcr.runtime.evidence.redis.warmup=true", config)

    def test_managed_repair_inventory_includes_the_related_login_integration_test(self):
        path = "bank-scripts/mock-bank-v1/src/test/java/local/bankscriptrepair/mockbank/v1/MockBankV1LoginIT.java"
        self.assertIn(path, dev.REPAIR_INVENTORY)
        self.assertTrue((dev.ROOT / path).is_file())

    def test_live_mode_budget_preflight_is_bounded_without_provider_calls(self):
        with tempfile.TemporaryDirectory() as temp:
            stack = Stack(Path(temp), "bcr-dev-test", requested_mode="live")
            with patch.dict("os.environ", {"OPENAI_API_KEY": "sk-test-not-real", "LOCAL_AI_BUDGET_MICRO": "56000",
                                           "AI_INVESTIGATION_MODEL": "gpt-6.2-sol", "AI_JAVA_REPAIR_MODEL": "gpt-6.2-sol"}, clear=True):
                stack.preflight_mode()
            with patch.dict("os.environ", {"OPENAI_API_KEY": "sk-test-not-real", "LOCAL_AI_BUDGET_MICRO": "55999"}, clear=True):
                with self.assertRaisesRegex(RuntimeError, "minimum reservation"):
                    stack.preflight_mode()
            with patch.dict("os.environ", {}, clear=True):
                with self.assertRaisesRegex(RuntimeError, "OPENAI_API_KEY"):
                    stack.preflight_mode()

    def test_live_budget_is_persisted_and_applied_to_both_agents_and_shared_ledger(self):
        with tempfile.TemporaryDirectory() as temp:
            stack = Stack(Path(temp), "bcr-dev-test", requested_mode="live")
            stack.settings = {"live_ai_budget_micro": 1_120_000, dev.OPERATOR_TOKEN: "o" * 64}
            stack.execution_mode = "live"
            stack.env = {"SNAPSHOT_DB_PASSWORD": "db", "SNAPSHOT_API_TOKEN": "snapshot"}
            stack.ports = {"postgres": 15433, "kafka": 19092, "snapshot": 18082}
            with patch.dict("os.environ", {"OPENAI_API_KEY": "sk-test-not-real"}, clear=True):
                stack.preflight_mode()
                environment = stack.incident_environment()
            self.assertEqual("1120000", environment["INCIDENT_INVESTIGATION_DAILY_MICRO"])
            self.assertEqual("1120000", environment["INCIDENT_REPAIR_DAILY_MICRODOLLARS"])
            self.assertEqual("1120000", environment["INCIDENT_AI_GLOBAL_DAILY_MICRODOLLARS"])
            self.assertEqual("gpt-6.2-sol", environment["AI_INVESTIGATION_MODEL"])
            self.assertEqual("gpt-6.2-sol", environment["AI_JAVA_REPAIR_MODEL"])
            self.assertEqual("gpt-6.2-sol", environment["AI_LLM_MODEL"])

    def test_paused_live_workers_keep_stored_budget_without_provider_credentials(self):
        with tempfile.TemporaryDirectory() as temp:
            stack = Stack(Path(temp), "bcr-dev-test", requested_mode="live")
            stack.pause_ai_workers = True
            stack.settings = {"live_ai_budget_micro": 1_120_000, dev.OPERATOR_TOKEN: "o" * 64,
                              "INVESTIGATION_WORKER_TOKEN": "t" * 48}
            stack.env = {"SNAPSHOT_DB_PASSWORD": "db", "SNAPSHOT_API_TOKEN": "snapshot"}
            stack.ports = {"incident": 18083, "postgres": 15433, "kafka": 19092, "snapshot": 18082}
            dev.save(stack.config, stack.settings)
            with patch.dict("os.environ", {"DEV_MANUAL_WORKFLOW": "true"}, clear=True):
                stack.preflight_mode()
                incident = stack.incident_environment()
                workers = stack.ai_worker_environment()
            self.assertEqual("false", incident["INCIDENT_WORKFLOW_AUTOMATIC"])
            self.assertEqual("1120000", incident["INCIDENT_AI_GLOBAL_DAILY_MICRODOLLARS"])
            self.assertEqual(1_120_000, dev.read(stack.config)["live_ai_budget_micro"])
            self.assertNotIn("OPENAI_API_KEY", workers)
            self.assertNotIn("AI_INVESTIGATION_OPENAI_ENABLED", workers)
            self.assertNotIn("AI_REPAIR_OPENAI_ENABLED", workers)

    def test_live_budget_configuration_survives_restart_from_managed_state(self):
        with tempfile.TemporaryDirectory() as temp:
            state = Path(temp)
            stack = Stack(state, "bcr-dev-test", requested_mode="live")
            stack.settings = {}
            dev.save(stack.config, stack.settings)
            with patch.dict("os.environ", {"OPENAI_API_KEY": "sk-test-not-real",
                                            "LOCAL_AI_BUDGET_MICRO": "1120000"}, clear=True):
                stack.preflight_mode()
            self.assertEqual(1_120_000, stack.settings["live_ai_budget_micro"])
            with patch.dict("os.environ", {"OPENAI_API_KEY": "sk-test-not-real"}, clear=True):
                stack.preflight_mode()
            self.assertEqual(1_120_000, stack.settings["live_ai_budget_micro"])

    def test_upgrades_existing_local_state_with_private_operator_token(self):
        with tempfile.TemporaryDirectory() as temp:
            state=Path(temp); stack=Stack(state,"bcr-dev-test")
            settings={"project":stack.project,"checkout":str(dev.ROOT),"owner":"a"*32,
                      "ports":{name:defaults[0] for name,defaults in dev.PORTS.items()}}
            settings.update({key:"x"*64 for key in dev.SECRETS})
            dev.save(stack.config,settings)
            stack.ownership=Mock(return_value=settings["owner"])
            self.assertTrue(stack.setup())
            self.assertRegex(stack.settings[dev.OPERATOR_TOKEN],r"^[a-f0-9]{64}$")
            self.assertEqual(0o600,stack.config.stat().st_mode&0o777)
            environment=stack.incident_environment()
            self.assertEqual("true",environment["INCIDENT_REPORTING_ENABLED"])
            self.assertEqual(stack.settings[dev.OPERATOR_TOKEN],environment[dev.OPERATOR_TOKEN])

    def test_incident_reporting_uses_managed_operator_credential(self):
        with tempfile.TemporaryDirectory() as temp:
            stack = Stack(Path(temp), "bcr-dev-test")
            stack.settings = {dev.OPERATOR_TOKEN: "o" * 64}
            stack.env = {"SNAPSHOT_DB_PASSWORD": "db", "SNAPSHOT_API_TOKEN": "snapshot"}
            stack.ports = {"postgres": 15433, "kafka": 19092, "snapshot": 18082}
            environment = stack.incident_environment()
            self.assertEqual("true", environment["INCIDENT_REPORTING_ENABLED"])
            self.assertEqual("o" * 64, environment[dev.OPERATOR_TOKEN])
            self.assertEqual("http://127.0.0.1:18082/internal/v1/snapshots",
                             environment["INCIDENT_DIAGNOSIS_SNAPSHOT_URL"])

    def test_does_not_signal_unowned_listener(self):
        with tempfile.TemporaryDirectory() as temp, socket.socket() as listener:
            stack = Stack(Path(temp), "bcr-dev-test")
            listener.bind(("127.0.0.1", 0))
            listener.listen()
            stack.ports = {"bank": listener.getsockname()[1]}
            with self.assertRaisesRegex(RuntimeError, "without a verified owner"):
                stack.stop_service("bank")
            with socket.create_connection(listener.getsockname(), timeout=1):
                pass


class ComposeTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.stack = Stack(Path(temp.name), "bcr-dev-test")
        self.stack.settings = {"owner": "test-owner"}
        self.stack.env = {key: "fixture" for key in dev.SECRETS}
        self.stack.ports = {name: defaults[0] for name, defaults in dev.PORTS.items()}
        self.services = {
            service: {"volumes": [{"type": "volume", "source": volume, "target": target, "volume": {}}]}
            for service, (volume, target) in dev.DATA_MOUNTS.items()
        }
        for service, mapping in dev.PUBLISHED_PORTS.items():
            self.services[service]["ports"] = [
                {"target": target, "published": str(self.stack.ports[name]), "host_ip": "127.0.0.1", "protocol": "tcp"}
                for target, name in mapping.items()
            ]
        self.services["postgres"]["environment"] = {
            "POSTGRES_DB": "snapshots", "POSTGRES_USER": "fixture", "POSTGRES_PASSWORD": "fixture",
        }
        self.services["minio"]["environment"] = {
            "MINIO_ROOT_USER": "fixture", "MINIO_ROOT_PASSWORD": "fixture",
        }
        self.model = {"services": self.services, "volumes": {
            volume: {"name": f"{self.stack.project}_{volume}", "labels": {dev.LABEL: "test-owner"}}
            for volume in dev.VOLUMES
        }}
        self.stack.compose = Mock(side_effect=self.compose)
        self.stack.docker = Mock(side_effect=lambda *args, **options: json.dumps([
            f"{key}={value}" for key, value in self.services[args[-1]]["environment"].items()
        ]))
        self.stack.ownership = Mock(return_value="test-owner")
        self.stack.prepare_minio = Mock()
        self.stack.prepare_incident_database = Mock()

    def compose(self, *args, **options):
        command = args[0]
        if command == "config":
            return json.dumps(self.model)
        if command == "ps":
            return args[-1]
        if command == "port":
            port = dev.PUBLISHED_PORTS[args[1]][args[2]]
            return f"127.0.0.1:{self.stack.ports[port]}"
        if args[-1] == "ping":
            return "PONG"

    def test_checks_stopped_containers_then_allows_compose_to_reconcile(self):
        with patch.object(dev, "http", return_value=b""):
            self.stack.infrastructure()
        calls = [call.args for call in self.stack.compose.call_args_list]
        up = next(call for call in calls if call[0] == "up")
        self.assertNotIn("--no-recreate", up)
        self.assertNotIn("--force-recreate", up)
        for service in ("postgres", "minio"):
            self.assertLess(calls.index(("ps", "--all", "--quiet", service)), calls.index(up))
            self.assertGreater(calls.index(("ps", "--quiet", service)), calls.index(up))

    def test_refuses_credential_drift_before_recreating_containers(self):
        self.stack.docker.side_effect = None
        self.stack.docker.return_value = json.dumps([
            "POSTGRES_DB=snapshots", "POSTGRES_USER=fixture", "POSTGRES_PASSWORD=different",
        ])
        with self.assertRaisesRegex(RuntimeError, "container credentials differ"):
            self.stack.infrastructure()
        self.assertFalse(any(call.args[0] == "up" for call in self.stack.compose.call_args_list))

    def test_refuses_non_loopback_binding_before_recreation(self):
        self.services["redis"]["ports"][0]["host_ip"] = "0.0.0.0"
        with self.assertRaisesRegex(RuntimeError, "persisted loopback bindings"):
            self.stack.infrastructure()
        self.assertFalse(any(call.args[0] == "up" for call in self.stack.compose.call_args_list))

    def test_refuses_changed_volume_definition_or_mount_before_recreation(self):
        for label in ("definition", "mount"):
            with self.subTest(label=label):
                with patch.dict(self.model["volumes"]["redis-sampling"], driver="changed") if label == "definition" else (
                    patch.dict(self.services["redis"]["volumes"][0], target="/other")
                ):
                    with self.assertRaisesRegex(RuntimeError, f"volume|data {label}"):
                        self.stack.infrastructure()
                self.assertFalse(any(call.args[0] == "up" for call in self.stack.compose.call_args_list))


class BuildTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.stack = Stack(self.root / "state", "bcr-dev-test")
        self.stack.ca.parent.mkdir()
        self.stack.ca.write_text("public CA")
        worker = self.root / "infrastructure/bank-connectivity-worker"
        worker.mkdir(parents=True)
        (worker / "Dockerfile").write_text("FROM worker")
        local = Path(dev.__file__).parent
        (self.root / ".mvn").mkdir()
        (self.root / "mvnw").touch()
        (self.root / "pom.xml").write_text("parent")
        for module in {m for modules in dev.BUILD_GROUPS.values() for m in modules}:
            directory = self.root / module
            (directory / "src/main").mkdir(parents=True)
            (directory / "pom.xml").write_text(module)
        self.context = self.root / "bank-connectivity-worker/target/docker"
        self.bundle = self.root / "bank-scripts/mock-bank-v1/target/artifact-bundle"
        patcher = patch.multiple(dev, ROOT=self.root, WORKER=worker, CONTEXT=self.context, BUNDLE=self.bundle, LOCAL=local)
        patcher.start()
        self.addCleanup(patcher.stop)
        self.stack.image = Mock(return_value="sha256:" + "7" * 64)
        self.stack.cmd = Mock(side_effect=self.build_outputs)
        self.stack.docker = Mock()

    def build_outputs(self, args, **options):
        if args[0] != "./mvnw":
            venv = self.stack.venv / "bin"
            venv.mkdir(parents=True, exist_ok=True)
            (venv / "python").touch()
            return 0
        for module in args[2].split(","):
            if module in dev.APPS:
                target = self.root / module / "target"
                target.mkdir(exist_ok=True)
                (target / f"{module}-test.jar").write_text(module)
        if any("docker-worker" in arg for arg in args):
            (self.context / "lib").mkdir(parents=True, exist_ok=True, mode=0o755)
            (self.context / "Dockerfile").write_text("FROM worker")
            (self.context / "bank-connectivity-worker.jar").write_text("worker")
            (self.context / "lib/dependency.jar").write_text("dependency")
        if any("artifact-bundle" in arg for arg in args):
            self.bundle.mkdir(parents=True, exist_ok=True)
            with ZipFile(self.bundle / "mock-bank-v1.jar", "w") as jar:
                jar.writestr(SCRIPT.replace(".", "/") + ".class", dev.build_keys()["bank-script"])
            prepare(self.bundle)

    def projects(self):
        return [call.args[0][2] for call in self.stack.cmd.call_args_list if call.args[0][0] == "./mvnw"]

    def test_first_build_then_reuses_all_groups_and_checks_uv_without_sync(self):
        self.stack.build(False)
        self.assertEqual([",".join(group[0] for group in dev.BUILD_GROUPS.values())], self.projects())
        self.stack.cmd.reset_mock()
        self.stack.docker.reset_mock()
        self.stack.build(False)
        self.assertEqual([], self.projects())
        self.stack.docker.assert_not_called()
        self.assertEqual("--check", self.stack.cmd.call_args.args[0][-1])
        self.assertEqual(1, self.stack.cmd.call_count)

    def test_smoke_image_builds_do_not_invalidate_the_managed_cache(self):
        images = {}

        def docker(*args, **options):
            tag = args[args.index("--tag") + 1]
            # BuildKit can return a different image ID for identical input.
            images[tag] = f"sha256:{docker.call_count:064x}"

        docker = Mock(side_effect=docker)
        self.stack.image = images.get
        self.stack.docker = docker
        self.stack.build(False)
        managed_image = self.stack.image_id
        smoke = Stack(self.root / "smoke", "bcr-test-aaaaaaaaaa", isolated=True)
        smoke.ca.parent.mkdir()
        smoke.ca.write_text("a different public CA")
        smoke.image = images.get
        smoke.docker = docker
        smoke.cmd = Mock(side_effect=self.build_outputs)
        smoke.build(False)
        self.assertEqual(4, docker.call_count)
        self.assertNotEqual(managed_image, smoke.image_id)
        docker.reset_mock()
        self.stack.build(False)
        docker.assert_not_called()
        self.assertEqual(managed_image, self.stack.image_id)

    def test_dependency_aware_fingerprints(self):
        cases = {
            "snapshot-service": {"snapshot-service"},
            "incident-manager": {"incident-manager"},
            "bank-connectivity-runtime": {"bank-connectivity-runtime"},
            "bank-connectivity-worker": {"bank-connectivity-runtime", "worker-context"},
            dev.SCRIPT_MODULE: {"bank-script"},
            "hintsdk": set(dev.BUILD_GROUPS),
            dev.API: set(dev.BUILD_GROUPS),
        }
        for module, affected in cases.items():
            with self.subTest(module=module):
                original = dev.build_keys()
                (self.root / module / "src/main/changed.txt").touch()
                changed = dev.build_keys()
                self.assertEqual(affected, {group for group in original if original[group] != changed[group]})

    def test_rebuilds_only_missing_or_corrupt_outputs(self):
        self.stack.build(False)
        self.stack.app_jars["snapshot-service"].unlink()
        (self.stack.state / "build/docker/lib/dependency.jar").write_text("corrupted")
        self.stack.cmd.reset_mock()
        self.stack.build(False)
        self.assertEqual(["snapshot-service,bank-connectivity-worker"], self.projects())
        self.assertTrue(self.stack.app_jars["snapshot-service"].is_file())

    def test_republishes_changed_script_using_only_artifact_group(self):
        self.stack.build(False)
        previous = self.stack.revision
        self.stack.cmd.reset_mock()
        (self.root / dev.SCRIPT_MODULE / "src/main/updated").touch()
        self.stack.build(False)
        self.assertEqual([dev.SCRIPT_MODULE], self.projects())
        self.assertNotEqual(previous, self.stack.revision)
        self.assertTrue(previous.is_dir())


class MinioTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.stack = Stack(Path(temp.name), "bcr-dev-test")
        self.stack.env = dict(zip(("SNAPSHOT_MINIO_ROOT_USER", "SNAPSHOT_MINIO_ROOT_PASSWORD",
                                   "SNAPSHOT_S3_ACCESS_KEY", "SNAPSHOT_S3_SECRET_KEY"),
                                  ("fake-root", "fake-password", "fake-service", "fake-key")))
        self.stack.image = Mock(return_value="image")
        bucket = dev.BUCKET
        self.policy = {"Version": "2012-10-17", "Statement": [
            {"Effect": "Allow", "Action": ["s3:ListBucket", "s3:GetBucketLocation"], "Resource": [f"arn:aws:s3:::{bucket}"]},
            {"Effect": "Allow", "Action": ["s3:GetObject", "s3:PutObject"], "Resource": [f"arn:aws:s3:::{bucket}/*"]},
        ]}
        self.ready = self.response(
            {"status": "success", "permission": "private"},
            {"status": "success", "policyInfo": {"Policy": self.policy}},
            {"status": "success", "userStatus": "enabled", "policyName": bucket, "accessKey": "fake-service"},
            {"service_access": True},
        )

    def response(self, *records):
        return "\n".join(json.dumps(record) for record in records)

    def error(self, code):
        return {"status": "error", "error": {"cause": {"error": {"Code": code}}}}

    def test_first_initialization_then_read_only_validation(self):
        missing = self.response(self.error("NoSuchBucket"), self.error("XMinioAdminNoSuchPolicy"),
                                self.error("XMinioAdminNoSuchUser"), {"service_access": False})
        self.stack.docker = Mock(side_effect=[missing, "", self.ready, self.ready])
        self.stack.prepare_minio()
        self.stack.prepare_minio()
        scripts = [call.kwargs["input"] for call in self.stack.docker.call_args_list]
        for command in (b"mc mb", b"policy create", b"user add", b"policy attach"):
            self.assertEqual([False, True, False, False], [command in script for script in scripts])

    def test_unexpected_lookup_error_does_not_provision(self):
        self.stack.docker = Mock(return_value=self.response(
            self.error("AccessDenied"), self.error("XMinioAdminNoSuchPolicy"),
            self.error("XMinioAdminNoSuchUser"), {"service_access": False}))
        with self.assertRaisesRegex(RuntimeError, "verify MinIO"):
            self.stack.prepare_minio()
        self.stack.docker.assert_called_once()


class RestartTest(unittest.TestCase):
    def test_catalog_updates_keep_bcr_running_and_only_changed_app_restarts(self):
        with tempfile.TemporaryDirectory() as temp:
            state = Path(temp)
            stack = Stack(state, "bcr-dev-test")
            stack.isolated = True
            stack.ports = {name: default for name, (default, _) in dev.PORTS.items()}
            stack.env = {key: "fixture" for key in dev.SECRETS}
            stack.settings = {key: "r" * 48 for key in dev.SECRETS}
            stack.settings[dev.OPERATOR_TOKEN] = "o" * 64
            stack.image_id = "sha256:" + "2" * 64
            stack.socket = "/fixture/docker.sock"
            stack.venv = state / "venv"
            stack.cert.mkdir()
            for filename in ("server.crt", "server.key"):
                (stack.cert / filename).touch()
            stack.app_jars = {name: state / (name + ".jar") for name in dev.APPS}
            for path in stack.app_jars.values():
                path.write_text("original")
            active = {}

            def launch(args, **options):
                name = args[-2]
                active[name] = dev.read(state / (name + ".launch"))["identity"]
                return Mock()

            stack.prerequisites = stack.setup = stack.certificates = stack.infrastructure = stack.build = Mock()
            stack.dashboard_build = Mock()
            stack.check_port = Mock()
            stack.ready = Mock(return_value=True)
            stack.service_locked = Mock(side_effect=lambda name: name in active)
            stack.owner = Mock(side_effect=active.get)
            stack.stop_service = Mock(side_effect=active.pop)
            bundle = state / "bundle"
            bundle.mkdir()

            def publish_revision(content):
                with ZipFile(bundle / "mock-bank-v1.jar", "w") as jar:
                    jar.writestr(SCRIPT.replace(".", "/") + ".class", content)
                prepare(bundle)
                return publish(bundle, stack.artifacts, stack.catalog)

            with patch.object(dev.subprocess, "Popen", side_effect=launch):
                first = publish_revision("original")
                stack.classified_smoke = True
                stack.revision = first
                stack.up()
                original = dict(active)
                latest = publish_revision("updated")
                stack.up()
                self.assertNotEqual(first, latest)
                self.assertEqual(latest.name, dev.read(stack.catalog)["banks"][0]["scripts"][0]["artifactRevision"])
                self.assertEqual(original, active)
                stack.app_jars["snapshot-service"].write_text("new")
                stack.up()
                stack.stop_service.assert_called_once_with("snapshot")
                self.assertNotEqual(original["snapshot"], active["snapshot"])
                self.assertEqual(original["bank"], active["bank"])
                self.assertEqual(original["bcr"], active["bcr"])


class SmokeNetworkTest(unittest.TestCase):
    def test_local_subnet_selection_skips_existing_networks_and_host_routes(self):
        self.assertEqual(("10.240.2.0/24", "10.240.3.0/24"),
                         dev.select_local_subnets(["10.240.0.0/24"], ["10.240.1.0/24"]))
        self.assertEqual("10.0.0.0/24", str(dev.parse_ipv4_route("10/24")))
        self.assertIsNone(dev.parse_ipv4_route("default"))

    def test_reclaims_only_owned_idle_worker_bridges_by_id(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            stack = Stack(root / "bcr-test-aaaaaaaaaa", "bcr-test-aaaaaaaaaa", isolated=True)
            owner = "b" * 32
            projects = ["bcr-dev", *(f"bcr-test-{number:010x}" for number in range(1, 6))]
            for project in projects:
                state = root / project
                state.mkdir(mode=0o700)
                dev.save(state / "environment.json",
                         {"checkout": str(dev.ROOT), "owner": owner, "project": project})

            def docker(*args, **options):
                if args[0] == "ps":
                    return "running" if args[-1].endswith("0000000001") else ""
                if args[1] == "inspect":
                    name = args[2]
                    index = name.removesuffix("-worker")[-1]
                    return json.dumps([{"Name": name, "Id": index * 64, "Driver": "bridge",
                                        "Labels": {dev.LABEL: "foreign" if index == "2" else owner},
                                        "Containers": {"attached": {}} if index == "3" else {}}])
                return None

            stack.docker = Mock(side_effect=docker)
            self.assertEqual(2, stack.reclaim_test_networks())
            removals = [call.args for call in stack.docker.call_args_list if call.args[:2] == ("network", "rm")]
            self.assertEqual([("network", "rm", "4" * 64), ("network", "rm", "5" * 64)], removals)

    def test_reclaims_only_verified_idle_test_compose_networks(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            project = "bcr-test-gate2-a1b2c3"
            stack = Stack(root / "bcr-current", "bcr-current", isolated=True)
            state = root / project
            state.mkdir(mode=0o700)
            owner = "b" * 32
            dev.save(state / "environment.json", {"checkout": str(dev.ROOT), "owner": owner, "project": project})

            def docker(*args, **options):
                if args[0] == "ps": return ""
                if args[1:3] == ("inspect", project + "-worker"): return None
                if args[1:3] == ("inspect", project + "_default"):
                    return json.dumps([{"Name": project + "_default", "Id": "c" * 64, "Driver": "bridge",
                                        "Labels": {"com.docker.compose.project": project,
                                                    "com.docker.compose.network": "default", dev.LABEL: owner},
                                        "Containers": {}}])
                return None

            stack.docker = Mock(side_effect=docker)
            self.assertEqual(1, stack.reclaim_test_networks())
            removals = [call.args for call in stack.docker.call_args_list if call.args[:2] == ("network", "rm")]
            self.assertEqual([("network", "rm", "c" * 64)], removals)

    def test_stale_owner_socket_path_does_not_block_verified_idle_network_cleanup(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            project = "bcr-test-aaaaaaaaaa"
            stack = Stack(root / "bcr-current", "bcr-current", isolated=True)
            state = root / project
            state.mkdir(mode=0o700)
            owner = "b" * 32
            dev.save(state / "environment.json", {"checkout": str(dev.ROOT), "owner": owner, "project": project})
            (state / "investigation.sock").touch()

            def docker(*args, **options):
                if args[0] == "ps": return ""
                if args[1:3] == ("inspect", project + "-worker"): return None
                if args[1:3] == ("inspect", project + "_default"):
                    return json.dumps([{"Name": project + "_default", "Id": "c" * 64, "Driver": "bridge",
                                        "Labels": {"com.docker.compose.project": project,
                                                    "com.docker.compose.network": "default", dev.LABEL: owner},
                                        "Containers": {}}])
                return None

            stack.docker = Mock(side_effect=docker)
            with patch.object(Stack, "owner", return_value=None) as owner_query:
                self.assertEqual(1, stack.reclaim_test_networks())
            owner_query.assert_any_call("investigation")
            removals = [call.args for call in stack.docker.call_args_list if call.args[:2] == ("network", "rm")]
            self.assertEqual([("network", "rm", "c" * 64)], removals)

    def test_live_owner_socket_preserves_test_network(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            project = "bcr-test-aaaaaaaaaa"
            stack = Stack(root / "bcr-current", "bcr-current", isolated=True)
            state = root / project
            state.mkdir(mode=0o700)
            owner = "b" * 32
            dev.save(state / "environment.json", {"checkout": str(dev.ROOT), "owner": owner, "project": project})
            stack.docker = Mock(return_value="")
            with patch.object(Stack, "owner", side_effect=lambda service: "active-owner" if service == "coding" else None):
                self.assertEqual(0, stack.reclaim_test_networks())
            stack.docker.assert_not_called()

    def test_isolated_shutdown_releases_bridges_without_removing_volumes(self):
        with tempfile.TemporaryDirectory() as temp:
            stack = Stack(Path(temp), "bcr-test-aaaaaaaaaa", isolated=True)
            stack.setup = Mock(return_value=True)
            stack.stop_service = Mock()
            stack.compose = Mock()
            stack.ownership = Mock(return_value="owner")
            stack.remove_idle_worker_network = Mock(return_value=True)
            stack.down()
            stack.compose.assert_called_once_with("down", "-t", "15", *dev.SERVICES, timeout=65)
            stack.remove_idle_worker_network.assert_called_once_with(stack.network, "owner")
