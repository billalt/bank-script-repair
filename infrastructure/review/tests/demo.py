"""Managed C13 demo with real Incident Manager, C12, PostgreSQL and a disposable local remote."""

import argparse
from contextlib import ExitStack
import difflib
import http.client
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tempfile
from time import sleep, time
import uuid

HERE = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(HERE), str(HERE.parent / "validation"), str(HERE.parent / "validation" / "tests")]
from fixtures import LOGIN, candidate
from publisher import Client, LocalPulls, PublishError, ROOT, git, publish_one
from review import ApiError
from worker import STAGES, digest, request as validation_request


def uid():
    return str(uuid.uuid4())


def sql_json(value):
    return "'" + json.dumps(value, separators=(",", ":")).replace("'", "''") + "'::jsonb"


def seed(db_query, manifests, base):
    jobs, catalog, scopes, statements = {}, set(), [], []
    for label in ("approve", "reject", "fail", "stale", "modified"):
        incident, diagnosis, parent, job, run = [uid() for _ in range(5)]
        profile, data = candidate(ROOT, manifests, base, "selector",
                                  {"job": job, "investigation": parent, "incident": incident, "epoch": 1})
        source = data["source"]
        bank = "c13-" + label
        artifact = source["bundleDigest"]
        scopes.append(bank + ":" + artifact)
        catalog.add("source\t" + "\t".join(source[k] for k in ("bundleDigest", "repository", "commit", "manifestSha256")))
        stamp = int(time()) - 60
        anchor = {"run": {"runId": run, "bankId": bank, "scriptVersion": "v1", "artifactRevision": "r1",
                          "artifactDigest": artifact}, "observationNo": 0, "observedSecond": stamp,
                  "observedNano": 0, "operation": "LOGIN", "pageRole": "LOGIN_FORM", "outcome": "FAILURE",
                  "structuralSha256": "a" * 64, "contentSha256": "b" * 64, "byteLength": 23}
        pin = {"version": 1, "incident": incident, "epoch": 1, "anchor": anchor, "baseline": None,
               "classification": None, "source": source}
        findings = {"disposition": "FINDINGS", "summary": "The synthetic login form moved.", "evidence": ["e1"]}
        action = {"tool": "INCIDENT", "arguments": {}}
        receipt = {"id": "e1", "status": "OK", "data": {"source": source}, "sourceRanges": []}
        statements.extend([
            f"INSERT INTO script_registration(bank_id,script_version,epoch,state) VALUES ('{bank}','v1',1,'ACTIVE');",
            f"INSERT INTO script_activation(bank_id,script_version,epoch,artifact_digest,artifact_revision,activated_at,v1_eligible) VALUES ('{bank}','v1',1,'{artifact}','r1',clock_timestamp()-interval '1 hour',true);",
            f"INSERT INTO incident(incident_id,bank_id,script_version,epoch,fingerprint_version,fingerprint,operation,page_role,structural_sha256,state,failure_count,first_second,first_nano,last_second,last_nano,anchor_run_id,anchor_observation_no) VALUES ('{incident}','{bank}','v1',1,1,'{digest(bank.encode())}','LOGIN','LOGIN_FORM','{'a'*64}','OPEN',1,{stamp},0,{stamp},0,'{run}',0);",
            f"INSERT INTO diagnosis_job(job_id,incident_id,generation,state,anchor_run_id,anchor_observation_no,failure_ref,baseline_state) VALUES ('{diagnosis}','{incident}',1,'COMPLETED','{run}',0,{sql_json(anchor)},'ABSENT');",
            f"INSERT INTO investigation_job(job_id,incident_id,diagnosis_id,pin,model,state,result) VALUES ('{parent}','{incident}','{diagnosis}',{sql_json(pin)},'gpt-6.2-sol','COMPLETED',{sql_json(findings)});",
            f"INSERT INTO investigation_turn(job_id,fence,step,sent_at,cost_micro,settled_at,outcome,action,receipt) VALUES ('{parent}',0,1,clock_timestamp()-interval '2 days',1,clock_timestamp()-interval '2 days','SUCCESS',{sql_json(action)},{sql_json(receipt)});",
            f"INSERT INTO investigation_job(job_id,incident_id,diagnosis_id,pin,model,state,parent_investigation) VALUES ('{job}','{incident}','{diagnosis}',{sql_json(pin)},'gpt-6.2-sol','COMPLETED','{parent}');",
            f"INSERT INTO java_repair_candidate(job_id,candidate) VALUES ('{job}',{sql_json(data)});",
        ])
        jobs[label] = job
    db_query("\n".join(statements))
    (manifests.parent / "catalog.tsv").write_text("\n".join(sorted(catalog)) + "\n")
    return jobs, ",".join(scopes)


def expect_error(code, function, *args, **kwargs):
    try:
        function(*args, **kwargs)
    except ApiError as error:
        assert error.status == code, (code, error.status)
    else:
        raise AssertionError(f"Expected HTTP {code}")


def verify(root, port, jobs, reviewer, publisher, validator, operator, query):
    review = Client(port, reviewer)
    publication = Client(port, publisher)
    # Place historical successful C12 reports through the genuine fenced worker API.
    for job in jobs.values():
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
        try:
            conn.request("POST", "/internal/v1/validation/" + job + "/submit", body='{"profile":"SELECTOR"}',
                         headers={"Authorization": "Bearer " + operator, "Content-Type": "application/json"})
            response = conn.getresponse()
            assert response.status == 200
            response.read()
        finally:
            conn.close()
    for _ in jobs:
        claim = validation_request(port, validator, "claim")
        validation_request(port, validator, claim["candidate"]["job"] + "/finish",
                           {"key": claim["key"], "report": {"code": "OK", "stage": "FAILURE", "passed": list(STAGES)}})

    def binding(job):
        detail = review.call(job)
        return {"run": detail["validation"]["run"], "candidateHash": detail["candidateHash"]}

    def decision(job, value):
        return {**binding(job), "decision": value}

    def run_validation(seconds):
        return subprocess.Popen(
            [sys.executable, "-B", str(HERE.parent / "validation/worker.py"), "--port", str(port),
             "--manifests", str(root / "manifests"), "--seconds", str(seconds), "--once"],
            env={"PATH": os.environ["PATH"], "INCIDENT_VALIDATION_WORKER_TOKEN": validator},
            stdout=subprocess.PIPE, text=True)

    good = jobs["approve"]
    detail = review.call(good)
    assert len(review.call()) == len(jobs) and detail["findings"]["disposition"] == "FINDINGS"
    assert detail["investigationEvidence"][0]["receipt"]["status"] == "OK"
    assert detail["validation"]["report"]["code"] == "OK"
    expect_error(401, publication.call, good)
    expect_error(401, review.call, "publisher/claim", method="POST")
    patch = review.call(good + "/patch", binary=True)
    original = detail["candidate"]
    assert patch.decode() == original["diff"]
    base = original["source"]["commit"]
    clone = root / "manual"
    git(root, "clone", "--no-local", "--no-checkout", "--", str(ROOT), str(clone))
    git(clone, "checkout", "--detach", base)
    git(clone, "apply", "--check", "-", data=patch)
    git(clone, "apply", "-", data=patch)
    assert digest((clone / LOGIN).read_bytes()) == original["files"][0]["candidateSha256"]
    print("Reviewed findings, receipt, validation report and exact downloaded patch.", flush=True)

    revalidation = {**binding(good), "request": uid()}
    queued = review.call(good + "/revalidate", method="POST", data=revalidation)
    assert queued["state"] == "QUEUED" and review.call(good + "/revalidate", method="POST", data=revalidation) == queued
    expect_error(409, review.call, good + "/revalidate", method="POST", data={**binding(good), "request": uid()})
    expect_error(409, review.call, good + "/decision", method="POST", data=decision(good, "APPROVE"))

    child = run_validation(240)
    try:
        saw_progress = False
        end = time() + 270
        while child.poll() is None and time() < end:
            status = review.call(good)["validation"]
            saw_progress |= status["state"] == "RUNNING" and bool(status["progress"])
            sleep(.3)
        diagnostics, _ = child.communicate(timeout=5)
        assert child.returncode == 0, diagnostics
    finally:
        if child.poll() is None:
            child.kill()
            child.wait(timeout=5)
    assert saw_progress
    reviewed = review.call(good)
    assert reviewed["validation"]["approvalEligible"] and len(reviewed["previousValidations"]) == 1
    assert reviewed["previousValidations"][0]["run"] == revalidation["run"]
    stale_decision = {"decision": "APPROVE", "run": revalidation["run"], "candidateHash": revalidation["candidateHash"]}
    expect_error(409, review.call, good + "/decision", method="POST", data=stale_decision)
    print("Real C12 revalidation passed and retained its prior report. Live progress and stale-decision guard verified.", flush=True)

    bad = jobs["fail"]
    review.call(bad + "/revalidate", method="POST", data={**binding(bad), "request": uid()})
    with run_validation(1) as child:
        child.communicate(timeout=50)
        assert child.returncode == 0
    failed = review.call(bad)
    assert failed["validation"]["state"] == "FAILED" and failed["previousValidations"][0]["state"] == "PASSED"
    expect_error(409, review.call, bad + "/decision", method="POST", data=decision(bad, "APPROVE"))
    rejected = jobs["reject"]
    reject = decision(rejected, "REJECT")
    assert review.call(rejected + "/decision", method="POST", data=reject)["decision"] == "REJECT"
    expect_error(409, review.call, rejected + "/decision", method="POST", data={**reject, "decision": "APPROVE"})
    stale = jobs["stale"]
    query("UPDATE script_registration SET state='RETIRED' WHERE bank_id='c13-stale';")
    expect_error(409, review.call, stale + "/decision", method="POST", data=decision(stale, "APPROVE"))
    changed = jobs["modified"]
    old = decision(changed, "APPROVE")
    query(f"UPDATE java_repair_candidate SET candidate=jsonb_set(candidate,'{{summary}}','\"tampered\"') WHERE job_id='{changed}';")
    expect_error(409, review.call, changed + "/decision", method="POST", data=old)
    print("Failed revalidation, rejection, stale activation and modified candidate were all blocked from approval.", flush=True)

    approve = {**decision(good, "APPROVE"), "comment": "Reviewed the synthetic test and patch"}
    accepted = review.call(good + "/decision", method="POST", data=approve)
    assert accepted == review.call(good + "/decision", method="POST", data=approve)
    assert accepted["reviewer"] == "local-eng" and accepted["publicationState"] == "QUEUED"

    remote = root / "remote.git"
    git(root, "clone", "--bare", "--no-local", "--", str(ROOT), str(remote))
    git(remote, "update-ref", "refs/heads/main", base)
    pulls_file = root / "pulls.json"

    class LoseResponse(LocalPulls):
        def open(self, *values):
            super().open(*values)
            raise PublishError("GITHUB_FAILED")

    config = {"repo": ROOT, "manifests": root / "manifests", "repository": "bank-script-repair",
              "remote": str(remote), "pulls": LoseResponse(pulls_file)}
    error = publish_one(publication, config)
    assert error["publicationState"] == "FAILED" and error["error"] == "GITHUB_FAILED"
    commit_before_retry = git(remote, "rev-parse", accepted["branch"]).decode().strip()
    assert error["commit"] == commit_before_retry
    assert review.call(good + "/publication/retry", method="POST")["publicationState"] == "QUEUED"
    config["pulls"] = LocalPulls(pulls_file)
    published = publish_one(publication, config)
    assert published["publicationState"] == "PUBLISHED" and published["commit"] == commit_before_retry
    assert len(json.loads(pulls_file.read_text())) == 1 and publish_one(publication, config) is None
    assert git(remote, "rev-parse", "main").decode().strip() == base
    assert git(ROOT, "rev-parse", "HEAD").decode().strip() == base
    print("Published once to a temporary repair branch and reconciled a lost fake-PR response on retry.", flush=True)

    # A manual edit becomes a new validation job. It does not replace the reviewed candidate or its approval.
    pinned = git(ROOT, "show", f"{base}:{LOGIN}").decode()
    variant = (clone / LOGIN).read_text().replace("final class MockBankV1Login", "// Manual demonstration\nfinal class MockBankV1Login")
    assert variant != (clone / LOGIN).read_text()
    edited = "".join(difflib.unified_diff(pinned.splitlines(keepends=True), variant.splitlines(keepends=True),
                                          fromfile="a/" + LOGIN, tofile="b/" + LOGIN))
    upload = {"request": uid(), "candidateHash": reviewed["candidateHash"], "summary": "Manual variation",
              "diff": edited, "files": [{**original["files"][0], "candidateSha256": digest(variant.encode())}]}
    manual = review.call(good + "/revision", method="POST", data=upload)
    assert manual["job"] != good and manual["state"] == "QUEUED"
    assert review.call(good + "/revision", method="POST", data=upload) == manual
    expect_error(409, review.call, manual["job"] + "/decision", method="POST", data=decision(manual["job"], "APPROVE"))
    assert review.call(good)["review"] == published
    print("Manual variation received a distinct candidate and requires fresh validation and approval.", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--postgres-container", required=True)
    parser.add_argument("--postgres-port", type=int, default=15434)
    args = parser.parse_args()
    db = "c13_demo_" + secrets.token_hex(5)
    pg = ["docker", "exec", "-i", args.postgres_container]
    operator, validator, reviewer, publisher, repair = (secrets.token_hex(24) for _ in range(5))

    def sql(text, name=db):
        return subprocess.run(pg + ["sh", "-c", 'psql -XqAt -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d ' + name],
                              input=text, text=True, capture_output=True, check=True, timeout=30).stdout.strip()

    sql("CREATE DATABASE " + db, "postgres")
    try:
        sql("CREATE EXTENSION IF NOT EXISTS vector")
        with tempfile.TemporaryDirectory(prefix="c13-demo-") as directory, ExitStack() as stack:
            root = Path(directory)
            manifests = root / "manifests"
            manifests.mkdir()
            with socket.socket() as listener:
                listener.bind(("127.0.0.1", 0))
                port = listener.getsockname()[1]
            credentials = {key: subprocess.check_output(pg + ["printenv", key], text=True).strip()
                           for key in ("POSTGRES_USER", "POSTGRES_PASSWORD")}
            # The Spring app reads the catalog at startup. Delay seed insertion until the migration is ready.
            deferred = []
            jobs, scope = seed(deferred.append, manifests, git(ROOT, "rev-parse", "HEAD").decode().strip())
            env = {"PATH": os.environ["PATH"], "INCIDENT_DB_URL": f"jdbc:postgresql://127.0.0.1:{args.postgres_port}/{db}",
                   "INCIDENT_DB_USER": credentials["POSTGRES_USER"], "INCIDENT_DB_PASSWORD": credentials["POSTGRES_PASSWORD"],
                   "INCIDENT_DIAGNOSIS_ENABLED": "true", "INCIDENT_DIAGNOSIS_READ_TOKEN": secrets.token_hex(24),
                   "INCIDENT_INVESTIGATION_ENABLED": "true", "INCIDENT_INVESTIGATION_OPERATOR_TOKEN": operator,
                   "INCIDENT_INVESTIGATION_WORKER_TOKEN": repair, "INCIDENT_INVESTIGATION_SYNTHETIC_SCOPE": scope,
                   "INCIDENT_INVESTIGATION_BLOBS": str(manifests), "INCIDENT_VALIDATION_ENABLED": "true",
                   "INCIDENT_JAVA_REPAIR_ENABLED": "true", "INCIDENT_VALIDATION_WORKER_TOKEN": validator,
                   "FAILURE_RELEASE_CATALOG": str(root / "catalog.tsv"), "FAILURE_SOURCE_MANIFESTS": str(manifests),
                   "INCIDENT_REVIEW_ENABLED": "true", "INCIDENT_REVIEW_REVIEWERS": "local-eng:" + reviewer,
                   "INCIDENT_REVIEW_PUBLISHER_TOKEN": publisher}
            logs = stack.enter_context((root / "server.log").open("w+"))
            jar = ROOT / "incident-manager/target/incident-manager-0.1.0-SNAPSHOT.jar"
            server = subprocess.Popen(["java", "-jar", str(jar), f"--server.port={port}"], env=env, stdout=logs, stderr=logs)
            stack.callback(lambda: (server.terminate(), server.wait(timeout=10)))
            for _ in range(100):
                try:
                    Client(port, reviewer).call()
                    break
                except OSError:
                    if server.poll() is not None:
                        logs.seek(0)
                        raise RuntimeError(logs.read()[-3000:])
                    sleep(.2)
            else:
                raise RuntimeError("Incident Manager startup timed out")
            sql(deferred[0])
            verify(root, port, jobs, reviewer, publisher, validator, operator, sql)
    finally:
        sql("DROP DATABASE " + db, "postgres")


if __name__ == "__main__":
    main()
