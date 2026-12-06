package local.bankscriptrepair.incident;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class IncidentOutbox {
    private final JdbcClient jdbc;

    IncidentOutbox(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Claim> claim() {
        var token = UUID.randomUUID();
        return jdbc.sql("""
                WITH ready AS (
                    SELECT event_id FROM incident_outbox WHERE sent_at IS NULL AND available_at<=statement_timestamp()
                    ORDER BY available_at, created_at, event_id LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE incident_outbox AS o SET claim_token=:token, available_at=statement_timestamp()+interval '30 seconds'
                FROM ready WHERE o.event_id=ready.event_id
                RETURNING o.event_id, o.artifact_digest, o.payload::text
                """).param("token", token).query((row, n) -> new Claim(row.getString("event_id"), token,
                row.getString("artifact_digest"), row.getString("payload").getBytes(StandardCharsets.UTF_8))).optional();
    }

    boolean sent(Claim claim) {
        return jdbc.sql("""
                UPDATE incident_outbox SET sent_at=statement_timestamp(), claim_token=NULL
                WHERE event_id=:id AND claim_token=:token AND sent_at IS NULL
                """).param("id", claim.id()).param("token", claim.token()).update() == 1;
    }

    void retry(Claim claim) {
        jdbc.sql("""
                UPDATE incident_outbox SET claim_token=NULL, available_at=statement_timestamp()+interval '5 seconds'
                WHERE event_id=:id AND claim_token=:token AND sent_at IS NULL
                """).param("id", claim.id()).param("token", claim.token()).update();
    }

    record Claim(String id, UUID token, String key, byte[] payload) {}
}
