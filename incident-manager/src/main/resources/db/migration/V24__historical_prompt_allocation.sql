ALTER TABLE investigation_turn ADD COLUMN prompt_allocation jsonb
    CHECK (prompt_allocation IS NULL OR
           (jsonb_typeof(prompt_allocation) = 'object' AND octet_length(prompt_allocation::text) <= 1024));
