"""Run the focused pgvector integration test in a fresh managed PostgreSQL project."""

import fcntl
import secrets

from dev import ROOT, Stack


def main():
    project = "ngwi-test-" + secrets.token_hex(5)
    state = ROOT / ".local" / project
    state.parent.mkdir(mode=0o700, exist_ok=True)
    stack = Stack(state, project, isolated=True)
    stack.normalized_failures = False
    with (state.parent / "dev.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        stack.setup(create=True)
        try:
            stack.compose("up", "-d", "--wait", "--wait-timeout", "60", "postgres", timeout=180)
            stack.prepare_incident_database()
            evidence = state / "knowledge-test-evidence"
            blobs, manifests = evidence / "blobs", evidence / "manifests"
            blobs.mkdir(mode=0o700, parents=True)
            manifests.mkdir(mode=0o700)
            catalog = evidence / "release.tsv"
            catalog.write_text("")
            env = stack.incident_environment()
            env.update(C15_ISOLATED_TEST_DB="true", INCIDENT_KAFKA_ENABLED="false",
                       INCIDENT_DIAGNOSIS_ENABLED="true", INCIDENT_WORKFLOW_AUTOMATIC="false",
                       INCIDENT_INVESTIGATION_SYNTHETIC_SCOPE=f"test-bank:{'a' * 64}",
                       INCIDENT_INVESTIGATION_BLOBS=str(blobs), FAILURE_SOURCE_MANIFESTS=str(manifests),
                       FAILURE_RELEASE_CATALOG=str(catalog))
            stack.cmd(["./mvnw", "-B", "-pl", "incident-manager", "-am", "-Pdocker-it", "-Dit.test=RepairKnowledgeIT",
                       "-Dfailsafe.failIfNoSpecifiedTests=false", "verify"], env=env, timeout=180)
            print("C15 pgvector integration test passed")
        finally:
            stack.down()


if __name__ == "__main__":
    main()
