"""Run the focused persisted-report test in its own managed PostgreSQL project."""

import fcntl
from pathlib import Path
import secrets

from dev import ROOT, Stack


def main():
    project="ngwi-test-"+secrets.token_hex(5)
    state=ROOT/".local"/project
    state.parent.mkdir(mode=0o700,exist_ok=True)
    stack=Stack(state,project,isolated=True)
    stack.normalized_failures=False
    with (state.parent/"dev.lock").open("a") as lock:
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        stack.setup(create=True)
        try:
            stack.compose("up","-d","--wait","--wait-timeout","60","postgres",timeout=180)
            stack.prepare_incident_database()
            evidence=state/"report-test-evidence"
            (evidence/"blobs").mkdir(mode=0o700,parents=True)
            (evidence/"manifests").mkdir(mode=0o700)
            catalog=evidence/"release.tsv"
            catalog.write_text("")
            env=stack.incident_environment()
            env.update(C16_ISOLATED_TEST_DB="true",INCIDENT_REPORTING_ENABLED="true",
                       INCIDENT_INVESTIGATION_OPERATOR_TOKEN=secrets.token_hex(24),
                       INCIDENT_KAFKA_ENABLED="false",INCIDENT_DIAGNOSIS_ENABLED="false",
                       INCIDENT_WORKFLOW_AUTOMATIC="false",
                       INCIDENT_INVESTIGATION_ENABLED="false",INCIDENT_JAVA_REPAIR_ENABLED="false",
                       INCIDENT_VALIDATION_ENABLED="false",INCIDENT_REVIEW_ENABLED="false",
                       INCIDENT_KNOWLEDGE_ENABLED="false",FAILURE_RELEASE_CATALOG=str(catalog),
                       FAILURE_SOURCE_MANIFESTS=str(evidence/"manifests"),
                       INCIDENT_INVESTIGATION_BLOBS=str(evidence/"blobs"))
            stack.cmd(["./mvnw","-B","-pl","incident-manager","-am","-Pdocker-it",
                       "-Dit.test=IncidentReportingIT","-Dfailsafe.failIfNoSpecifiedTests=false","verify"],
                      env=env,timeout=180)
            print("C16 Incident Manager reporting integration passed")
        finally:
            stack.down()


if __name__=="__main__":
    main()
