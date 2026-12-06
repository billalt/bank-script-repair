ALTER TABLE snapshot_outbox DROP CONSTRAINT snapshot_outbox_topic_check;
ALTER TABLE snapshot_outbox ADD CONSTRAINT snapshot_outbox_topic_check
    CHECK (topic IN ('ngwi.snapshot.stored.v1', 'ngwi.snapshot.failure-stored.v1', 'ngwi.snapshot.failure-stored.v2'));
