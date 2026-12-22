"""Test the real C18 migration SQL on pre-existing rows in isolated PostgreSQL."""
from concurrent.futures import ThreadPoolExecutor
import fcntl
import secrets
from uuid import UUID

from dev import ROOT, Stack


def check(actual, expected):
    if actual != expected:
        raise AssertionError(f"Expected {expected!r}, received {actual!r}")


def run(stack):
    def sql(statement, database="incidents"):
        return stack.compose("exec", "-T", "postgres", "sh", "-ec",
                             'exec psql -XqAt -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$1"', "psql", database,
                             input=statement.encode(), capture=True)

    def migrate(module, name, database):
        path = ROOT / module / "src/main/resources/db/migration" / name
        sql("BEGIN;\n" + path.read_text() + "\nCOMMIT;", database)

    first, second, third = (str(UUID(int=n)) for n in (1, 2, 3))
    sql(f"""
        CREATE TABLE incident(incident_id uuid PRIMARY KEY, first_second bigint, first_nano int);
        CREATE TABLE investigation_job(job_id uuid PRIMARY KEY, parent_investigation uuid, created_at timestamptz);
        CREATE TABLE coding_task_package(package_id uuid PRIMARY KEY, created_at timestamptz);
        CREATE TABLE java_repair_candidate(job_id uuid PRIMARY KEY REFERENCES investigation_job(job_id));
        CREATE TABLE patch_validation(job_id uuid, run_id uuid NOT NULL, created_at timestamptz);
        CREATE TABLE patch_validation_history(job_id uuid, run_id uuid NOT NULL, archived_at timestamptz);
        INSERT INTO incident VALUES ('{second}',1,1),('{first}',1,1);
        INSERT INTO investigation_job VALUES ('{first}',NULL,'2025-01-01'),
            ('{second}','{first}','2025-01-01'),('{third}','{first}','2025-01-01');
        INSERT INTO coding_task_package VALUES ('{first}','2025-01-01');
        INSERT INTO java_repair_candidate VALUES ('{second}');
        INSERT INTO patch_validation VALUES ('{first}','{second}','2025-01-02');
        INSERT INTO patch_validation_history VALUES ('{first}','{first}','2025-01-01');
    """)
    sql(f"""
        CREATE TABLE snapshot_run_evidence(run_id uuid, created_at timestamptz);
        CREATE TABLE snapshot_observation(run_id uuid, observed_second bigint, observed_nano int);
        INSERT INTO snapshot_run_evidence VALUES ('{first}','2025-01-01'),('{second}','2025-01-01');
        INSERT INTO snapshot_observation VALUES ('{second}',1,2),('{third}',1,1);
    """, "snapshots")
    migrate("incident-manager", "V26__operational_identifiers.sql", "incidents")
    migrate("snapshot-service", "V7__execution_operational_ids.sql", "snapshots")
    check(sql("SELECT operational_id FROM incident ORDER BY incident_id"), "INC000000001\nINC000000002")
    check(sql("SELECT operational_id FROM investigation_job ORDER BY job_id"),
          "INV000000001\nCOD000000001\nCOD000000002")
    check(sql("SELECT operational_id FROM coding_task_package"), "PKG000000001")
    check(sql("SELECT operational_id FROM java_repair_candidate"), "REP000000001")
    check(sql("SELECT operational_id FROM validation_operational_id ORDER BY run_id"), "VAL000000001\nVAL000000002")
    check(sql("SELECT operational_id FROM execution_operational_id ORDER BY run_id", "snapshots"),
          "RUN000000003\nRUN000000002\nRUN000000001")
    check(sql(f"""
        INSERT INTO patch_validation_history VALUES ('{first}','{second}','2025-01-03');
        UPDATE patch_validation SET run_id='{third}';
        SELECT operational_id FROM validation_operational_id ORDER BY run_id;
    """), "VAL000000001\nVAL000000002\nVAL000000003")

    for database, table in (("incidents", "incident"), ("incidents", "validation_operational_id"),
                            ("snapshots", "execution_operational_id")):
        sql(f"""
            DO $$ BEGIN
                BEGIN
                    UPDATE {table} SET operational_id='NEW000000001';
                    RAISE EXCEPTION 'Update should have failed';
                EXCEPTION WHEN check_violation THEN NULL;
                END;
            END $$;
        """, database)

    # The UUID is a revalidation idempotency key scoped to the candidate.
    check(sql(f"""INSERT INTO patch_validation VALUES ('{second}','{third}','2025-01-04');
        SELECT count(DISTINCT operational_id) FROM validation_operational_id WHERE run_id='{third}';
    """), "2")

    def register(number):
        return sql(f"""INSERT INTO execution_operational_id(run_id) VALUES ('{UUID(int=number)}')
                       RETURNING operational_id;""", "snapshots")

    with ThreadPoolExecutor(max_workers=8) as pool:
        allocated = set(pool.map(register, range(10, 26)))
    check(allocated, {f"RUN{n:09}" for n in range(4, 20)})
    check(sql(f"""BEGIN;
        INSERT INTO incident VALUES ('{third}',1,3) RETURNING operational_id;
        ROLLBACK;
        INSERT INTO incident VALUES ('{third}',1,3) RETURNING operational_id;
    """), "INC000000003\nINC000000004")
    check(sql(f"""SELECT setval('operational_incident_seq',1000000000,false);
        INSERT INTO incident VALUES ('{UUID(int=4)}',1,4) RETURNING operational_id;
    """), "1000000000\nINC1000000000")

    stack.compose("restart", "postgres", timeout=60)
    stack.compose("up", "-d", "--wait", "--wait-timeout", "60", "postgres", timeout=90)
    check(sql(f"SELECT operational_id FROM incident WHERE incident_id='{third}'"), "INC000000004")
    check(sql(f"INSERT INTO incident VALUES ('{UUID(int=5)}',1,5) RETURNING operational_id"), "INC1000000001")
    check(register(26), "RUN000000020")
    check(sql(f"""INSERT INTO snapshot_observation VALUES ('{UUID(int=27)}',2,3);
        INSERT INTO snapshot_run_evidence VALUES ('{UUID(int=27)}','2025-01-01');
        SELECT operational_id FROM execution_operational_id WHERE run_id='{UUID(int=27)}';
    """, "snapshots"), "RUN000000021")


def main():
    project = "ngwi-test-" + secrets.token_hex(5)
    state = ROOT / ".local" / project
    state.parent.mkdir(mode=0o700, exist_ok=True)
    stack = Stack(state, project, isolated=True)
    with (state.parent / "dev.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        stack.setup(create=True)
        try:
            stack.compose("up", "-d", "--wait", "--wait-timeout", "60", "postgres", timeout=90)
            stack.prepare_incident_database()
            run(stack)
        finally:
            stack.down()
    print("C18 PostgreSQL backfill, concurrency, immutability, rollback and restart passed")


if __name__ == "__main__":
    main()
