CREATE SEQUENCE operational_execution_seq AS bigint NO CYCLE;
CREATE FUNCTION format_execution_id(number bigint) RETURNS text LANGUAGE sql IMMUTABLE STRICT AS $$
    SELECT 'RUN' || lpad(number::text, greatest(9, length(number::text)), '0')
$$;
CREATE TABLE execution_operational_id (
    run_id uuid PRIMARY KEY,
    operational_id text NOT NULL UNIQUE DEFAULT format_execution_id(nextval('operational_execution_seq'))
);
WITH known AS (
    SELECT run_id, extract(epoch FROM created_at) AS stamp FROM snapshot_run_evidence
    UNION ALL
    SELECT run_id, observed_second + observed_nano / 1000000000::numeric
    FROM snapshot_observation
), ordered AS (
    SELECT run_id,row_number() OVER (ORDER BY min(stamp),run_id) AS number FROM known GROUP BY run_id
)
INSERT INTO execution_operational_id(run_id,operational_id)
SELECT run_id,format_execution_id(number) FROM ordered;
SELECT setval('operational_execution_seq',count(*)+1,false) FROM execution_operational_id;

CREATE FUNCTION register_execution_operational_id() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM execution_operational_id WHERE run_id=NEW.run_id) THEN
        INSERT INTO execution_operational_id(run_id) VALUES (NEW.run_id) ON CONFLICT (run_id) DO NOTHING;
    END IF;
    RETURN NULL;
END
$$;
CREATE TRIGGER register_execution_id AFTER INSERT ON snapshot_run_evidence
    FOR EACH ROW EXECUTE FUNCTION register_execution_operational_id();
CREATE TRIGGER register_execution_id AFTER INSERT ON snapshot_observation
    FOR EACH ROW EXECUTE FUNCTION register_execution_operational_id();

CREATE FUNCTION protect_execution_operational_id() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Execution identifiers are immutable' USING ERRCODE = '23514';
END
$$;
CREATE TRIGGER protect_operational_id BEFORE UPDATE OR DELETE ON execution_operational_id
    FOR EACH ROW EXECUTE FUNCTION protect_execution_operational_id();
