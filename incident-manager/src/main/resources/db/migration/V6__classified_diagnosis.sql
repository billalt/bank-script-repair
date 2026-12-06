ALTER TABLE script_activation DROP CONSTRAINT script_activation_fingerprint_version_check;
ALTER TABLE script_activation ADD CHECK (fingerprint_version IN (1, 2, 3));
ALTER TABLE incident DROP CONSTRAINT incident_fingerprint_version_check;
ALTER TABLE incident ADD CHECK (fingerprint_version IN (1, 2, 3));

ALTER TABLE incident_inbox ADD COLUMN classification_digest varchar(64)
    CHECK (classification_digest IS NULL OR classification_digest ~ '^[a-f0-9]{64}$');
ALTER TABLE incident_inbox ADD COLUMN profile_id varchar(64)
    CHECK (profile_id IS NULL OR profile_id ~ '^[a-f0-9]{64}$');

ALTER TABLE diagnosis_job ADD COLUMN failure_context jsonb
    CHECK (failure_context IS NULL OR octet_length(failure_context::text) <= 1024);
ALTER TABLE diagnosis_job ADD COLUMN profile_id varchar(64)
    CHECK (profile_id IS NULL OR profile_id ~ '^[a-f0-9]{64}$');
ALTER TABLE diagnosis_job ADD COLUMN preparation_status varchar(32);
ALTER TABLE diagnosis_job ADD COLUMN diagnosis_input jsonb
    CHECK (diagnosis_input IS NULL OR octet_length(diagnosis_input::text) <= 8192);
ALTER TABLE diagnosis_job ADD CHECK ((preparation_status IS NOT DISTINCT FROM 'READY') = (diagnosis_input IS NOT NULL));
