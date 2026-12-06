package local.bankscriptrepair.incident;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "incident.kafka.enabled", havingValue = "true")
class IncidentRetention {
    private static final Logger LOG = LoggerFactory.getLogger(IncidentRetention.class);
    private final JdbcClient jdbc;

    IncidentRetention(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    void purgeExpired() {
        try {
            jdbc.sql("""
                    DELETE FROM incident_inbox WHERE event_id IN (
                        SELECT event_id FROM incident_inbox WHERE expires_at < statement_timestamp()
                        ORDER BY expires_at, event_id LIMIT 1000 FOR UPDATE SKIP LOCKED)
                    """).update();
            jdbc.sql("""
                    DELETE FROM incident_evidence WHERE (incident_id, run_id, observation_no) IN (
                        SELECT incident_id, run_id, observation_no FROM incident_evidence
                        WHERE expires_at < statement_timestamp()
                        ORDER BY expires_at LIMIT 1000 FOR UPDATE SKIP LOCKED)
                    """).update();
        } catch (RuntimeException error) {
            LOG.warn("Incident retention sweep deferred");
        }
    }
}
