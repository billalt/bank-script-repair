package local.bankscriptrepair.incident;

import java.nio.charset.CharacterCodingException;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import tools.jackson.core.JacksonException;
import local.bankscriptrepair.hintsdk.FailureContext;

@Repository
class DiagnosisQueue {
    private final JdbcClient jdbc;

    DiagnosisQueue(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    List<UUID> expired() {
        return jdbc.sql("""
                SELECT job_id FROM diagnosis_job WHERE lease_until<=clock_timestamp()
                    AND state IN ('RUNNING','RECONCILING')
                ORDER BY lease_until, job_id LIMIT 8
                """).query(UUID.class).list();
    }

    List<UUID> ready() {
        return jdbc.sql("""
                SELECT j.job_id FROM diagnosis_job j JOIN incident i USING (incident_id)
                JOIN script_registration r USING (bank_id, script_version, epoch)
                JOIN script_activation a USING (bank_id, script_version, epoch)
                LEFT JOIN artifact_work_slot s ON s.artifact_digest=a.artifact_digest
                LEFT JOIN repair_job x ON x.job_id=s.repair_id
                WHERE r.state='ACTIVE' AND i.state IN ('OPEN','NEEDS_REVIEW') AND s.job_id IS NULL
                  AND (s.repair_id IS NULL OR x.lease_until<=clock_timestamp())
                  AND j.state='WAITING' AND j.available_at<=statement_timestamp()
                ORDER BY j.available_at, j.notified_at IS NULL, j.created_at, j.job_id LIMIT 8
                """).query(UUID.class).list();
    }

    Context context(WorkflowOwnership.Ownership owner) {
        return jdbc.sql("""
                SELECT failure_ref::text, baseline_ref::text, baseline_state, i.normalized_sha256,
                    j.failure_context::text, j.profile_id, j.generation, i.incident_id, i.epoch,
                    j.created_at+interval '10 minutes'<=clock_timestamp() AS baseline_due
                FROM diagnosis_job j JOIN incident i USING (incident_id)
                JOIN script_registration r USING (bank_id, script_version, epoch)
                JOIN artifact_work_slot s ON s.job_id=j.job_id AND s.fence=j.fence
                WHERE j.job_id=:job AND j.fence=:fence AND j.state='RUNNING'
                    AND r.state='ACTIVE' AND i.state IN ('OPEN','NEEDS_REVIEW')
                    AND j.lease_until>clock_timestamp()
                """).param("job", owner.job()).param("fence", owner.fence()).query((row, n) -> new Context(
                decode(row.getString("failure_ref")), decode(row.getString("baseline_ref")),
                row.getString("baseline_state").equals("ABSENT"), row.getBoolean("baseline_due"),
                row.getString("normalized_sha256"), row.getString("profile_id"), row.getInt("generation"),
                row.getObject("incident_id", UUID.class), row.getLong("epoch"),
                row.getString("failure_context") == null ? null :
                        FailureEvent.JSON.readValue(row.getString("failure_context"), FailureContext.class))).optional().orElse(null);
    }

    private static EvidenceReference decode(String value) {
        return value == null ? null : FailureEvent.JSON.readValue(value, EvidenceReference.class);
    }

    void notify(String key, byte[] value) {
        if (value == null || value.length > 2048) return;
        Request event;
        try {
            event = FailureEvent.JSON.readValue(FailureEvent.utf8(value), Request.class);
        } catch (JacksonException | CharacterCodingException error) {
            return;
        }
        if (event == null || event.schemaVersion() != 1 || event.jobId() == null || event.incidentId() == null
                || event.activationEpoch() < 1 || !FailureEvent.hash(event.artifactDigest())
                || !event.artifactDigest().equals(key) || !("diagnosis-requested/" + event.jobId()).equals(event.eventId())) return;
        jdbc.sql("""
                UPDATE diagnosis_job j SET notified_at=clock_timestamp()
                FROM incident_outbox o, incident i WHERE j.job_id=:job AND j.notified_at IS NULL
                    AND o.job_id=j.job_id AND o.event_id=:event AND o.artifact_digest=:digest
                    AND j.incident_id=i.incident_id AND i.incident_id=:incident AND i.epoch=:epoch
                """).param("job", event.jobId()).param("event", event.eventId()).param("digest", event.artifactDigest())
                .param("incident", event.incidentId()).param("epoch", event.activationEpoch()).update();
    }

    record Context(EvidenceReference failure, EvidenceReference baseline, boolean baselineAbsent, boolean baselineDue,
                   String normalizedFailureSha256, String profileId, int generation, UUID incident,
                   long epoch, FailureContext classification) {}
    record Request(int schemaVersion, String eventId, UUID incidentId, UUID jobId, long activationEpoch, String artifactDigest) {}
}
