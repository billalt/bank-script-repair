-- Display identifiers are outside all UUID-based pins, digests and wire contracts.
CREATE FUNCTION format_operational_id(prefix text, number bigint) RETURNS text
LANGUAGE sql IMMUTABLE STRICT AS $$
    SELECT prefix || lpad(number::text, greatest(9, length(number::text)), '0')
$$;

CREATE FUNCTION protect_operational_id() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.operational_id IS DISTINCT FROM OLD.operational_id THEN
        RAISE EXCEPTION 'Operational identifiers are immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END
$$;

CREATE FUNCTION assign_operational_id() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.operational_id := format_operational_id(TG_ARGV[0], nextval(TG_ARGV[1]::regclass));
    RETURN NEW;
END
$$;

CREATE SEQUENCE operational_incident_seq AS bigint NO CYCLE;
ALTER TABLE incident ADD COLUMN operational_id text;
WITH ordered AS (
    SELECT incident_id, row_number() OVER (ORDER BY first_second, first_nano, incident_id) AS number FROM incident
)
UPDATE incident t SET operational_id = format_operational_id('INC', o.number)
FROM ordered o WHERE t.incident_id=o.incident_id;
SELECT setval('operational_incident_seq', count(*)+1, false) FROM incident;
ALTER TABLE incident ALTER COLUMN operational_id SET NOT NULL, ADD UNIQUE (operational_id);
CREATE TRIGGER assign_operational_id BEFORE INSERT ON incident
    FOR EACH ROW EXECUTE FUNCTION assign_operational_id('INC', 'operational_incident_seq');
CREATE TRIGGER protect_operational_id BEFORE UPDATE OF operational_id ON incident
    FOR EACH ROW EXECUTE FUNCTION protect_operational_id();

CREATE SEQUENCE operational_package_seq AS bigint NO CYCLE;
ALTER TABLE coding_task_package ADD COLUMN operational_id text;
WITH ordered AS (
    SELECT package_id, row_number() OVER (ORDER BY created_at, package_id) AS number FROM coding_task_package
)
UPDATE coding_task_package t SET operational_id = format_operational_id('PKG', o.number)
FROM ordered o WHERE t.package_id=o.package_id;
SELECT setval('operational_package_seq', count(*)+1, false) FROM coding_task_package;
ALTER TABLE coding_task_package ALTER COLUMN operational_id SET NOT NULL, ADD UNIQUE (operational_id);
CREATE TRIGGER assign_operational_id BEFORE INSERT ON coding_task_package
    FOR EACH ROW EXECUTE FUNCTION assign_operational_id('PKG', 'operational_package_seq');
CREATE TRIGGER protect_operational_id BEFORE UPDATE OF operational_id ON coding_task_package
    FOR EACH ROW EXECUTE FUNCTION protect_operational_id();

CREATE SEQUENCE operational_candidate_seq AS bigint NO CYCLE;
ALTER TABLE java_repair_candidate ADD COLUMN operational_id text;
WITH ordered AS (
    SELECT c.job_id, row_number() OVER (ORDER BY j.created_at, c.job_id) AS number FROM java_repair_candidate c JOIN investigation_job j USING(job_id)
)
UPDATE java_repair_candidate t SET operational_id = format_operational_id('REP', o.number)
FROM ordered o WHERE t.job_id=o.job_id;
SELECT setval('operational_candidate_seq', count(*)+1, false) FROM java_repair_candidate;
ALTER TABLE java_repair_candidate ALTER COLUMN operational_id SET NOT NULL, ADD UNIQUE (operational_id);
CREATE TRIGGER assign_operational_id BEFORE INSERT ON java_repair_candidate
    FOR EACH ROW EXECUTE FUNCTION assign_operational_id('REP', 'operational_candidate_seq');
CREATE TRIGGER protect_operational_id BEFORE UPDATE OF operational_id ON java_repair_candidate
    FOR EACH ROW EXECUTE FUNCTION protect_operational_id();

CREATE SEQUENCE operational_investigation_seq AS bigint NO CYCLE;
CREATE SEQUENCE operational_coding_seq AS bigint NO CYCLE;
ALTER TABLE investigation_job ADD COLUMN operational_id text;
WITH ordered AS (
    SELECT job_id, parent_investigation IS NULL AS investigation,
        row_number() OVER (PARTITION BY (parent_investigation IS NULL) ORDER BY created_at, job_id) AS number
    FROM investigation_job
)
UPDATE investigation_job j SET operational_id = format_operational_id(
    CASE WHEN o.investigation THEN 'INV' ELSE 'COD' END, o.number)
FROM ordered o WHERE j.job_id=o.job_id;
SELECT setval('operational_investigation_seq', count(*) FILTER (WHERE parent_investigation IS NULL)+1, false),
       setval('operational_coding_seq', count(*) FILTER (WHERE parent_investigation IS NOT NULL)+1, false)
FROM investigation_job;
ALTER TABLE investigation_job ALTER COLUMN operational_id SET NOT NULL, ADD UNIQUE (operational_id);
CREATE FUNCTION assign_job_operational_id() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.parent_investigation IS NULL THEN
        NEW.operational_id := format_operational_id('INV', nextval('operational_investigation_seq'));
    ELSE
        NEW.operational_id := format_operational_id('COD', nextval('operational_coding_seq'));
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER assign_operational_id BEFORE INSERT ON investigation_job
    FOR EACH ROW EXECUTE FUNCTION assign_job_operational_id();
CREATE TRIGGER protect_operational_id BEFORE UPDATE OF operational_id ON investigation_job
    FOR EACH ROW EXECUTE FUNCTION protect_operational_id();
ALTER TABLE investigation_job ADD CHECK (
    (parent_investigation IS NULL AND operational_id ~ '^INV[0-9]{9,19}$')
    OR (parent_investigation IS NOT NULL AND operational_id ~ '^COD[0-9]{9,19}$'));

-- Revalidation rotates the current row's run_id. Keep the same VAL identifier when archived.
CREATE SEQUENCE operational_validation_seq AS bigint NO CYCLE;
CREATE TABLE validation_operational_id (
    job_id uuid NOT NULL,
    run_id uuid NOT NULL,
    operational_id text NOT NULL UNIQUE,
    PRIMARY KEY (job_id,run_id)
);
WITH merged AS (
    SELECT job_id, run_id, created_at AS stamp FROM patch_validation
    UNION ALL
    SELECT job_id, run_id, archived_at FROM patch_validation_history
), ordered AS (
    SELECT job_id, run_id, row_number() OVER (ORDER BY min(stamp),run_id,job_id) AS number
    FROM merged GROUP BY job_id,run_id
)
INSERT INTO validation_operational_id (job_id,run_id,operational_id)
SELECT job_id,run_id,format_operational_id('VAL',number) FROM ordered;
SELECT setval('operational_validation_seq', count(*)+1, false) FROM validation_operational_id;
ALTER TABLE patch_validation ADD FOREIGN KEY (job_id,run_id) REFERENCES validation_operational_id(job_id,run_id);
ALTER TABLE patch_validation_history ADD FOREIGN KEY (job_id,run_id) REFERENCES validation_operational_id(job_id,run_id);

CREATE FUNCTION register_validation_operational_id() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' OR (NEW.job_id,NEW.run_id) IS DISTINCT FROM (OLD.job_id,OLD.run_id) THEN
        IF NOT EXISTS (SELECT 1 FROM validation_operational_id WHERE job_id=NEW.job_id AND run_id=NEW.run_id) THEN
            INSERT INTO validation_operational_id(job_id,run_id) VALUES (NEW.job_id,NEW.run_id) ON CONFLICT (job_id,run_id) DO NOTHING;
        END IF;
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER register_operational_id BEFORE INSERT OR UPDATE OF job_id,run_id ON patch_validation
    FOR EACH ROW EXECUTE FUNCTION register_validation_operational_id();
CREATE TRIGGER register_operational_id BEFORE INSERT ON patch_validation_history
    FOR EACH ROW EXECUTE FUNCTION register_validation_operational_id();

CREATE TRIGGER assign_operational_id BEFORE INSERT ON validation_operational_id
    FOR EACH ROW EXECUTE FUNCTION assign_operational_id('VAL', 'operational_validation_seq');
CREATE FUNCTION protect_validation_identity() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Validation identifiers are immutable' USING ERRCODE = '23514';
END
$$;
CREATE TRIGGER protect_validation_identity BEFORE UPDATE OR DELETE ON validation_operational_id
    FOR EACH ROW EXECUTE FUNCTION protect_validation_identity();
