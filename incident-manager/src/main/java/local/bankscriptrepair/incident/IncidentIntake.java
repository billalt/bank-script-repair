package local.bankscriptrepair.incident;

import local.bankscriptrepair.observability.RepairTelemetry;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import local.bankscriptrepair.incident.ActivationLedger.Artifact;
import local.bankscriptrepair.incident.ActivationLedger.Slot;
import local.bankscriptrepair.incident.FailureEvent.Rejected;
import local.bankscriptrepair.incident.FailureEvent.Rejection;
import local.bankscriptrepair.hintsdk.DomNormalizationPolicies;
import local.bankscriptrepair.hintsdk.FailureContext;
import local.bankscriptrepair.hintsdk.ReleaseEvidence;

@Service
class IncidentIntake {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(IncidentIntake.class);
    private static final int FINGERPRINT_LIMIT = 64;
    private final JdbcClient jdbc;
    private final ActivationLedger ledger;
    private final ReleaseEvidence releases;
    private final DomNormalizationPolicies policies;

    IncidentIntake(JdbcClient jdbc, ActivationLedger ledger,
                   @Value("${failure.release-catalog:}") String catalog,
                   @Value("${dom.normalization.policy-file:}") String policyFile) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.releases = ReleaseEvidence.load(catalog);
        this.policies = DomNormalizationPolicies.load(policyFile);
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
        String classification = event.classificationDigest();
        String profile = event.profileId();
        int inserted = jdbc.sql("""
                INSERT INTO incident_inbox(event_id, run_id, observation_no, core_digest,
                    source_topic, source_partition, source_offset, expires_at, disposition, normalization_digest, classification_digest, profile_id)
                VALUES (:event, :run, :no, :core, :topic, :partition, :offset, :expires, 'HISTORICAL', :normalization, :classification, :profile)
                ON CONFLICT DO NOTHING
                """).param("event", event.value().eventId()).param("run", event.runId()).param("no", event.number())
                .param("core", event.coreDigest()).param("topic", source.topic()).param("partition", source.partition())
                .param("offset", source.offset()).param("expires", expires).param("normalization", normalization)
                .param("classification", classification).param("profile", profile).update();
        if (inserted == 0) {
            if (!matchReplay(event, normalization, classification, profile)) throw new Rejected(Rejection.IDENTITY_CONFLICT);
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
        if ((policy == 2 && event.normalization() == null) || (policy == 3 && event.wireVersion() != 3)) {
            throw new TransitionPending();
        }
        FailureContext trusted = releases.trusts(event.artifact(), event.context()) ? event.context() : null;
        boolean reviewedProfile = profile != null
                && profile.equals(policies.profileId(event.value().run(), event.value().pageRole()));
        var key = new HashMap<String, Object>(slot.params());
        key.put("epoch", registration.epoch());
        key.put("fingerprint", event.fingerprint(policy, trusted, reviewedProfile));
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
        if (first) createJob(id, event, registration.epoch(), trusted, profile);
        disposition(event, Result.ACCEPTED);
        return Result.ACCEPTED;
    }

    private boolean matchReplay(FailureEvent event, String normalization, String classification, String profile) {
        Map<String, Object> params = new HashMap<>(Map.of("event", event.value().eventId(),
                "run", event.runId(), "no", event.number(), "core", event.coreDigest()));
        params.put("normalization", normalization);
        params.put("classification", classification);
        params.put("profile", profile);
        String compatible = """
                WHERE event_id=:event AND run_id=:run AND observation_no=:no AND core_digest=:core
                  AND (normalization_digest IS NULL OR CAST(:normalization AS varchar) IS NULL OR normalization_digest=:normalization)
                  AND (classification_digest IS NULL OR CAST(:classification AS varchar) IS NULL OR classification_digest=:classification)
                  AND (profile_id IS NULL OR CAST(:profile AS varchar) IS NULL OR profile_id=:profile)
                """;
        if (normalization != null || classification != null || profile != null) {
            // Only the first compatible enrichment writes. Ordinary replay cannot churn the inbox row.
            int updated = jdbc.sql("""
                    UPDATE incident_inbox SET
                        normalization_digest=COALESCE(normalization_digest, :normalization),
                        classification_digest=COALESCE(classification_digest, :classification),
                        profile_id=COALESCE(profile_id, :profile)
                    """ + compatible + """
                      AND ((normalization_digest IS NULL AND CAST(:normalization AS varchar) IS NOT NULL)
                        OR (classification_digest IS NULL AND CAST(:classification AS varchar) IS NOT NULL)
                        OR (profile_id IS NULL AND CAST(:profile AS varchar) IS NOT NULL))
                    """).params(params).update();
            if (updated == 1) return true;
        }
        return jdbc.sql("SELECT EXISTS(SELECT 1 FROM incident_inbox " + compatible + ")")
                .params(params).query(Boolean.class).single();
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
        String display = jdbc.sql("""
                INSERT INTO incident(incident_id, bank_id, script_version, epoch, fingerprint_version, fingerprint,
                    operation, page_role, structural_sha256, state, failure_count,
                    first_second, first_nano, last_second, last_nano, anchor_run_id, anchor_observation_no, normalized_sha256)
                VALUES (:id, :bank, :version, :epoch, :policy, :fingerprint, :operation, :role, :hash, 'OPEN', 1,
                    :second, :nano, :second, :nano, :run, :no, :normalized) RETURNING operational_id
                """).params(key).param("id", id).param("operation", event.value().operation().name())
                .param("role", event.value().pageRole().name()).param("hash", event.value().structuralSha256())
                .param("normalized", event.normalization() == null ? null : event.normalization().sha256())
                .param("second", event.observed().getEpochSecond()).param("nano", event.observed().getNano())
                .param("run", event.runId()).param("no", event.number()).query(String.class).single();
        try (var span = RepairTelemetry.anchorSpan("incident.create", "incident", id, null)) {
            span.identity(display, id);
        }
        LOG.info("component=incident-manager operation=create-incident incidentId={} operationalId={} runId={}",
                id, display, event.runId());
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

    private void createJob(UUID incident, FailureEvent event, long epoch, FailureContext trusted, String profile) {
        UUID job = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO diagnosis_job(job_id, incident_id, generation, state, anchor_run_id, anchor_observation_no, failure_ref, failure_context, profile_id)
                VALUES (:job, :incident, 1, 'WAITING', :run, :no, CAST(:reference AS jsonb), CAST(:context AS jsonb), :profile)
                """).param("job", job).param("incident", incident).param("run", event.runId()).param("no", event.number())
                .param("reference", FailureEvent.JSON.writeValueAsString(EvidenceReference.from(event)))
                .param("context", trusted == null ? null : FailureEvent.JSON.writeValueAsString(trusted))
                .param("profile", profile).update();
        String id = "diagnosis-requested/" + job;
        String payload = FailureEvent.JSON.writeValueAsString(Map.of("schemaVersion", 1, "eventId", id,
                "incidentId", incident, "jobId", job, "activationEpoch", epoch, "artifactDigest", event.artifact()));
        jdbc.sql("""
                INSERT INTO incident_outbox(event_id, job_id, artifact_digest, payload)
                VALUES (:event, :job, :digest, CAST(:payload AS jsonb))
                """).param("event", id).param("job", job).param("digest", event.artifact()).param("payload", payload).update();
    }
}
