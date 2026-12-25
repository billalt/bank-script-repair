"""Run focused reservation and retry integration cases in isolated PostgreSQL/Kafka."""

import fcntl
import os
import secrets
import sys

from dev import ROOT, Stack


def main():
    if len(sys.argv) > 2 or (len(sys.argv) == 2 and sys.argv[1] not in {"--budget-only", "--transport-only"}):
        raise SystemExit("Usage: investigation_retry_test.py [--budget-only|--transport-only]")
    budget_only = sys.argv[1:] == ["--budget-only"]
    transport_only = sys.argv[1:] == ["--transport-only"]
    project = "bcr-test-" + secrets.token_hex(5)
    state = ROOT / ".local" / project
    state.parent.mkdir(mode=0o700, exist_ok=True)
    stack = Stack(state, project, isolated=True)
    stack.normalized_failures = False

    with (state.parent / "dev.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        stack.setup(create=True)
        try:
            stack.compose("up", "-d", "--wait", "--wait-timeout", "60", "postgres", "kafka", timeout=240)
            stack.prepare_incident_database()

            evidence = state / "retry-test-evidence"
            blobs = evidence / "blobs"
            blobs.mkdir(mode=0o700, parents=True)
            catalog = evidence / "release.tsv"
            catalog.write_text("")

            # The integration class requires this fixed database name; it lives only in
            # the uniquely named disposable test project's PostgreSQL volume.
            create_test_db = (
                f"CREATE DATABASE incident_gate2_it OWNER {stack.incident_user};\n"
            )
            stack.compose(
                "exec", "-T", "postgres", "sh", "-ec",
                'exec psql -Xq -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d postgres',
                input=create_test_db.encode(),
            )
            stack.compose(
                "exec", "-T", "postgres", "sh", "-ec",
                'exec psql -Xq -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d incident_gate2_it '
                '-c "CREATE EXTENSION IF NOT EXISTS vector"',
            )

            env = stack.incident_environment()
            env.update(
                INCIDENT_IT="true",
                INCIDENT_DB_URL=f'jdbc:postgresql://127.0.0.1:{stack.ports["postgres"]}/incident_gate2_it',
                INCIDENT_INVESTIGATION_SYNTHETIC_SCOPE=f"bank:{'a' * 64}",
                INCIDENT_INVESTIGATION_BLOBS=str(blobs),
                FAILURE_SOURCE_MANIFESTS=str(evidence),
                FAILURE_RELEASE_CATALOG=str(catalog),
                INCIDENT_INVESTIGATION_REPOSITORY="",
                COMPONENT11_PYTHON=str(ROOT / "ai-platform/.venv/bin/python"),
                COMPONENT11_WORKFLOW_TEST=str(ROOT / "ai-platform/tests/investigation_managed_fake.py"),
                PYTHONPATH=f"{ROOT / 'ai-platform/src'}:{ROOT / 'ai-platform/tests'}",
            )
            if transport_only:
                env["C113_TEST_CASE_FILTER"] = "transport"
            elif os.environ.get("C113_TEST_CASE_FILTER"):
                env["C113_TEST_CASE_FILTER"] = os.environ["C113_TEST_CASE_FILTER"]
            if not budget_only:
                stack.cmd(
                    ["./mvnw", "-B", "-pl", "incident-manager", "-am", "-Pdocker-it",
                     "-Dit.test=IncidentIT#javaRepairProducesOnlyFencedAndApplicableCandidates",
                     "-Dfailsafe.failIfNoSpecifiedTests=false", "verify"],
                    env=env,
                    timeout=600,
                )
                if transport_only:
                    print("Transport regression passed: fenced reclaim reads the historical >8192-byte coding "
                          "receipt without replaying the tool or reserving a second model call")
                    return
                print("Coding workflow integration passed: one dispatch, Responses API mock transport, "
                      "fenced recovery, durable abstention handoff, pinned candidates and independent Java oracle")
                method = "IncidentIT#terminalInvestigationRetryCreatesIdempotentAttemptWithSameEvidenceAndZeroOfflineReservation"
                stack.cmd(
                    ["./mvnw", "-B", "-pl", "incident-manager", "-am", "-Pdocker-it",
                     f"-Dit.test={method}", "-Dfailsafe.failIfNoSpecifiedTests=false", "verify"],
                    env=env,
                    timeout=240,
                )
            stack.cmd(
                ["./mvnw", "-B", "-pl", "incident-manager", "-am", "-Pdocker-it",
                 "-Dit.test=IncidentIT#sharedBudgetSerializesConcurrentReservationsAcrossBothLedgers",
                 "-Dfailsafe.failIfNoSpecifiedTests=false", "verify"],
                env=env,
                timeout=240,
            )
            print("Shared budget integration passed: concurrent coding and investigation reservations serialize "
                  "on PostgreSQL and the combined rolling ceiling is not exceeded")
            if not budget_only:
                print("Investigation retry integration passed: EXPIRED, ABSTAINED, CONTEXT_LIMIT, bounded legacy WORKER_LIMIT, "
                      "multi-generation lineage, concurrency, idempotency, authorization, pinned history, zero-cost reservation")
        finally:
            stack.down()


if __name__ == "__main__":
    main()
