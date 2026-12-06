ALTER TABLE incident
    ADD COLUMN resolved_at timestamptz,
    ADD COLUMN resolved_by name,
    ADD CHECK ((resolved_at IS NULL) = (resolved_by IS NULL));
