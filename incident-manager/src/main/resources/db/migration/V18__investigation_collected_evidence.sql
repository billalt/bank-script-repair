CREATE TABLE investigation_collected_evidence (
    job_id uuid PRIMARY KEY REFERENCES investigation_job ON DELETE CASCADE,
    packet jsonb NOT NULL CHECK (octet_length(packet::text) <= 12288),
    packet_sha256 char(64) NOT NULL CHECK (packet_sha256 ~ '^[a-f0-9]{64}$'),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
