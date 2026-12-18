ALTER TABLE investigation_turn
    ADD COLUMN provider_status integer CHECK (provider_status IS NULL OR provider_status BETWEEN 100 AND 599);

ALTER TABLE repair_send
    ADD COLUMN diagnostic varchar(32),
    ADD COLUMN provider_status integer CHECK (provider_status IS NULL OR provider_status BETWEEN 100 AND 599);
