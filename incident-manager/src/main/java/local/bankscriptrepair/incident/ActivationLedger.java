package local.bankscriptrepair.incident;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
class ActivationLedger {
    private final JdbcClient jdbc;

    private final int fingerprintPolicy;

    ActivationLedger(JdbcClient jdbc, @Value("${incident.activation.fingerprint-policy:1}") int fingerprintPolicy) {
        if (fingerprintPolicy != 1 && fingerprintPolicy != 2) throw new IllegalArgumentException("Invalid fingerprint policy");
        this.fingerprintPolicy = fingerprintPolicy;
        this.jdbc = jdbc;
    }

    record Slot(String bank, String version) {
        Slot {
            if (!FailureEvent.ID.matcher(bank).matches() || !FailureEvent.ID.matcher(version).matches()) {
                throw new IllegalArgumentException("Invalid script registration identity");
            }
        }

        Map<String, ?> params() {
            return Map.of("bank", bank, "version", version);
        }
    }

    record Artifact(String revision, String digest) {
        Artifact {
            if (revision != null || digest != null) {
                if (revision == null || !FailureEvent.ID.matcher(revision).matches() || !FailureEvent.hash(digest)) {
                    throw new IllegalArgumentException("Invalid artifact identity");
                }
            }
        }

        boolean retiring() { return digest == null; }
    }

    record Registration(long epoch, String state, UUID pending) {}
    record Activation(Artifact artifact, OffsetDateTime activatedAt, boolean v1Eligible, int fingerprintPolicy) {}
    private record Change(Slot slot, long epoch, Artifact target, boolean confirmed, boolean cancelled) {}
    private record IncidentLocation(Slot slot, long epoch) {}

    Optional<Registration> lock(Slot slot) {
        return jdbc.sql("""
                SELECT epoch, state, pending_change FROM script_registration
                WHERE bank_id=:bank AND script_version=:version FOR UPDATE
                """).params(slot.params()).query((row, n) -> new Registration(row.getLong("epoch"),
                row.getString("state"), row.getObject("pending_change", UUID.class))).optional();
    }

    Optional<Activation> activation(Slot slot, long epoch) {
        return jdbc.sql("""
                SELECT artifact_revision, artifact_digest, activated_at, v1_eligible, fingerprint_version
                FROM script_activation WHERE bank_id=:bank AND script_version=:version AND epoch=:epoch
                """).params(slot.params()).param("epoch", epoch).query((row, n) -> new Activation(
                new Artifact(row.getString("artifact_revision"), row.getString("artifact_digest")),
                row.getObject("activated_at", OffsetDateTime.class), row.getBoolean("v1_eligible"), row.getInt("fingerprint_version"))).optional();
    }

    boolean known(Slot slot, Artifact artifact) {
        return jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM script_activation
                WHERE bank_id=:bank AND script_version=:version AND artifact_digest=:digest AND artifact_revision=:revision)
                """).params(slot.params()).param("digest", artifact.digest()).param("revision", artifact.revision())
                .query(Boolean.class).single();
    }

    @Transactional
    public void begin(Slot slot, long expectedEpoch, UUID changeId, Artifact target) {
        if (expectedEpoch < 0) throw conflict();
        jdbc.sql("""
                INSERT INTO script_registration(bank_id, script_version) VALUES (:bank, :version)
                ON CONFLICT DO NOTHING
                """).params(slot.params()).update();
        Registration registration = lock(slot).orElseThrow();
        var previous = change(changeId);
        if (previous.isPresent()) {
            var prior = previous.get();
            if (!prior.slot().equals(slot) || prior.epoch() != expectedEpoch || !prior.target().equals(target)) throw conflict();
            return;
        }
        if (registration.epoch() != expectedEpoch || registration.pending() != null) throw conflict();
        if (registration.state().equals("ACTIVE")
                ? activation(slot, expectedEpoch).orElseThrow().artifact().equals(target) : target.retiring()) throw conflict();
        jdbc.sql("""
                INSERT INTO activation_change(change_id, bank_id, script_version, from_epoch, target_digest, target_revision)
                VALUES (:change, :bank, :version, :epoch, :digest, :revision)
                """).params(slot.params()).param("change", changeId).param("epoch", expectedEpoch)
                .param("digest", target.digest()).param("revision", target.revision()).update();
        jdbc.sql("""
                UPDATE script_registration SET state='TRANSITIONING', pending_change=:change
                WHERE bank_id=:bank AND script_version=:version
                """).params(slot.params()).param("change", changeId).update();
    }

    @Transactional
    public long confirm(Slot slot, UUID changeId, Artifact effective) {
        var registration = lock(slot).orElseThrow(ActivationLedger::conflict);
        var change = change(changeId).filter(value -> value.slot().equals(slot) && value.target().equals(effective))
                .filter(value -> !value.cancelled()).orElseThrow(ActivationLedger::conflict);
        if (change.confirmed()) return Math.addExact(change.epoch(), 1);
        requirePending(registration, changeId, change);
        long epoch = Math.addExact(change.epoch(), 1);
        var now = jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single();
        jdbc.sql("""
                UPDATE script_activation SET retired_at=:now
                WHERE bank_id=:bank AND script_version=:version AND epoch=:epoch AND retired_at IS NULL
                """).params(slot.params()).param("epoch", change.epoch()).param("now", now).update();
        supersede(slot, change.epoch());
        if (!effective.retiring()) {
            boolean reused = jdbc.sql("""
                    SELECT EXISTS(SELECT 1 FROM script_activation
                    WHERE bank_id=:bank AND script_version=:version AND artifact_digest=:digest)
                    """).params(slot.params()).param("digest", effective.digest()).query(Boolean.class).single();
            jdbc.sql("""
                    INSERT INTO script_activation(bank_id, script_version, epoch, artifact_digest,
                        artifact_revision, activated_at, v1_eligible, fingerprint_version)
                    VALUES (:bank, :version, :epoch, :digest, :revision, :now, :eligible, :policy)
                    """).params(slot.params()).param("epoch", epoch).param("digest", effective.digest())
                    .param("revision", effective.revision()).param("now", now).param("eligible", !reused).param("policy", fingerprintPolicy).update();
        }
        finish(slot, epoch, effective.retiring() ? "RETIRED" : "ACTIVE");
        jdbc.sql("""
                UPDATE activation_change SET confirmed_at=:now, confirmed_by=session_user WHERE change_id=:change
                """).param("now", now).param("change", changeId).update();
        return epoch;
    }

    @Transactional
    public void abort(Slot slot, UUID changeId, Artifact restored) {
        var registration = lock(slot).orElseThrow(ActivationLedger::conflict);
        var change = change(changeId).filter(value -> value.slot().equals(slot) && !value.confirmed())
                .orElseThrow(ActivationLedger::conflict);
        var prior = activation(slot, change.epoch()).map(Activation::artifact).orElse(new Artifact(null, null));
        if (!prior.equals(restored)) throw conflict();
        if (change.cancelled()) return;
        requirePending(registration, changeId, change);
        finish(slot, change.epoch(), prior.retiring() ? "RETIRED" : "ACTIVE");
        jdbc.sql("""
                UPDATE activation_change SET cancelled_at=clock_timestamp(), cancelled_by=session_user WHERE change_id=:change
                """).param("change", changeId).update();
    }

    private static void requirePending(Registration registration, UUID changeId, Change change) {
        if (!Objects.equals(registration.pending(), changeId) || registration.epoch() != change.epoch()) throw conflict();
    }

    @Transactional
    public boolean resolve(UUID incidentId) {
        var location = jdbc.sql("""
                SELECT bank_id, script_version, epoch FROM incident WHERE incident_id=:id
                """).param("id", incidentId).query((row, n) -> new IncidentLocation(
                new Slot(row.getString("bank_id"), row.getString("script_version")), row.getLong("epoch")))
                .optional().orElseThrow(ActivationLedger::conflict);
        var registration = lock(location.slot()).orElseThrow(ActivationLedger::conflict);
        if (registration.epoch() != location.epoch() || !registration.state().equals("ACTIVE")) throw conflict();
        int updated = jdbc.sql("""
                UPDATE incident SET state='RESOLVED', resolved_at=clock_timestamp(), resolved_by=session_user
                WHERE incident_id=:id AND state IN ('OPEN','NEEDS_REVIEW')
                """).param("id", incidentId).update();
        if (updated == 0) return false;
        jdbc.sql("""
                UPDATE diagnosis_job SET state=CASE WHEN state='WAITING' THEN 'CANCELLED' ELSE 'RECONCILING' END
                WHERE incident_id=:id AND state IN ('WAITING','RUNNING')
                """).param("id", incidentId).update();
        return true;
    }

    private void supersede(Slot slot, long epoch) {
        jdbc.sql("""
                UPDATE incident SET state='SUPERSEDED' WHERE bank_id=:bank AND script_version=:version
                  AND epoch=:epoch AND state IN ('OPEN','NEEDS_REVIEW')
                """).params(slot.params()).param("epoch", epoch).update();
        jdbc.sql("""
                UPDATE diagnosis_job j
                SET state=CASE WHEN j.state='WAITING' THEN 'CANCELLED' ELSE 'RECONCILING' END
                FROM incident i WHERE j.incident_id=i.incident_id
                  AND i.bank_id=:bank AND i.script_version=:version AND i.epoch=:epoch
                  AND j.state IN ('WAITING','RUNNING')
                """).params(slot.params()).param("epoch", epoch).update();
    }

    private void finish(Slot slot, long epoch, String state) {
        jdbc.sql("""
                UPDATE script_registration SET epoch=:epoch, state=:state, pending_change=NULL
                WHERE bank_id=:bank AND script_version=:version
                """).params(slot.params()).param("epoch", epoch).param("state", state).update();
    }

    private Optional<Change> change(UUID id) {
        return jdbc.sql("""
                SELECT bank_id, script_version, from_epoch, target_revision, target_digest,
                    confirmed_at IS NOT NULL AS confirmed, cancelled_at IS NOT NULL AS cancelled
                FROM activation_change WHERE change_id=:change
                """).param("change", id).query((row, n) -> new Change(new Slot(row.getString("bank_id"),
                row.getString("script_version")), row.getLong("from_epoch"),
                new Artifact(row.getString("target_revision"), row.getString("target_digest")),
                row.getBoolean("confirmed"), row.getBoolean("cancelled"))).optional();
    }

    private static IllegalStateException conflict() {
        return new IllegalStateException("Activation operation conflicts with the authoritative ledger");
    }
}
