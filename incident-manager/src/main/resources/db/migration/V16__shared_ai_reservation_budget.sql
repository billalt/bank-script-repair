-- Serializes reservations from the investigation and coding ledgers against one
-- rolling spend ceiling. The actual model reservations remain in their
-- existing per-agent durable ledgers.
CREATE TABLE ai_reservation_quota (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    settings text NOT NULL
);
