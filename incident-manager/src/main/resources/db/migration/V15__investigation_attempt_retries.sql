DROP INDEX investigation_per_incident;

ALTER TABLE investigation_job
    ADD COLUMN retry_of uuid REFERENCES investigation_job(job_id),
    ADD COLUMN retry_request_id uuid UNIQUE;

CREATE UNIQUE INDEX investigation_initial_attempt
    ON investigation_job(incident_id)
    WHERE retry_of IS NULL AND parent_investigation IS NULL AND manual_parent IS NULL;

CREATE UNIQUE INDEX investigation_retry_once
    ON investigation_job(retry_of) WHERE retry_of IS NOT NULL;

CREATE UNIQUE INDEX investigation_one_active_attempt
    ON investigation_job(incident_id)
    WHERE parent_investigation IS NULL AND manual_parent IS NULL AND state IN ('QUEUED','RUNNING');
