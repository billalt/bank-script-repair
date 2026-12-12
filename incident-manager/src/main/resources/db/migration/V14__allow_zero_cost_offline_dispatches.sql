ALTER TABLE investigation_turn
    DROP CONSTRAINT investigation_turn_cost_micro_check;

ALTER TABLE investigation_turn
    ADD CONSTRAINT investigation_turn_cost_micro_check CHECK (cost_micro >= 0);
