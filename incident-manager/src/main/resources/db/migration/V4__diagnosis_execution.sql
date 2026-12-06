ALTER TABLE diagnosis_job
    ADD COLUMN failure_ref jsonb,
    ADD COLUMN baseline_ref jsonb,
    ADD COLUMN baseline_state varchar(12) NOT NULL DEFAULT 'PENDING' CHECK (baseline_state IN ('PENDING','FOUND','ABSENT')),
    ADD COLUMN notified_at timestamptz,
    ADD COLUMN lease_until timestamptz,
    ADD COLUMN retry_count integer NOT NULL DEFAULT 0 CHECK (retry_count BETWEEN 0 AND 5),
    ADD COLUMN completed_at timestamptz,
    ADD COLUMN result jsonb,
    ADD CHECK ((baseline_state = 'FOUND') = (baseline_ref IS NOT NULL)),
    ADD CHECK ((completed_at IS NULL) = (result IS NULL)),
    ADD CHECK (failure_ref IS NULL OR octet_length(failure_ref::text) <= 2048),
    ADD CHECK (baseline_ref IS NULL OR octet_length(baseline_ref::text) <= 2048),
    ADD CHECK (result IS NULL OR octet_length(result::text) <= 1024);

UPDATE diagnosis_job j
SET failure_ref = jsonb_build_object(
    'run', jsonb_build_object('runId', e.run_id, 'bankId', i.bank_id, 'scriptVersion', i.script_version,
                              'artifactRevision', a.artifact_revision, 'artifactDigest', a.artifact_digest),
    'observationNo', e.observation_no, 'observedSecond', e.observed_second, 'observedNano', e.observed_nano,
    'operation', i.operation, 'pageRole', i.page_role, 'outcome', 'FAILURE',
    'structuralSha256', i.structural_sha256, 'contentSha256', e.content_sha256, 'byteLength', e.byte_length)
FROM incident i
JOIN script_activation a USING (bank_id, script_version, epoch)
JOIN incident_evidence e USING (incident_id)
WHERE j.incident_id = i.incident_id AND e.run_id = j.anchor_run_id
  AND e.observation_no = j.anchor_observation_no;

CREATE INDEX diagnosis_job_recovery ON diagnosis_job (lease_until, job_id)
    WHERE lease_until IS NOT NULL AND state IN ('RUNNING','RECONCILING');
