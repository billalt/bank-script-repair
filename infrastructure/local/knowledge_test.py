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
            env = stack.incident_environment()
            env.update(C15_ISOLATED_TEST_DB="true", INCIDENT_KAFKA_ENABLED="false", INCIDENT_DIAGNOSIS_ENABLED="false")
            stack.cmd(["./mvnw", "-B", "-pl", "incident-manager", "-am", "-Pdocker-it", "-Dit.test=RepairKnowledgeIT",
                       "-Dfailsafe.failIfNoSpecifiedTests=false", "verify"], env=env, timeout=180)
            print("C15 pgvector integration test passed")
        finally:
            stack.down()


if __name__ == "__main__":
    main()
