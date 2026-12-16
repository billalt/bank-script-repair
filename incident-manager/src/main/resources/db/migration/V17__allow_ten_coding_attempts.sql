ALTER TABLE repair_job DROP CONSTRAINT repair_job_claims_check;
ALTER TABLE repair_job ADD CONSTRAINT repair_job_claims_check CHECK (claims BETWEEN 0 AND 10);
