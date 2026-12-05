ALTER TABLE snapshot_outbox
    ADD COLUMN claim_token uuid,
    ADD COLUMN available_at timestamptz NOT NULL DEFAULT now();

DROP INDEX snapshot_outbox_pending_idx;
CREATE INDEX snapshot_outbox_ready_idx ON snapshot_outbox (available_at, created_at, event_id)
    WHERE sent_at IS NULL;
CREATE INDEX snapshot_outbox_failure_backlog_idx ON snapshot_outbox (created_at)
    WHERE sent_at IS NULL AND topic = 'ngwi.snapshot.failure-stored.v1';
