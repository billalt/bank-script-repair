-- The local PostgreSQL administrator installs the extension before Flyway runs.
CREATE TABLE repair_knowledge (
    candidate_id uuid NOT NULL REFERENCES patch_review(job_id) ON DELETE CASCADE,
    model text NOT NULL,
    revision text NOT NULL,
    approved_run uuid NOT NULL,
    candidate_hash varchar(64) NOT NULL,
    incident_id uuid NOT NULL REFERENCES incident(incident_id),
    document jsonb NOT NULL CHECK (octet_length(document::text) <= 8192),
    embedding vector(384) NOT NULL CHECK (vector_norm(embedding) > 0),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (candidate_id, model, revision)
);

-- Approved candidate, latest passed run, parent findings and current activation must still agree.
CREATE VIEW eligible_repair_knowledge AS
SELECT c.job_id, i.incident_id, i.bank_id, i.operation,
       coalesce(j.pin->'classification'->>'category', 'UNKNOWN') AS category,
       j.pin->'anchor'->'run'->>'artifactDigest' AS artifact,
       c.candidate, p.result AS findings, a.run_id, a.candidate_hash, a.decided_at, a.validation_report
FROM patch_review a
JOIN patch_validation v USING (job_id)
JOIN java_repair_candidate c USING (job_id)
JOIN investigation_job j USING (job_id)
JOIN investigation_job p ON p.job_id=j.parent_investigation
JOIN incident i ON i.incident_id=j.incident_id
JOIN script_registration s ON (s.bank_id,s.script_version)=(i.bank_id,i.script_version)
JOIN script_activation sa ON (sa.bank_id,sa.script_version,sa.epoch)=(s.bank_id,s.script_version,s.epoch)
WHERE a.decision='APPROVE' AND v.state='PASSED' AND v.report->>'code'='OK'
  AND a.run_id=v.run_id AND a.validation_report=v.report AND a.candidate_hash=v.candidate_hash
  AND a.candidate_hash=encode(sha256(convert_to(c.candidate::text,'UTF8')),'hex')
  AND a.diff_sha=c.candidate->>'diffSha256'
  AND a.source_commit=c.candidate->'source'->>'commit'
  AND j.state='COMPLETED' AND p.state='COMPLETED' AND p.result->>'disposition'='FINDINGS'
  AND p.incident_id=i.incident_id AND c.candidate->>'incident'=i.incident_id::text
  AND c.candidate->>'investigation'=p.job_id::text
  AND s.state='ACTIVE' AND s.epoch=i.epoch AND a.activation_epoch=i.epoch
  AND c.candidate->>'epoch'=i.epoch::text
  AND sa.artifact_digest=j.pin->'anchor'->'run'->>'artifactDigest'
  AND i.state IN ('OPEN','NEEDS_REVIEW','RESOLVED');

-- Store the selection, including empty results, so a recovered job doesn't do another vector search.
CREATE TABLE investigation_knowledge_context (
    job_id uuid PRIMARY KEY REFERENCES investigation_job(job_id) ON DELETE CASCADE,
    model text NOT NULL,
    revision text NOT NULL,
    matches jsonb NOT NULL CHECK (jsonb_typeof(matches)='array' AND jsonb_array_length(matches) <= 5)
);
