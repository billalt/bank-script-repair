ALTER TABLE investigation_job ADD COLUMN parent_investigation uuid REFERENCES investigation_job(job_id);
ALTER TABLE investigation_job DROP CONSTRAINT investigation_job_incident_id_key;
CREATE UNIQUE INDEX investigation_per_incident ON investigation_job(incident_id) WHERE parent_investigation IS NULL;
CREATE UNIQUE INDEX java_repair_per_investigation ON investigation_job(parent_investigation)
    WHERE parent_investigation IS NOT NULL;

CREATE TABLE java_repair_candidate (
    job_id uuid PRIMARY KEY REFERENCES investigation_job ON DELETE CASCADE,
    candidate jsonb NOT NULL CHECK (octet_length(candidate::text) <= 65536)
);
