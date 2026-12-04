CREATE TABLE snapshot_observation (
    run_id uuid NOT NULL,
    observation_no integer NOT NULL CHECK (observation_no BETWEEN 0 AND 15),
    bank_id varchar(64) NOT NULL,
    script_version varchar(64) NOT NULL,
    artifact_revision varchar(64) NOT NULL,
    artifact_digest varchar(64) NOT NULL CHECK (artifact_digest ~ '^[a-f0-9]{64}$'),
    operation varchar(32) NOT NULL,
    page_role varchar(32) NOT NULL,
    outcome varchar(7) NOT NULL CHECK (outcome IN ('SUCCESS', 'FAILURE')),
    observed_second bigint NOT NULL,
    observed_nano integer NOT NULL CHECK (observed_nano BETWEEN 0 AND 999999999),
    structural_sha256 varchar(64) NOT NULL CHECK (structural_sha256 ~ '^[a-f0-9]{64}$'),
    content_sha256 varchar(64) NOT NULL CHECK (content_sha256 ~ '^[a-f0-9]{64}$'),
    byte_length integer NOT NULL CHECK (byte_length BETWEEN 1 AND 131072),
    PRIMARY KEY (run_id, observation_no),
    CHECK ((operation, page_role) IN (
        ('LOGIN', 'LOGIN_FORM'), ('GET_ACCOUNTS', 'ACCOUNTS'), ('GET_TRANSACTIONS', 'TRANSACTIONS')
    ))
);

CREATE INDEX snapshot_success_baseline_idx ON snapshot_observation (
    bank_id, script_version, artifact_digest, operation, page_role,
    observed_second DESC, observed_nano DESC, run_id DESC, observation_no DESC
) WHERE outcome = 'SUCCESS';

CREATE INDEX snapshot_content_idx ON snapshot_observation (content_sha256);
