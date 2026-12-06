package local.bankscriptrepair.snapshot;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class SnapshotOutbox {
    private final JdbcClient jdbc;

    SnapshotOutbox(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Claim> claim() {
        UUID token = UUID.randomUUID();
        // A single autocommitted statement releases its row lock before any Kafka I/O.
        return jdbc.sql("""
                WITH ready AS (
                    SELECT event_id FROM snapshot_outbox
                    WHERE sent_at IS NULL AND available_at <= statement_timestamp()
                    ORDER BY available_at, created_at, event_id
                    LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE snapshot_outbox AS outbox
                SET claim_token = :token, available_at = statement_timestamp() + interval '30 seconds'
                FROM ready WHERE outbox.event_id = ready.event_id
                RETURNING outbox.event_id, outbox.topic, outbox.bank_id, outbox.payload::text
                """).param("token", token).query((row, number) -> new Claim(row.getString("event_id"), token,
                row.getString("topic"), row.getString("bank_id"),
                row.getString("payload").getBytes(StandardCharsets.UTF_8))).optional();
    }

    void sent(Claim claim) {
        jdbc.sql("""
                UPDATE snapshot_outbox SET sent_at = statement_timestamp(), claim_token = NULL
                WHERE event_id = :id AND claim_token = :token AND sent_at IS NULL
                """).param("id", claim.id()).param("token", claim.token()).update();
    }

    void retry(Claim claim) {
        jdbc.sql("""
                UPDATE snapshot_outbox
                SET claim_token = NULL, available_at = statement_timestamp() + interval '5 seconds'
                WHERE event_id = :id AND claim_token = :token AND sent_at IS NULL
                """).param("id", claim.id()).param("token", claim.token()).update();
    }

    boolean hasDelayedFailures() {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM snapshot_outbox
                    WHERE sent_at IS NULL AND topic IN ('ngwi.snapshot.failure-stored.v1', 'ngwi.snapshot.failure-stored.v2', 'ngwi.snapshot.failure-stored.v3')
                      AND created_at <= statement_timestamp() - interval '1 minute')
                """).query(Boolean.class).single();
    }

    record Claim(String id, UUID token, String topic, String key, byte[] payload) {}
}
