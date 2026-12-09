CREATE TABLE investigation_job (
    job_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    incident_id uuid NOT NULL UNIQUE REFERENCES incident,
    diagnosis_id uuid NOT NULL REFERENCES diagnosis_job,
    pin jsonb NOT NULL CHECK (octet_length(pin::text) <= 8192),
    model varchar(32) NOT NULL,
    state varchar(16) NOT NULL DEFAULT 'QUEUED'
        CHECK (state IN ('QUEUED','RUNNING','COMPLETED','ABSTAINED','BLOCKED','CANCELLED','EXPIRED')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    deadline timestamptz NOT NULL DEFAULT (clock_timestamp() + interval '30 minutes'),
    lease_until timestamptz,
    claim_key uuid,
    fence bigint NOT NULL DEFAULT 0 CHECK (fence BETWEEN 0 AND 5),
    result jsonb CHECK (octet_length(result::text) <= 8192),
    reason varchar(32),
    CHECK ((state = 'RUNNING') = (lease_until IS NOT NULL)),
    CHECK (state <> 'RUNNING' OR claim_key IS NOT NULL)
);
CREATE INDEX investigation_ready ON investigation_job(created_at) WHERE state IN ('QUEUED','RUNNING');
CREATE TABLE investigation_quota (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    settings text NOT NULL
);

-- A committed send is charged even if the worker never gets its acknowledgement.
CREATE TABLE investigation_turn (
    ticket uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    job_id uuid NOT NULL REFERENCES investigation_job ON DELETE CASCADE,
    fence bigint NOT NULL,
    step integer NOT NULL CHECK (step BETWEEN 1 AND 10),
    sent_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    cost_micro integer NOT NULL CHECK (cost_micro > 0),
    settled_at timestamptz,
    outcome varchar(24),
    input_used integer,
    output_used integer,
    action jsonb CHECK (octet_length(action::text) <= 8192),
    receipt jsonb CHECK (octet_length(receipt::text) <= 8192),
    UNIQUE(job_id, step),
    CHECK (receipt IS NULL OR action IS NOT NULL)
);
CREATE INDEX investigation_send_time ON investigation_turn(sent_at);

CREATE TABLE investigation_evidence_request (
    request_id uuid PRIMARY KEY REFERENCES investigation_turn(ticket) ON DELETE CASCADE,
    job_id uuid NOT NULL REFERENCES investigation_job ON DELETE CASCADE,
    kind varchar(32) NOT NULL,
    question varchar(320) NOT NULL,
    state varchar(16) NOT NULL DEFAULT 'REQUESTED' CHECK (state = 'REQUESTED'),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
