CREATE TABLE repair_job (
    job_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    diagnosis_id uuid NOT NULL UNIQUE REFERENCES diagnosis_job,
    bank_id varchar(64) NOT NULL,
    input_digest text NOT NULL CHECK (input_digest ~ '^[a-f0-9]{64}$'),
    policy_digest text NOT NULL CHECK (policy_digest ~ '^[a-f0-9]{64}$'),
    model text NOT NULL CHECK (model IN ('gpt-6.2-sol','gpt-5.4-mini')),
    state text NOT NULL DEFAULT 'QUEUED'
        CHECK (state IN ('QUEUED','RUNNING','RETRY_WAIT','PROPOSED','ABSTAINED','BLOCKED','CANCELLED','EXPIRED')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    available_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    lease_until timestamptz,
    attempt_until timestamptz,
    claim_key uuid,
    fence bigint CHECK (fence > 0),
    claims integer NOT NULL DEFAULT 0 CHECK (claims BETWEEN 0 AND 4),
    view_digest text CHECK (view_digest ~ '^[a-f0-9]{64}$'),
    assessment jsonb CHECK (octet_length(assessment::text) <= 4096),
    suggestion jsonb CHECK (octet_length(suggestion::text) <= 1024),
    terminal_reason text CHECK (length(terminal_reason) <= 40),
    CHECK ((state = 'RUNNING') = (lease_until IS NOT NULL)),
    CHECK (state <> 'RUNNING' OR claim_key IS NOT NULL)
);
CREATE INDEX repair_ready ON repair_job (available_at, created_at) WHERE state IN ('QUEUED','RETRY_WAIT');
CREATE INDEX repair_leases ON repair_job (lease_until) WHERE state = 'RUNNING';
CREATE INDEX repair_bank_backlog ON repair_job (bank_id) WHERE state IN ('QUEUED','RETRY_WAIT','RUNNING');
CREATE TABLE repair_bank_gate (bank_id varchar(64) PRIMARY KEY);

ALTER TABLE artifact_work_slot ADD COLUMN repair_id uuid UNIQUE REFERENCES repair_job,
    ADD CHECK (job_id IS NULL OR repair_id IS NULL);

-- One short lock serializes reservations across every worker and Incident Manager replica.
CREATE TABLE repair_quota (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    settings text NOT NULL
);

CREATE TABLE repair_send (
    ticket uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    job_id uuid NOT NULL REFERENCES repair_job,
    fence bigint NOT NULL CHECK (fence > 0),
    stage text NOT NULL CHECK (stage IN ('ROOT','PATCH')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    input_cap integer NOT NULL CHECK (input_cap BETWEEN 1 AND 16000),
    output_cap integer NOT NULL CHECK (output_cap IN (1000,2000)),
    cost_micro bigint NOT NULL CHECK (cost_micro > 0),
    settled_at timestamptz,
    result_digest text CHECK (result_digest ~ '^[a-f0-9]{64}$'),
    outcome text CHECK (length(outcome) <= 40),
    request_id text CHECK (length(request_id) <= 100),
    input_used integer CHECK (input_used >= 0),
    output_used integer CHECK (output_used >= 0)
);
CREATE INDEX repair_send_time ON repair_send (created_at);
CREATE INDEX repair_send_job ON repair_send (job_id,stage);

CREATE TABLE repair_proposal (
    job_id uuid PRIMARY KEY REFERENCES repair_job,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    fence bigint NOT NULL,
    source_sha256 text NOT NULL CHECK (source_sha256 ~ '^[a-f0-9]{64}$'),
    patch_sha256 text NOT NULL CHECK (patch_sha256 ~ '^[a-f0-9]{64}$'),
    diff text NOT NULL CHECK (octet_length(diff) BETWEEN 1 AND 8192)
);
