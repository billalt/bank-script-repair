CREATE TABLE snapshot_outbox (
    event_id varchar(96) PRIMARY KEY,
    topic varchar(64) NOT NULL CHECK (topic IN ('ngwi.snapshot.stored.v1', 'ngwi.snapshot.failure-stored.v1')),
    bank_id varchar(64) NOT NULL,
    run_id uuid NOT NULL,
    observation_no integer NOT NULL,
    payload jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    sent_at timestamptz,
    FOREIGN KEY (run_id, observation_no) REFERENCES snapshot_observation (run_id, observation_no)
);

CREATE INDEX snapshot_outbox_pending_idx ON snapshot_outbox (created_at, event_id) WHERE sent_at IS NULL;
