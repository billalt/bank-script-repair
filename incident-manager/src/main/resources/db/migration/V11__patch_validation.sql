CREATE TABLE patch_validation (
    job_id uuid PRIMARY KEY REFERENCES java_repair_candidate(job_id) ON DELETE CASCADE,
    profile varchar(16) NOT NULL CHECK (profile IN ('SELECTOR', 'MULTI_FILE', 'PAGINATION')),
    state varchar(12) NOT NULL DEFAULT 'QUEUED' CHECK (state IN ('QUEUED', 'RUNNING', 'PASSED', 'FAILED')),
    attempt integer NOT NULL DEFAULT 0 CHECK (attempt BETWEEN 0 AND 2),
    claim_key uuid,
    lease_until timestamptz,
    report jsonb CHECK (octet_length(report::text) <= 4096),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK ((state = 'RUNNING') = (lease_until IS NOT NULL)),
    CHECK ((state IN ('PASSED', 'FAILED')) = (report IS NOT NULL))
);
