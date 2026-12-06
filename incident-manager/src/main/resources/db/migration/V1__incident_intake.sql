CREATE TABLE script_registration (
    bank_id varchar(64) NOT NULL,
    script_version varchar(64) NOT NULL,
    epoch bigint NOT NULL DEFAULT 0 CHECK (epoch >= 0),
    state varchar(16) NOT NULL DEFAULT 'RETIRED' CHECK (state IN ('ACTIVE', 'TRANSITIONING', 'RETIRED')),
    pending_change uuid,
    PRIMARY KEY (bank_id, script_version),
    CHECK ((state = 'TRANSITIONING') = (pending_change IS NOT NULL))
);

CREATE TABLE activation_change (
    change_id uuid PRIMARY KEY,
    bank_id varchar(64) NOT NULL,
    script_version varchar(64) NOT NULL,
    from_epoch bigint NOT NULL CHECK (from_epoch >= 0),
    target_digest varchar(64) CHECK (target_digest ~ '^[a-f0-9]{64}$'),
    target_revision varchar(64),
    started_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    started_by name NOT NULL DEFAULT session_user,
    confirmed_at timestamptz,
    confirmed_by name,
    cancelled_at timestamptz,
    cancelled_by name,
    FOREIGN KEY (bank_id, script_version) REFERENCES script_registration,
    CHECK ((target_digest IS NULL) = (target_revision IS NULL)),
    CHECK ((confirmed_at IS NULL) = (confirmed_by IS NULL)),
    CHECK ((cancelled_at IS NULL) = (cancelled_by IS NULL)),
    CHECK (confirmed_at IS NULL OR cancelled_at IS NULL)
);
ALTER TABLE script_registration ADD FOREIGN KEY (pending_change) REFERENCES activation_change;

CREATE TABLE script_activation (
    bank_id varchar(64) NOT NULL,
    script_version varchar(64) NOT NULL,
    epoch bigint NOT NULL CHECK (epoch > 0),
    artifact_digest varchar(64) NOT NULL CHECK (artifact_digest ~ '^[a-f0-9]{64}$'),
    artifact_revision varchar(64) NOT NULL,
    activated_at timestamptz NOT NULL,
    retired_at timestamptz,
    v1_eligible boolean NOT NULL,
    fingerprint_version smallint NOT NULL DEFAULT 1 CHECK (fingerprint_version = 1),
    overflow_count bigint NOT NULL DEFAULT 0 CHECK (overflow_count >= 0),
    PRIMARY KEY (bank_id, script_version, epoch),
    FOREIGN KEY (bank_id, script_version) REFERENCES script_registration
);
CREATE UNIQUE INDEX one_active_script_activation ON script_activation (bank_id, script_version) WHERE retired_at IS NULL;
CREATE INDEX script_activation_history ON script_activation (bank_id, script_version, artifact_digest, artifact_revision);

CREATE TABLE incident_inbox (
    event_id varchar(96) PRIMARY KEY,
    run_id uuid NOT NULL,
    observation_no integer NOT NULL CHECK (observation_no BETWEEN 0 AND 15),
    core_digest varchar(64) NOT NULL CHECK (core_digest ~ '^[a-f0-9]{64}$'),
    source_topic varchar(249) NOT NULL,
    source_partition integer NOT NULL CHECK (source_partition >= 0),
    source_offset bigint NOT NULL CHECK (source_offset >= 0),
    received_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    expires_at timestamptz NOT NULL,
    disposition varchar(16) NOT NULL CHECK (disposition IN ('ACCEPTED','HISTORICAL','OVERFLOW')),
    UNIQUE (run_id, observation_no)
);
CREATE INDEX incident_inbox_expiry ON incident_inbox (expires_at, event_id);

CREATE TABLE incident (
    incident_id uuid PRIMARY KEY,
    bank_id varchar(64) NOT NULL,
    script_version varchar(64) NOT NULL,
    epoch bigint NOT NULL,
    fingerprint_version smallint NOT NULL CHECK (fingerprint_version = 1),
    fingerprint varchar(64) NOT NULL CHECK (fingerprint ~ '^[a-f0-9]{64}$'),
    operation varchar(32) NOT NULL,
    page_role varchar(32) NOT NULL,
    structural_sha256 varchar(64) NOT NULL,
    state varchar(16) NOT NULL CHECK (state IN ('OPEN','NEEDS_REVIEW','RESOLVED','SUPERSEDED')),
    failure_count bigint NOT NULL CHECK (failure_count > 0),
    late_count bigint NOT NULL DEFAULT 0 CHECK (late_count >= 0),
    first_second bigint NOT NULL,
    first_nano integer NOT NULL CHECK (first_nano BETWEEN 0 AND 999999999),
    last_second bigint NOT NULL,
    last_nano integer NOT NULL CHECK (last_nano BETWEEN 0 AND 999999999),
    anchor_run_id uuid NOT NULL,
    anchor_observation_no integer NOT NULL CHECK (anchor_observation_no BETWEEN 0 AND 15),
    FOREIGN KEY (bank_id, script_version, epoch) REFERENCES script_activation,
    UNIQUE (bank_id, script_version, epoch, fingerprint_version, fingerprint)
);
CREATE INDEX incident_state_seen ON incident (state, last_second DESC, last_nano DESC);

CREATE TABLE incident_evidence (
    incident_id uuid NOT NULL REFERENCES incident,
    run_id uuid NOT NULL,
    observation_no integer NOT NULL CHECK (observation_no BETWEEN 0 AND 15),
    observed_second bigint NOT NULL,
    observed_nano integer NOT NULL CHECK (observed_nano BETWEEN 0 AND 999999999),
    content_sha256 varchar(64) NOT NULL CHECK (content_sha256 ~ '^[a-f0-9]{64}$'),
    byte_length integer NOT NULL CHECK (byte_length BETWEEN 1 AND 131072),
    is_anchor boolean NOT NULL,
    expires_at timestamptz NOT NULL,
    PRIMARY KEY (incident_id, run_id, observation_no)
);
CREATE UNIQUE INDEX incident_evidence_one_anchor ON incident_evidence (incident_id) WHERE is_anchor;
CREATE INDEX incident_evidence_order ON incident_evidence (incident_id, observed_second DESC, observed_nano DESC, run_id DESC, observation_no DESC);
CREATE INDEX incident_evidence_expiry ON incident_evidence (expires_at);

CREATE TABLE diagnosis_job (
    job_id uuid PRIMARY KEY,
    incident_id uuid NOT NULL REFERENCES incident,
    generation integer NOT NULL CHECK (generation > 0),
    state varchar(16) NOT NULL CHECK (state IN ('WAITING','RUNNING','RECONCILING','COMPLETED','CANCELLED')),
    fence bigint CHECK (fence > 0),
    created_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    available_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    anchor_run_id uuid NOT NULL,
    anchor_observation_no integer NOT NULL CHECK (anchor_observation_no BETWEEN 0 AND 15),
    UNIQUE (incident_id, generation)
);
CREATE UNIQUE INDEX diagnosis_job_active ON diagnosis_job (incident_id) WHERE state IN ('WAITING','RUNNING','RECONCILING');
CREATE INDEX diagnosis_job_ready ON diagnosis_job (available_at, created_at, job_id) WHERE state = 'WAITING';

CREATE TABLE artifact_work_slot (
    artifact_digest varchar(64) PRIMARY KEY CHECK (artifact_digest ~ '^[a-f0-9]{64}$'),
    job_id uuid UNIQUE REFERENCES diagnosis_job,
    fence bigint NOT NULL DEFAULT 0 CHECK (fence >= 0)
);

CREATE TABLE incident_outbox (
    event_id varchar(96) PRIMARY KEY,
    job_id uuid NOT NULL REFERENCES diagnosis_job,
    artifact_digest varchar(64) NOT NULL CHECK (artifact_digest ~ '^[a-f0-9]{64}$'),
    payload jsonb NOT NULL,
    claim_token uuid,
    created_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    available_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    sent_at timestamptz
);
CREATE INDEX incident_outbox_ready ON incident_outbox (available_at, created_at, event_id) WHERE sent_at IS NULL;
