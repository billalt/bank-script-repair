DROP INDEX java_repair_per_investigation;
CREATE UNIQUE INDEX java_repair_initial_per_investigation ON investigation_job(parent_investigation)
    WHERE parent_investigation IS NOT NULL AND manual_parent IS NULL AND retry_of IS NULL;
