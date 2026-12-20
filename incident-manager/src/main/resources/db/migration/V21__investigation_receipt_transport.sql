-- The compact receipt limit is 24,576 bytes. JSONB's rendered text can add
-- spaces after each comma and colon, so bound that representation separately.
ALTER TABLE investigation_turn
    DROP CONSTRAINT investigation_turn_receipt_check,
    ADD CONSTRAINT investigation_turn_receipt_check CHECK (octet_length(receipt::text) <= 49152);
