ALTER TABLE investigation_job ADD COLUMN manual_parent uuid REFERENCES investigation_job(job_id);
DROP INDEX java_repair_per_investigation;
CREATE UNIQUE INDEX java_repair_per_investigation ON investigation_job(parent_investigation)
    WHERE parent_investigation IS NOT NULL AND manual_parent IS NULL;

ALTER TABLE patch_validation ADD COLUMN run_id uuid NOT NULL DEFAULT gen_random_uuid();
ALTER TABLE patch_validation ADD COLUMN progress jsonb NOT NULL DEFAULT '[]'::jsonb;
ALTER TABLE patch_validation ADD COLUMN previous_run_id uuid;
ALTER TABLE patch_validation ADD COLUMN candidate_hash varchar(64);
UPDATE patch_validation v SET candidate_hash=encode(sha256(convert_to(c.candidate::text,'UTF8')),'hex')
    FROM java_repair_candidate c WHERE c.job_id=v.job_id;
ALTER TABLE patch_validation ALTER COLUMN candidate_hash SET NOT NULL;

CREATE TABLE patch_validation_history (
    job_id uuid NOT NULL REFERENCES patch_validation(job_id) ON DELETE CASCADE,
    run_id uuid NOT NULL,
    previous_run_id uuid,
    profile varchar(16) NOT NULL,
    state varchar(12) NOT NULL CHECK (state IN ('PASSED','FAILED')),
    attempt integer NOT NULL,
    claim_key uuid,
    report jsonb NOT NULL,
    archived_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (job_id, run_id)
);

CREATE TABLE patch_review (
    job_id uuid PRIMARY KEY REFERENCES patch_validation(job_id) ON DELETE CASCADE,
    decision varchar(8) NOT NULL CHECK (decision IN ('APPROVE','REJECT')),
    reviewer varchar(64) NOT NULL,
    comment varchar(500),
    decided_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    candidate_hash varchar(64) NOT NULL,
    diff_sha varchar(64) NOT NULL,
    source_commit varchar(64) NOT NULL,
    activation_epoch bigint NOT NULL,
    run_id uuid NOT NULL,
    validation_report jsonb NOT NULL,
    publication_state varchar(16) CHECK (publication_state IN ('QUEUED','RUNNING','PUBLISHED','FAILED')),
    publication_key uuid,
    publication_until timestamptz,
    branch varchar(64),
    commit_sha varchar(64),
    pr_url varchar(200),
    error varchar(32),
    CHECK ((decision='APPROVE')=(publication_state IS NOT NULL)),
    CHECK ((publication_state IS NOT DISTINCT FROM 'RUNNING')=(publication_until IS NOT NULL))
);
