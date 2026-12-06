package local.bankscriptrepair.incident;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import local.bankscriptrepair.incident.ActivationLedger.Slot;

/** Digest-scoped ownership for durable jobs and the bounded read-only executor. */
@Service
class WorkflowOwnership {
    private final JdbcClient jdbc;
    private final ActivationLedger ledger;
    private final RepairQueue repairs;

    WorkflowOwnership(JdbcClient jdbc, ActivationLedger ledger, RepairQueue repairs) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.repairs = repairs;
    }

    record Ownership(UUID job, String digest, long fence) {}
    private record Location(Slot slot, long epoch, UUID incident, String digest) {}
    private record Holder(UUID job, UUID repair, long fence) {}

    @Transactional
    public Optional<Ownership> claim(UUID job) {
        return claim(job, false);
    }

    @Transactional
    public Optional<Ownership> claimReadOnly(UUID job) {
        return claim(job, true);
    }

    private Optional<Ownership> claim(UUID job, boolean readOnly) {
        var target = locate(job);
        if (target.isEmpty()) return Optional.empty();
        var location = target.get();
        var registration = ledger.lock(location.slot()).orElseThrow();
        if (registration.epoch() != location.epoch() || !registration.state().equals("ACTIVE")
                || !IncidentIntake.eligible(lockIncident(location))) return Optional.empty();

        var holder = lockSlot(location.digest()).orElse(null);
        if (holder != null && holder.repair() != null) {
            RepairQueue.recoverSlot(jdbc, location.digest());
            holder = lockSlot(location.digest()).orElseThrow();
        }
        if (holder != null && (holder.job() != null || holder.repair() != null)) return Optional.empty();
        long fence = Math.addExact(holder == null ? 0 : holder.fence(), 1);
        int acquired = jdbc.sql("""
                UPDATE diagnosis_job SET state='RUNNING', fence=:fence,
                    lease_until=CASE WHEN :read_only THEN clock_timestamp()+interval '45 seconds' ELSE NULL END
                WHERE job_id=:job AND state='WAITING' AND available_at<=statement_timestamp()
                """).param("job", job).param("fence", fence).param("read_only", readOnly).update();
        if (acquired == 0) return Optional.empty();
        jdbc.sql("UPDATE artifact_work_slot SET job_id=:job, fence=:fence WHERE artifact_digest=:digest")
                .param("job", job).param("fence", fence).param("digest", location.digest()).update();
        return Optional.of(new Ownership(job, location.digest(), fence));
    }

    @Transactional
    public boolean pinBaseline(Ownership owner, EvidenceReference reference) {
        if (!ownsReadOnly(owner)) return false;
        return jdbc.sql("""
                UPDATE diagnosis_job SET baseline_state=:state, baseline_ref=CAST(:reference AS jsonb)
                WHERE job_id=:job AND baseline_state='PENDING'
                """).param("job", owner.job()).param("state", reference == null ? "ABSENT" : "FOUND")
                .param("reference", reference == null ? null : FailureEvent.JSON.writeValueAsString(reference))
                .update() == 1;
    }

    @Transactional
    public void finishReadOnly(Ownership owner, DiagnosisFinding finding, boolean retry) {
        if (!ownsReadOnly(owner)) return;
        settleReadOnly(owner.job(), finding, retry, null);
    }

    @Transactional
    public void finishReadOnly(Ownership owner, DiagnosisFinding finding, DiagnosisInput.Preparation preparation) {
        if (!ownsReadOnly(owner)) return;
        settleReadOnly(owner.job(), finding, false, preparation);
    }

    @Transactional
    public void recoverReadOnly(UUID job) {
        var target = locate(job);
        if (target.isEmpty()) return;
        var location = target.get();
        var registration = ledger.lock(location.slot()).orElseThrow();
        String incident = lockIncident(location);
        var holder = lockSlot(location.digest()).orElseThrow();
        if (!job.equals(holder.job())) return;
        boolean expired = jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM diagnosis_job WHERE job_id=:job AND fence=:fence
                    AND lease_until<=clock_timestamp() AND state IN ('RUNNING','RECONCILING'))
                """).param("job", job).param("fence", holder.fence()).query(Boolean.class).single();
        if (!expired) return;
        if (registration.epoch() != location.epoch() || registration.state().equals("RETIRED")
                || !IncidentIntake.eligible(incident)) {
            jdbc.sql("UPDATE diagnosis_job SET state='CANCELLED', lease_until=NULL WHERE job_id=:job")
                    .param("job", job).update();
            clearSlot(job);
            return;
        }
        // Only the read-only path creates a lease. It has no external write to reconcile.
        settleReadOnly(job, DiagnosisFinding.ATTEMPTS_EXHAUSTED, true, null);
    }

    private boolean ownsReadOnly(Ownership owner) {
        var target = locate(owner.job());
        if (target.isEmpty() || !target.get().digest().equals(owner.digest())) return false;
        var location = target.get();
        var registration = ledger.lock(location.slot()).orElseThrow();
        if (registration.epoch() != location.epoch() || !registration.state().equals("ACTIVE")
                || !IncidentIntake.eligible(lockIncident(location))) return false;
        var holder = lockSlot(owner.digest()).orElseThrow();
        if (!owner.job().equals(holder.job()) || holder.fence() != owner.fence()) return false;
        return jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM diagnosis_job WHERE job_id=:job AND fence=:fence
                    AND state='RUNNING' AND lease_until>clock_timestamp())
                """).param("job", owner.job()).param("fence", owner.fence()).query(Boolean.class).single();
    }

    private void settleReadOnly(UUID job, DiagnosisFinding finding, boolean retry, DiagnosisInput.Preparation preparation) {
        int attempts = jdbc.sql("SELECT retry_count FROM diagnosis_job WHERE job_id=:job")
                .param("job", job).query(Integer.class).single();
        if (finding == null || (retry && attempts < 4)) {
            // A pending baseline has its own time window and does not spend an outage attempt.
            int delay = finding == null ? 30 : 2 << attempts;
            jdbc.sql("""
                    UPDATE diagnosis_job SET state='WAITING', lease_until=NULL, retry_count=:attempts,
                        available_at=clock_timestamp()+(:delay * interval '1 second')
                    WHERE job_id=:job
                    """).param("job", job).param("attempts", finding == null ? attempts : attempts + 1)
                    .param("delay", delay).update();
        } else {
            String result = FailureEvent.JSON.writeValueAsString(new DiagnosisFinding.Result(1, 3, finding));
            jdbc.sql("""
                    UPDATE diagnosis_job SET state='COMPLETED', lease_until=NULL, retry_count=:attempts,
                        completed_at=clock_timestamp(), result=CAST(:result AS jsonb),
                        preparation_status=:status, diagnosis_input=CAST(:input AS jsonb) WHERE job_id=:job
                    """).param("job", job).param("attempts", retry ? attempts + 1 : attempts).param("result", result)
                    .param("status", preparation == null ? DiagnosisInput.blockedStatus(finding).name() : preparation.status().name())
                    .param("input", preparation == null ? null : preparation.json()).update();
            jdbc.sql("""
                    UPDATE incident SET state='NEEDS_REVIEW'
                    WHERE incident_id=(SELECT incident_id FROM diagnosis_job WHERE job_id=:job)
                      AND state='OPEN'
                    """).param("job", job).update();
            if (preparation != null && preparation.status() == DiagnosisInput.Status.READY) {
                repairs.enqueue(job, preparation.json());
            }
        }
        clearSlot(job);
    }

    private void clearSlot(UUID job) {
        jdbc.sql("UPDATE artifact_work_slot SET job_id=NULL WHERE job_id=:job").param("job", job).update();
    }

    @Transactional
    public boolean reconcile(Ownership owner) {
        return change(owner, "RECONCILING", false, false);
    }

    @Transactional
    public boolean complete(Ownership owner) {
        return change(owner, "COMPLETED", true, true);
    }

    /** Trusted callers must positively establish termination before releasing an uncertain owner. */
    @Transactional
    public boolean releaseStopped(Ownership owner) {
        return change(owner, "CANCELLED", true, false);
    }

    private boolean change(Ownership owner, String state, boolean release, boolean requireActive) {
        var target = locate(owner.job());
        if (target.isEmpty() || !target.get().digest().equals(owner.digest())) return false;
        var location = target.get();
        var registration = ledger.lock(location.slot()).orElseThrow();
        String incidentState = lockIncident(location);
        if (requireActive && (registration.epoch() != location.epoch() || !registration.state().equals("ACTIVE")
                || !IncidentIntake.eligible(incidentState))) return false;
        var holder = lockSlot(owner.digest());
        if (holder.isEmpty() || !owner.job().equals(holder.get().job()) || holder.get().fence() != owner.fence()) {
            return false;
        }
        int updated = jdbc.sql("""
                UPDATE diagnosis_job SET state=:state WHERE job_id=:job AND fence=:fence AND lease_until IS NULL
                    AND (state='RUNNING' OR (:requires_reconciliation AND state='RECONCILING'))
                """).param("state", state).param("job", owner.job()).param("fence", owner.fence())
                .param("requires_reconciliation", !requireActive).update();
        if (updated == 0) return false;
        if (release) {
            jdbc.sql("UPDATE artifact_work_slot SET job_id=NULL WHERE artifact_digest=:digest")
                    .param("digest", owner.digest()).update();
        }
        return true;
    }

    private String lockIncident(Location location) {
        return jdbc.sql("SELECT state FROM incident WHERE incident_id=:incident FOR UPDATE")
                .param("incident", location.incident()).query(String.class).single();
    }

    private Optional<Holder> lockSlot(String digest) {
        jdbc.sql("""
                INSERT INTO artifact_work_slot(artifact_digest) VALUES (:digest) ON CONFLICT DO NOTHING
                """).param("digest", digest).update();
        return jdbc.sql("SELECT job_id, repair_id, fence FROM artifact_work_slot WHERE artifact_digest=:digest FOR UPDATE")
                .param("digest", digest).query((row, n) -> new Holder(row.getObject("job_id", UUID.class),
                        row.getObject("repair_id", UUID.class), row.getLong("fence"))).optional();
    }

    private Optional<Location> locate(UUID job) {
        return jdbc.sql("""
                SELECT i.bank_id, i.script_version, i.epoch, i.incident_id, a.artifact_digest
                FROM diagnosis_job j JOIN incident i ON i.incident_id=j.incident_id
                JOIN script_activation a USING (bank_id, script_version, epoch) WHERE j.job_id=:job
                """).param("job", job).query((row, n) -> new Location(new Slot(row.getString("bank_id"),
                row.getString("script_version")), row.getLong("epoch"), row.getObject("incident_id", UUID.class),
                row.getString("artifact_digest"))).optional();
    }
}
