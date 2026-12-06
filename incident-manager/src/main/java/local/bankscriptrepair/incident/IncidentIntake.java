package local.bankscriptrepair.incident;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import local.bankscriptrepair.incident.ActivationLedger.Artifact;
import local.bankscriptrepair.incident.ActivationLedger.Slot;
import local.bankscriptrepair.incident.FailureEvent.Rejected;
import local.bankscriptrepair.incident.FailureEvent.Rejection;

@Service
class IncidentIntake {
    private static final int FINGERPRINT_LIMIT = 64;
    private final JdbcClient jdbc;
    private final ActivationLedger ledger;

    IncidentIntake(JdbcClient jdbc, ActivationLedger ledger) {
        this.jdbc = jdbc;
        this.ledger = ledger;
    }

    record Source(String topic, int partition, long offset) {}
    enum Result { ACCEPTED, DUPLICATE, HISTORICAL, OVERFLOW }
    private record Incident(UUID id, String state) {}

    /** Leave the partition pending until the operator has reconciled its deployment. */
    static final class TransitionPending extends RuntimeException {}

    @Transactional
    public Result accept(FailureEvent event, Source source) {
        var now = jdbc.sql("SELECT statement_timestamp()").query(OffsetDateTime.class).single();
        event.checkReplayWindow(now.toInstant());
        var observed = OffsetDateTime.ofInstant(event.observed(), now.getOffset());
        var expires = (observed.isAfter(now) ? observed : now).plusDays(31);
        String normalization = event.normalizationDigest();
        int inserted = jdbc.sql("""
                INSERT INTO incident_inbox(event_id, run_id, observation_no, core_digest,
                    source_topic, source_partition, source_offset, expires_at, disposition, normalization_digest)
                VALUES (:event, :run, :no, :core, :topic, :partition, :offset, :expires, 'HISTORICAL', :normalization)
                ON CONFLICT DO NOTHING
                """).param("event", event.value().eventId()).param("run", event.runId()).param("no", event.number())
                .param("core", event.coreDigest()).param("topic", source.topic()).param("partition", source.partition())
                .param("offset", source.offset()).param("expires", expires).param("normalization", normalization).update();
        if (inserted == 0) {
            if (normalization != null) {
                // A V1-first replay can pin the accepted V2 metadata without reclassifying the observation.
                jdbc.sql("""
                        UPDATE incident_inbox SET normalization_digest=:normalization WHERE event_id=:event
                        AND run_id=:run AND observation_no=:no AND core_digest=:core AND normalization_digest IS NULL
                        """).param("normalization", normalization).param("event", event.value().eventId())
                        .param("run", event.runId()).param("no", event.number()).param("core", event.coreDigest()).update();
            }
            boolean identical = jdbc.sql("""
                    SELECT EXISTS(SELECT 1 FROM incident_inbox WHERE event_id=:event
                        AND run_id=:run AND observation_no=:no AND core_digest=:core
                        AND (normalization_digest IS NULL OR CAST(:normalization AS varchar) IS NULL
                            OR normalization_digest=:normalization))
                    """).param("event", event.value().eventId()).param("run", event.runId()).param("no", event.number())
                    .param("core", event.coreDigest()).param("normalization", normalization).query(Boolean.class).single();
            if (!identical) throw new Rejected(Rejection.IDENTITY_CONFLICT);
            return Result.DUPLICATE;
        }

        var slot = new Slot(event.bank(), event.version());
        var registration = ledger.lock(slot).orElseThrow(() -> new Rejected(Rejection.UNKNOWN_REGISTRATION));
        if (registration.state().equals("TRANSITIONING")) throw new TransitionPending();
        var artifact = new Artifact(event.revision(), event.artifact());
        if (!registration.state().equals("ACTIVE")) return historical(slot, artifact);
        var active = ledger.activation(slot, registration.epoch()).orElseThrow();
        if (!artifact.equals(active.artifact())) return historical(slot, artifact);
        if (!active.v1Eligible() || event.observed().isBefore(active.activatedAt().toInstant())) return Result.HISTORICAL;

        int policy = active.fingerprintPolicy();
        // A policy-2 activation requires the V2 stream, including its explicit unknown results.
        if (policy == 2 && event.normalization() == null) throw new TransitionPending();
        var key = new HashMap<String, Object>(slot.params());
        key.put("epoch", registration.epoch());
        key.put("fingerprint", event.fingerprint(policy));
        key.put("policy", policy);
        key.put("exact_shape", event.value().structuralSha256());
        var existing = jdbc.sql("""
                SELECT incident_id, state FROM incident WHERE bank_id=:bank AND script_version=:version
                    AND epoch=:epoch AND fingerprint_version=:policy
                    AND (fingerprint=:fingerprint OR (:policy=2 AND structural_sha256=:exact_shape))
                ORDER BY (fingerprint=:fingerprint) DESC, incident_id
                LIMIT 1
                """).params(key).query((row, n) -> new Incident(row.getObject("incident_id", UUID.class),
                row.getString("state"))).optional();
        if (existing.isPresent() && !eligible(existing.get().state())) {
            jdbc.sql("UPDATE incident SET late_count=late_count+1 WHERE incident_id=:id")
                    .param("id", existing.get().id()).update();
            return Result.HISTORICAL;
        }
        if (existing.isEmpty() && jdbc.sql("""
                SELECT count(*) FROM incident WHERE bank_id=:bank AND script_version=:version AND epoch=:epoch
                """).params(key).query(Long.class).single() >= FINGERPRINT_LIMIT) {
            jdbc.sql("""
                    UPDATE script_activation SET overflow_count=LEAST(overflow_count, 9223372036854775806)+1
                    WHERE bank_id=:bank AND script_version=:version AND epoch=:epoch
                    """).params(key).update();
            disposition(event, Result.OVERFLOW);
            return Result.OVERFLOW;
        }

        boolean first = existing.isEmpty();
        UUID id = existing.map(Incident::id).orElseGet(UUID::randomUUID);
        if (first) createIncident(key, event, id);
        else increment(id, event);
        retainEvidence(id, event, first, now.plus(FailureEvent.REPLAY_WINDOW));
        if (first) createJob(id, event, registration.epoch());
        disposition(event, Result.ACCEPTED);
        return Result.ACCEPTED;
    }

    private Result historical(Slot slot, Artifact artifact) {
        if (!ledger.known(slot, artifact)) throw new Rejected(Rejection.UNKNOWN_REGISTRATION);
        return Result.HISTORICAL;
    }

    static boolean eligible(String state) {
        return state.equals("OPEN") || state.equals("NEEDS_REVIEW");
    }

    private void disposition(FailureEvent event, Result result) {
        jdbc.sql("UPDATE incident_inbox SET disposition=:state WHERE event_id=:event")
                .param("state", result.name()).param("event", event.value().eventId()).update();
    }

    private void createIncident(Map<String, Object> key, FailureEvent event, UUID id) {
        jdbc.sql("""
                INSERT INTO incident(incident_id, bank_id, script_version, epoch, fingerprint_version, fingerprint,
                    operation, page_role, structural_sha256, state, failure_count,
                    first_second, first_nano, last_second, last_nano, anchor_run_id, anchor_observation_no, normalized_sha256)
                VALUES (:id, :bank, :version, :epoch, :policy, :fingerprint, :operation, :role, :hash, 'OPEN', 1,
                    :second, :nano, :second, :nano, :run, :no, :normalized)
                """).params(key).param("id", id).param("operation", event.value().operation().name())
                .param("role", event.value().pageRole().name()).param("hash", event.value().structuralSha256())
                .param("normalized", event.normalization() == null ? null : event.normalization().sha256())
                .param("second", event.observed().getEpochSecond()).param("nano", event.observed().getNano())
                .param("run", event.runId()).param("no", event.number()).update();
    }

    private void increment(UUID id, FailureEvent event) {
        jdbc.sql("""
                UPDATE incident SET failure_count=failure_count+1,
                    first_second=CASE WHEN (:second,:nano)<(first_second,first_nano) THEN :second ELSE first_second END,
                    first_nano=CASE WHEN (:second,:nano)<(first_second,first_nano) THEN :nano ELSE first_nano END,
                    last_second=CASE WHEN (:second,:nano)>(last_second,last_nano) THEN :second ELSE last_second END,
                    last_nano=CASE WHEN (:second,:nano)>(last_second,last_nano) THEN :nano ELSE last_nano END
                WHERE incident_id=:id
                """).param("id", id).param("second", event.observed().getEpochSecond())
                .param("nano", event.observed().getNano()).update();
    }

    private void retainEvidence(UUID id, FailureEvent event, boolean first, OffsetDateTime expires) {
        jdbc.sql("""
                INSERT INTO incident_evidence(incident_id, run_id, observation_no, observed_second, observed_nano,
                    content_sha256, byte_length, is_anchor, expires_at)
                VALUES (:id, :run, :no, :second, :nano, :hash, :size, :anchor, :expires)
                """).param("id", id).param("run", event.runId()).param("no", event.number())
                .param("second", event.observed().getEpochSecond()).param("nano", event.observed().getNano())
                .param("hash", event.value().contentSha256()).param("size", event.value().byteLength())
                .param("anchor", first).param("expires", expires).update();
        if (!first) {
            jdbc.sql("""
                    DELETE FROM incident_evidence WHERE incident_id=:id AND (run_id, observation_no) IN (
                        SELECT run_id, observation_no FROM incident_evidence WHERE incident_id=:id AND NOT is_anchor
                        ORDER BY observed_second DESC, observed_nano DESC, run_id DESC, observation_no DESC OFFSET 7)
                    """).param("id", id).update();
        }
    }

    private void createJob(UUID incident, FailureEvent event, long epoch) {
        UUID job = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO diagnosis_job(job_id, incident_id, generation, state, anchor_run_id, anchor_observation_no, failure_ref)
                VALUES (:job, :incident, 1, 'WAITING', :run, :no, CAST(:reference AS jsonb))
                """).param("job", job).param("incident", incident).param("run", event.runId()).param("no", event.number())
                .param("reference", FailureEvent.JSON.writeValueAsString(EvidenceReference.from(event))).update();
        String id = "diagnosis-requested/" + job;
        String payload = FailureEvent.JSON.writeValueAsString(Map.of("schemaVersion", 1, "eventId", id,
                "incidentId", incident, "jobId", job, "activationEpoch", epoch, "artifactDigest", event.artifact()));
        jdbc.sql("""
                INSERT INTO incident_outbox(event_id, job_id, artifact_digest, payload)
                VALUES (:event, :job, :digest, CAST(:payload AS jsonb))
                """).param("event", id).param("job", job).param("digest", event.artifact()).param("payload", payload).update();
    }
}
