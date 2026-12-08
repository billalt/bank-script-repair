CREATE TABLE snapshot_run_evidence (
    run_id uuid PRIMARY KEY,
    manifest jsonb NOT NULL CHECK (octet_length(manifest::text) <= 65536),
    created_at timestamptz NOT NULL DEFAULT statement_timestamp()
);

ALTER TABLE snapshot_outbox ALTER COLUMN observation_no DROP NOT NULL;
ALTER TABLE snapshot_outbox ADD COLUMN evidence_run_id uuid REFERENCES snapshot_run_evidence(run_id);
ALTER TABLE snapshot_outbox DROP CONSTRAINT snapshot_outbox_topic_check;
ALTER TABLE snapshot_outbox ADD CONSTRAINT snapshot_outbox_topic_check CHECK (
    (topic IN ('ngwi.snapshot.stored.v1', 'ngwi.snapshot.failure-stored.v1',
               'ngwi.snapshot.failure-stored.v2', 'ngwi.snapshot.failure-stored.v3')
        AND observation_no IS NOT NULL AND evidence_run_id IS NULL)
    OR (topic = 'ngwi.run-evidence.stored.v1' AND observation_no IS NULL
        AND evidence_run_id IS NOT NULL AND evidence_run_id = run_id)
);
