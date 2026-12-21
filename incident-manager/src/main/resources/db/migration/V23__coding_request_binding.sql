ALTER TABLE investigation_turn ADD COLUMN coding_package_digest char(64);
ALTER TABLE investigation_turn ADD COLUMN coding_request_digest char(64);
ALTER TABLE investigation_turn ADD COLUMN coding_input_units integer;
ALTER TABLE investigation_turn ADD CONSTRAINT coding_request_binding CHECK (
  (coding_package_digest IS NULL AND coding_request_digest IS NULL AND coding_input_units IS NULL)
  OR (coding_package_digest IS NOT NULL AND coding_package_digest ~ '^[a-f0-9]{64}$'
      AND coding_request_digest IS NOT NULL AND coding_request_digest ~ '^[a-f0-9]{64}$'
      AND coding_input_units IS NOT NULL AND coding_input_units BETWEEN 1 AND 15232)
);
