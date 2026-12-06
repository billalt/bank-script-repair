ALTER TABLE snapshot_observation ADD COLUMN failure_context jsonb
    CHECK (failure_context IS NULL OR (outcome = 'FAILURE' AND octet_length(failure_context::text) <= 1024));

ALTER TABLE snapshot_outbox DROP CONSTRAINT snapshot_outbox_topic_check;
ALTER TABLE snapshot_outbox ADD CONSTRAINT snapshot_outbox_topic_check
    CHECK (topic IN ('ngwi.snapshot.stored.v1', 'ngwi.snapshot.failure-stored.v1',
                     'ngwi.snapshot.failure-stored.v2', 'ngwi.snapshot.failure-stored.v3'));
