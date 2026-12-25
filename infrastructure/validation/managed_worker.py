"""Run the installed validation profiles on the existing fenced queue."""

import argparse
import json
import os
from pathlib import Path
import re
from time import sleep
import uuid

from repair_worker import telemetry

import accounts_validation
import transactions_validation
from managed_transport import ValidationApiError, request
from worker import ROOT, validate as validate_legacy



def validate(candidate, profile, options, progress=None):
    if profile == "ACCOUNTS":
        return accounts_validation.validate(candidate, options, progress)
    if profile == "TRANSACTIONS":
        return transactions_validation.validate(candidate, options, progress)
    return validate_legacy(candidate, profile, options, progress)


def validate_one(options, token):
    job = request(options.port, token, "claim")
    if job is None:
        return None
    candidate = job["candidate"]
    job_id = str(uuid.UUID(candidate["job"]))
    with telemetry.span("validation.run", link=telemetry.anchor("candidate", job_id),
                        entity=job_id) as validation_span:
        def progress(stage):
            request(options.port, token, job_id + "/progress", {"key": job["key"], "stage": stage})

        report = validate(candidate, job["profile"], options, progress)
        for attempt in range(3):
            try:
                result = request(options.port, token, job_id + "/finish", {"key": job["key"], "report": report})
                break
            except ValidationApiError as error:
                if not error.retryable or attempt == 2:
                    raise
                sleep(.5)
        validation_span.operational_id = result.get("operationalId")
        validation_span.outcome = "ok" if result["state"] == "PASSED" else "failed"
        print(json.dumps({"job": job_id, "state": result["state"], **report}), flush=True)
        return result


def run(options, token):
    deferred = False
    while True:
        try:
            result = validate_one(options, token)
        except ValidationApiError as error:
            if options.once or not (error.retryable or error.status == 409):
                raise
            if not deferred:
                print(f"Validation polling deferred (API status {error.status})", flush=True)
            deferred = True
            sleep(2)
            continue
        deferred = False
        if options.once:
            return
        if result is None:
            sleep(2)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=ROOT)
    parser.add_argument("--manifests", type=Path, required=True)
    parser.add_argument("--repository", default="bank-script-repair")
    parser.add_argument("--port", type=int, default=8083)
    parser.add_argument("--bank-image", default="c12-mock-bank:local")
    parser.add_argument("--java-image", default="c12-java:local")
    parser.add_argument("--seconds", type=int, default=250, choices=range(1, 301), metavar="1..300")
    parser.add_argument("--once", action="store_true")
    options = parser.parse_args()
    options.repo = options.repo.resolve(strict=True)
    token = os.environ["INCIDENT_VALIDATION_WORKER_TOKEN"]
    if not re.fullmatch(r"[A-Za-z0-9_-]{32,256}", token):
        parser.error("Invalid validation worker token")
    run(options, token)


if __name__ == "__main__":
    main()
