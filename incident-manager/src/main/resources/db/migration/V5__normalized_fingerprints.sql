ALTER TABLE script_activation DROP CONSTRAINT script_activation_fingerprint_version_check;
ALTER TABLE script_activation ADD CHECK (fingerprint_version IN (1, 2));
ALTER TABLE incident DROP CONSTRAINT incident_fingerprint_version_check;
ALTER TABLE incident ADD CHECK (fingerprint_version IN (1, 2));
ALTER TABLE incident ADD COLUMN normalized_sha256 varchar(64)
    CHECK (normalized_sha256 IS NULL OR normalized_sha256 ~ '^[a-f0-9]{64}$');
ALTER TABLE incident_inbox ADD COLUMN normalization_digest varchar(64)
    CHECK (normalization_digest IS NULL OR normalization_digest ~ '^[a-f0-9]{64}$');
