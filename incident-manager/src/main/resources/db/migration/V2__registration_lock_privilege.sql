-- UPDATE privilege on this constant column is sufficient for FOR UPDATE.
-- Intake roles never need UPDATE on the deployment-owned registration state.
ALTER TABLE script_registration ADD COLUMN lock_guard boolean NOT NULL DEFAULT true CHECK (lock_guard);
