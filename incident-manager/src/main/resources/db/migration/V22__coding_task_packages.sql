CREATE TABLE coding_task_package (
    package_id uuid PRIMARY KEY,
    coding_job uuid NOT NULL UNIQUE REFERENCES investigation_job(job_id),
    investigation_id uuid NOT NULL REFERENCES investigation_job(job_id),
    package_digest char(64) NOT NULL CHECK (package_digest ~ '^[0-9a-f]{64}$'),
    manifest jsonb NOT NULL CHECK (octet_length(manifest::text) <= 98304),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
