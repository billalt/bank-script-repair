ALTER TABLE patch_validation DROP CONSTRAINT patch_validation_profile_check;
ALTER TABLE patch_validation ADD CONSTRAINT patch_validation_profile_check
    CHECK (profile IN ('SELECTOR', 'MULTI_FILE', 'PAGINATION', 'ACCOUNTS', 'TRANSACTIONS'));
