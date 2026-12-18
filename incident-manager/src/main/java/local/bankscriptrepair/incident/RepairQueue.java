package local.bankscriptrepair.incident;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class RepairQueue {
    private final JdbcClient jdbc;
    private final ActivationLedger ledger;
    private final RepairEvidence evidence;
    private final SharedAiBudget sharedBudget;
    private final boolean enabled;
    private final String model;
    private final long daily;
    private final int rpm;
    private final int tpm;

    record Lease(UUID key, long fence) {}
    record Claim(UUID job, Lease lease, String model, Assessment assessment, Suggestion suggestion) {}
    record Location(UUID incident, String bank, String version, long epoch, String artifact, String input) {}
    record Job(String state, UUID key, long fence, boolean live, String model, String inputDigest,
               String policyDigest, String viewDigest, Assessment assessment, Suggestion suggestion) {}
    record Locked(Location location, Job job) {}
    record Pin(DiagnosisInput input, String inputDigest, String policyDigest) {}
    record Hypothesis(String id, String cause, List<String> evidence, List<String> counterEvidence) {}
    record Assessment(String status, String reason, List<Hypothesis> hypotheses) {
        boolean repairable() { return "REPAIRABLE".equals(status); }
        void validate() {
            if (status == null || reason == null || !Set.of("REPAIRABLE","NOT_REPAIRABLE","INSUFFICIENT_EVIDENCE").contains(status)
                    || !Set.of("REVIEWED_LOCATOR_CHANGE","NO_LAYOUT_CHANGE","AMBIGUOUS","MISSING_EVIDENCE").contains(reason)
                    || hypotheses == null || hypotheses.size() > 3
                    || (repairable() != "REVIEWED_LOCATOR_CHANGE".equals(reason))) throw invalid();
            var ids = new HashSet<String>();
            for (var hypothesis : hypotheses) {
                if (hypothesis == null || hypothesis.id() == null || !hypothesis.id().matches("h[1-3]")
                        || !ids.add(hypothesis.id())
                        || hypothesis.cause() == null || !Set.of("LOCATOR_CHANGED","NO_LAYOUT_CHANGE","OTHER").contains(hypothesis.cause())
                        || !references(hypothesis.evidence()) || !references(hypothesis.counterEvidence())) throw invalid();
            }
            if (repairable() && hypotheses.stream().noneMatch(RepairQueue::grounded)) throw invalid();
        }
    }
    record Suggestion(String status, String hypothesisId, String siteId, String replacementId) {
        boolean edit() { return "EDIT".equals(status); }
        void validate(Assessment assessment) {
            if (assessment == null || !assessment.repairable()) throw invalid();
            if (edit()) {
                if (!"site".equals(siteId) || !"replacement".equals(replacementId)
                        || assessment.hypotheses().stream().noneMatch(h -> h.id().equals(hypothesisId) && grounded(h))) {
                    throw invalid();
                }
            } else if (!"ABSTAIN".equals(status) || hypothesisId != null || siteId != null || replacementId != null) {
                throw invalid();
            }
        }
    }
    enum Stage { ROOT, PATCH }
    enum Outcome { SUCCESS, RETRYABLE, REFUSAL, INVALID_OUTPUT, PROVIDER_FAILED }
    private static final int INPUT_CAP = 8192;
    static final int MAX_SENDS_PER_JOB = 10;
    static final int MAX_SENDS_PER_STAGE = 5;
    static final int MAX_CLAIMS_PER_JOB = MAX_SENDS_PER_JOB;
    static final int MAX_JOB_INPUT_TOKENS = MAX_SENDS_PER_JOB * INPUT_CAP;
    static final int MAX_JOB_OUTPUT_TOKENS = 5 * (1000 + 2000);
    record Ticket(UUID ticket, int inputCap, int outputCap) {}
    record ModelResult(UUID ticket, Outcome outcome, Assessment assessment, Suggestion suggestion,
                       String requestId, Integer inputUsed, Integer outputUsed, Integer retryAfter,
                       String diagnostic, Integer providerStatus) {}

    RepairQueue(JdbcClient jdbc, ActivationLedger ledger, RepairEvidence evidence, SharedAiBudget sharedBudget,
                @Value("${incident.repair.enabled:false}") boolean enabled,
                @Value("${incident.repair.model:gpt-5.4-mini}") String model,
                @Value("${incident.repair.daily-micro:0}") long daily,
                @Value("${incident.repair.requests-per-minute:8}") int rpm,
                @Value("${incident.repair.tokens-per-minute:100000}") int tpm) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.evidence = evidence;
        this.sharedBudget = sharedBudget;
        this.enabled = enabled;
        this.model = model;
        this.daily = daily;
        this.rpm = rpm;
        this.tpm = tpm;
        if (enabled && (!Set.of("gpt-6.2-sol", "gpt-5.4-mini").contains(model)
                || daily < 0 || rpm < 1 || rpm > 10000 || tpm < 1 || tpm > 10000000)) throw invalid();
    }

    void enqueue(UUID diagnosis, String json) {
        if (!enabled) return;
        var input = decode(json, DiagnosisInput.class);
        var policy = evidence.policy(input);
        if (policy == null) return;
        String bank = input.failure().run().bankId();
        jdbc.sql("INSERT INTO repair_bank_gate VALUES (:bank) ON CONFLICT DO NOTHING").param("bank", bank).update();
        jdbc.sql("SELECT bank_id FROM repair_bank_gate WHERE bank_id=:bank FOR UPDATE")
                .param("bank", bank).query(String.class).single();
        jdbc.sql("""
                INSERT INTO repair_job(diagnosis_id,bank_id,input_digest,policy_digest,model)
                SELECT job_id,:bank,encode(sha256(convert_to(diagnosis_input::text,'UTF8')),'hex'),:policy,:model
                FROM diagnosis_job WHERE job_id=:id AND state='COMPLETED' AND preparation_status='READY'
                    AND (SELECT count(*) FROM repair_job WHERE bank_id=:bank AND state IN ('QUEUED','RETRY_WAIT','RUNNING'))<32
                ON CONFLICT (diagnosis_id) DO NOTHING
                """).param("id", diagnosis).param("bank", bank).param("policy", policy.digest()).param("model", model).update();
    }

    List<String> expiredSlots() {
        return jdbc.sql("""
                SELECT s.artifact_digest FROM repair_job j JOIN artifact_work_slot s ON s.repair_id=j.job_id
                WHERE j.state='RUNNING' AND j.lease_until<=clock_timestamp()
                ORDER BY j.lease_until LIMIT 16
                """).query(String.class).list();
    }

    @Transactional
    public void recover(String digest) {
        lockSlot(jdbc, digest);
        recoverSlot(jdbc, digest);
    }

    List<UUID> candidates() {
        jdbc.sql("""
                WITH expired AS (
                    SELECT x.job_id, r.epoch IS NULL OR r.state='RETIRED'
                       OR i.state NOT IN ('OPEN','NEEDS_REVIEW') AS cancelled
                    FROM repair_job x JOIN diagnosis_job j ON j.job_id=x.diagnosis_id
                    JOIN incident i ON i.incident_id=j.incident_id LEFT JOIN script_registration r
                        ON (r.bank_id,r.script_version,r.epoch)=(i.bank_id,i.script_version,i.epoch)
                    WHERE x.state IN ('QUEUED','RETRY_WAIT') AND
                       (x.created_at<=clock_timestamp()-interval '24 hours' OR x.claims>=:maxClaims
                        OR r.epoch IS NULL OR r.state='RETIRED' OR i.state NOT IN ('OPEN','NEEDS_REVIEW'))
                    LIMIT 32 FOR UPDATE OF x SKIP LOCKED
                ) UPDATE repair_job x SET state=CASE WHEN expired.cancelled THEN 'CANCELLED' ELSE 'EXPIRED' END,
                    terminal_reason='NO_LONGER_RUNNABLE' FROM expired WHERE x.job_id=expired.job_id
                """).param("maxClaims", MAX_CLAIMS_PER_JOB).update();
        return jdbc.sql("""
                SELECT x.job_id FROM repair_job x JOIN diagnosis_job j ON j.job_id=x.diagnosis_id
                JOIN incident i ON i.incident_id=j.incident_id JOIN script_registration r
                    ON (r.bank_id,r.script_version,r.epoch)=(i.bank_id,i.script_version,i.epoch)
                JOIN script_activation a ON (a.bank_id,a.script_version,a.epoch)=(i.bank_id,i.script_version,i.epoch)
                LEFT JOIN artifact_work_slot s ON s.artifact_digest=a.artifact_digest
                LEFT JOIN repair_job holder ON s.repair_id=holder.job_id
                WHERE r.state='ACTIVE' AND i.state IN ('OPEN','NEEDS_REVIEW') AND s.job_id IS NULL
                  AND (s.repair_id IS NULL OR holder.lease_until<=clock_timestamp())
                  AND NOT EXISTS (
                    SELECT 1 FROM diagnosis_job pending JOIN incident affected USING(incident_id)
                    JOIN script_registration registration USING(bank_id,script_version,epoch)
                    JOIN script_activation active USING(bank_id,script_version,epoch)
                    WHERE active.artifact_digest=a.artifact_digest AND pending.state='WAITING'
                      AND registration.state='ACTIVE' AND affected.state IN ('OPEN','NEEDS_REVIEW')
                      AND pending.available_at<=clock_timestamp()-interval '15 seconds')
                  AND x.model=:model AND x.claims<:maxClaims AND x.created_at>clock_timestamp()-interval '24 hours'
                  AND (x.state IN ('QUEUED','RETRY_WAIT') AND x.available_at<=clock_timestamp()
                    OR x.state='RUNNING' AND x.lease_until<=clock_timestamp())
                ORDER BY x.available_at, x.job_id LIMIT 8
                """).param("model", model).param("maxClaims", MAX_CLAIMS_PER_JOB).query(UUID.class).list();
    }

    @Transactional
    public Claim claim(UUID id) {
        var location = location(id);
        if (location == null || !eligible(location)) return null;
        lockSlot(jdbc, location.artifact());
        recoverSlot(jdbc, location.artifact());
        Long prior = jdbc.sql("""
                SELECT fence FROM artifact_work_slot WHERE artifact_digest=:digest AND job_id IS NULL AND repair_id IS NULL
                """).param("digest", location.artifact()).query(Long.class).optional().orElse(null);
        if (prior == null || diagnosisWaiting(location.artifact())) return null;
        var key = UUID.randomUUID();
        long fence = Math.addExact(prior, 1);
        int updated = jdbc.sql("""
                UPDATE repair_job SET state='RUNNING',claim_key=:key,fence=:fence,claims=claims+1,
                    view_digest=NULL,
                    attempt_until=clock_timestamp()+interval '150 seconds',
                    lease_until=clock_timestamp()+interval '60 seconds'
                WHERE job_id=:job AND state IN ('QUEUED','RETRY_WAIT') AND claims<:maxClaims AND model=:model
                    AND available_at<=clock_timestamp() AND created_at>clock_timestamp()-interval '24 hours'
                """).param("job", id).param("key", key).param("fence", fence).param("model", model)
                .param("maxClaims", MAX_CLAIMS_PER_JOB).update();
        if (updated == 0) return null;
        jdbc.sql("UPDATE artifact_work_slot SET repair_id=:job,fence=:fence WHERE artifact_digest=:digest")
                .param("job", id).param("fence", fence).param("digest", location.artifact()).update();
        var job = job(id);
        return new Claim(id, new Lease(key, fence), job.model(), job.assessment(), job.suggestion());
    }

    static void lockSlot(JdbcClient jdbc, String digest) {
        jdbc.sql("INSERT INTO artifact_work_slot(artifact_digest) VALUES (:digest) ON CONFLICT DO NOTHING")
                .param("digest", digest).update();
        jdbc.sql("SELECT fence FROM artifact_work_slot WHERE artifact_digest=:digest FOR UPDATE")
                .param("digest", digest).query(Long.class).single();
    }

    /** Caller owns the artifact row. A repair only has an external read/model call to abandon. */
    static void recoverSlot(JdbcClient jdbc, String digest) {
        var expired = jdbc.sql("""
                UPDATE repair_job x SET state=CASE WHEN x.claims>=:maxClaims OR x.created_at<=clock_timestamp()-interval '24 hours'
                        THEN 'EXPIRED' ELSE 'RETRY_WAIT' END,
                    terminal_reason=CASE WHEN x.claims>=:maxClaims THEN 'ATTEMPTS_EXHAUSTED' ELSE NULL END,
                    lease_until=NULL,claim_key=NULL,available_at=clock_timestamp()
                FROM artifact_work_slot s WHERE s.artifact_digest=:digest AND x.job_id=s.repair_id
                    AND x.fence=s.fence AND x.state='RUNNING' AND x.lease_until<=clock_timestamp()
                RETURNING x.job_id
                """).param("digest", digest).param("maxClaims", MAX_CLAIMS_PER_JOB).query(UUID.class).optional();
        expired.ifPresent(id -> jdbc.sql("UPDATE artifact_work_slot SET repair_id=NULL WHERE repair_id=:job")
                .param("job", id).update());
    }

    @Transactional
    public Pin pin(UUID id, Lease lease) {
        var locked = owns(id, lease);
        var location = locked.location();
        if (location.input() == null || !RepairEvidence.digest(location.input().getBytes(StandardCharsets.UTF_8))
                .equals(locked.job().inputDigest())) throw conflict();
        var input = decode(location.input(), DiagnosisInput.class);
        if (input.schemaVersion() != 1 || input.activationEpoch() != location.epoch()
                || !location.incident().equals(input.incidentId())
                || !location.bank().equals(input.failure().run().bankId())
                || !location.version().equals(input.failure().run().scriptVersion())
                || !location.artifact().equals(input.failure().run().artifactDigest())) throw conflict();
        return new Pin(input, locked.job().inputDigest(), locked.job().policyDigest());
    }

    @Transactional
    public void bindView(UUID id, Lease lease, String digest) {
        var job = owns(id, lease).job();
        if (job.viewDigest() != null && !job.viewDigest().equals(digest)) throw conflict();
        jdbc.sql("UPDATE repair_job SET view_digest=:view WHERE job_id=:job")
                .param("job", id).param("view", digest).update();
    }

    @Transactional
    public void renew(UUID id, Lease lease) {
        owns(id, lease);
        int updated = jdbc.sql("""
                UPDATE repair_job SET lease_until=least(attempt_until,clock_timestamp()+interval '60 seconds')
                WHERE job_id=:job AND lease_until>clock_timestamp()
                """).param("job", id).update();
        if (updated == 0) throw conflict();
    }

    @Transactional
    public Ticket reserve(UUID id, Lease lease, Stage stage, String view) {
        var locked = owns(id, lease);
        if (stage == null) throw invalid();
        int inputCap = INPUT_CAP;
        var job = locked.job();
        if (view == null || !view.equals(job.viewDigest()) || job.suggestion() != null
                || (stage == Stage.ROOT) != (job.assessment() == null)
                || (stage == Stage.PATCH && !job.assessment().repairable())) throw conflict();
        int output = stage == Stage.ROOT ? 1000 : 2000;
        int cost = job.model().equals("gpt-5.4-mini") ? inputCap + 5 * output : 2 * inputCap + 10 * output;
        lockQuota();
        var sent = jdbc.sql("""
                SELECT count(*),count(*) FILTER(WHERE stage=:stage),
                       coalesce(sum(input_cap),0),coalesce(sum(output_cap),0)
                FROM repair_send WHERE job_id=:job
                """).param("job", id).param("stage", stage.name())
                .query((row, n) -> new long[]{row.getLong(1), row.getLong(2), row.getLong(3), row.getLong(4)}).single();
        boolean allowed = withinJobBudget(sent[0], sent[1], sent[2], sent[3], inputCap, output);
        if (!allowed) throw capacity("JOB_MODEL_BUDGET");
        if (jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM repair_send WHERE job_id=:job AND settled_at IS NULL
                              AND created_at>clock_timestamp()-interval '65 seconds')
                """).param("job", id).query(Boolean.class).single()) throw capacity("GLOBAL_MODEL_BUDGET");
        boolean global = sharedBudget.allows(cost) && jdbc.sql("""
                SELECT coalesce(sum(cost_micro),0)+:cost<=:daily
                   AND count(*) FILTER(WHERE created_at>clock_timestamp()-interval '1 minute')<:rpm
                   AND coalesce(sum(input_cap+output_cap) FILTER(WHERE created_at>clock_timestamp()-interval '1 minute'),0)
                         +:tokens<=:tpm
                   AND count(*) FILTER(WHERE (settled_at IS NULL OR outcome='RETRYABLE')
                         AND created_at>clock_timestamp()-interval '65 seconds')<4
                FROM repair_send WHERE created_at>=clock_timestamp()-interval '24 hours'
                """).param("cost", cost).param("daily", daily).param("rpm", rpm).param("tokens", inputCap + output)
                .param("tpm", tpm).query(Boolean.class).single();
        if (!global) throw capacity("GLOBAL_MODEL_BUDGET");
        UUID ticket = jdbc.sql("""
                INSERT INTO repair_send(job_id,fence,stage,input_cap,output_cap,cost_micro)
                SELECT :job,:fence,:stage,:input,:output,:cost FROM repair_job
                WHERE job_id=:job AND lease_until>clock_timestamp()+interval '5 seconds' RETURNING ticket
                """).param("job", id).param("fence", lease.fence()).param("stage", stage.name())
                .param("input", inputCap).param("output", output).param("cost", cost)
                .query(UUID.class).optional().orElseThrow(RepairQueue::conflict);
        return new Ticket(ticket, inputCap, output);
    }

    @Transactional
    public void result(UUID id, Lease lease, ModelResult result) {
        var locked = ownsOrTerminal(id, lease);
        var job = locked.job();
        if (result.ticket() == null || result.outcome() == null
                || (result.requestId() != null && !result.requestId().matches("(?:req|msg)_[A-Za-z0-9_-]{1,92}"))
                || outOfBounds(result.inputUsed(), 16000) || outOfBounds(result.outputUsed(), 2000)
                || outOfBounds(result.providerStatus(), 599) || result.providerStatus() != null && result.providerStatus() < 100
                || result.diagnostic() != null && !java.util.Arrays.stream(InvestigationContract.Diagnostic.values())
                    .anyMatch(value -> value.name().equals(result.diagnostic()))
                || outOfBounds(result.retryAfter(), 30)) throw invalid();
        String hash = RepairEvidence.digest(json(result).getBytes(StandardCharsets.UTF_8));
        var ticket = jdbc.sql("""
                SELECT stage,result_digest,input_cap,output_cap FROM repair_send WHERE ticket=:ticket AND job_id=:job AND fence=:fence
                """).param("ticket", result.ticket()).param("job", id).param("fence", lease.fence())
                .query((row, n) -> new Send(Stage.valueOf(row.getString(1)), row.getString(2), row.getInt(3), row.getInt(4)))
                .optional().orElseThrow(RepairQueue::conflict);
        if (hash.equals(ticket.resultDigest())) return;
        if (!job.live() || ticket.resultDigest() != null) throw conflict();
        if (outOfBounds(result.inputUsed(), ticket.inputCap()) || outOfBounds(result.outputUsed(), ticket.outputCap())) {
            throw invalid();
        }
        if (result.outcome() == Outcome.SUCCESS) {
            if (ticket.stage() == Stage.ROOT && result.assessment() != null && result.suggestion() == null) {
                result.assessment().validate();
                jdbc.sql("UPDATE repair_job SET assessment=CAST(:value AS jsonb) WHERE job_id=:job")
                        .param("value", json(result.assessment())).param("job", id).update();
                if (!result.assessment().repairable()) finish(id, "ABSTAINED", result.assessment().status(), 0);
            } else if (ticket.stage() == Stage.PATCH && result.suggestion() != null && result.assessment() == null) {
                result.suggestion().validate(job.assessment());
                jdbc.sql("UPDATE repair_job SET suggestion=CAST(:value AS jsonb) WHERE job_id=:job")
                        .param("value", json(result.suggestion())).param("job", id).update();
                if (!result.suggestion().edit()) finish(id, "ABSTAINED", "PATCH_ABSTAINED", 0);
            } else throw invalid();
        } else {
            if (result.assessment() != null || result.suggestion() != null) throw invalid();
            if (result.outcome() == Outcome.RETRYABLE) {
                int delay = Math.max(2, result.retryAfter() == null ? 0 : result.retryAfter());
                finish(id, "RETRY_WAIT", "PROVIDER_RETRY", delay);
            } else {
                finish(id, "BLOCKED", result.outcome().name(), 0);
            }
        }
        jdbc.sql("""
                UPDATE repair_send SET settled_at=clock_timestamp(),result_digest=:hash,outcome=:outcome,
                    request_id=:request,input_used=:input,output_used=:output,diagnostic=:diagnostic,
                    provider_status=:providerStatus WHERE ticket=:ticket
                """).param("hash", hash).param("outcome", result.outcome().name()).param("request", result.requestId())
                .param("input", result.inputUsed()).param("output", result.outputUsed())
                .param("diagnostic", result.diagnostic()).param("providerStatus", result.providerStatus())
                .param("ticket", result.ticket()).update();
    }

    @Transactional
    public void stop(UUID id, Lease lease, String reason) {
        owns(id, lease);
        switch (reason) {
            case "EVIDENCE_UNAVAILABLE" -> finish(id, "RETRY_WAIT", reason, 30);
            case "GLOBAL_MODEL_BUDGET" -> {
                // Capacity waits before a send should not exhaust the execution-attempt budget.
                jdbc.sql("""
                        UPDATE repair_job SET claims=claims-1 WHERE job_id=:job
                          AND NOT EXISTS (SELECT 1 FROM repair_send WHERE job_id=:job AND fence=:fence)
                        """).param("job", id).param("fence", lease.fence()).update();
                finish(id, "RETRY_WAIT", reason, 30);
            }
            case "INSUFFICIENT_EVIDENCE" -> finish(id, "ABSTAINED", reason, 0);
            case "EVIDENCE_INVALID", "JOB_MODEL_BUDGET", "INVALID_OUTPUT" -> finish(id, "BLOCKED", reason, 0);
            default -> throw invalid();
        }
    }

    @Transactional
    public String publish(UUID id, Lease lease, String view, RepairEvidence.Patch patch) {
        var job = ownsOrTerminal(id, lease).job();
        if (!view.equals(job.viewDigest()) || job.suggestion() == null || !job.suggestion().edit()) throw conflict();
        if (job.state().equals("PROPOSED")) {
            return proposal(id);
        }
        if (!job.live()) throw conflict();
        int inserted = jdbc.sql("""
                INSERT INTO repair_proposal(job_id,fence,source_sha256,patch_sha256,diff)
                SELECT :job,:fence,:source,:hash,:diff FROM repair_job WHERE job_id=:job AND lease_until>clock_timestamp()
                """).param("job", id).param("fence", lease.fence()).param("source", patch.sourceDigest())
                .param("hash", patch.patchDigest()).param("diff", patch.diff()).update();
        if (inserted == 0) throw conflict();
        finish(id, "PROPOSED", "VALIDATED", 0);
        return patch.patchDigest();
    }

    @Transactional
    public String receipt(UUID id, Lease lease) {
        return ownsOrTerminal(id, lease).job().state().equals("PROPOSED") ? proposal(id) : null;
    }

    private String proposal(UUID id) {
        return jdbc.sql("SELECT patch_sha256 FROM repair_proposal WHERE job_id=:job")
                .param("job", id).query(String.class).single();
    }

    private Locked owns(UUID id, Lease lease) {
        var locked = ownsOrTerminal(id, lease);
        if (!locked.job().live()) throw conflict();
        return locked;
    }

    private Locked ownsOrTerminal(UUID id, Lease lease) {
        var location = location(id);
        if (location == null || !eligible(location)) throw conflict();
        lockSlot(jdbc, location.artifact());
        var job = job(id);
        if (lease == null || lease.key() == null || !lease.key().equals(job.key()) || lease.fence() != job.fence()) throw conflict();
        if (job.state().equals("RUNNING") && !jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM artifact_work_slot WHERE artifact_digest=:digest AND repair_id=:job AND fence=:fence)
                """).param("digest", location.artifact()).param("job", id).param("fence", lease.fence())
                .query(Boolean.class).single()) throw conflict();
        return new Locked(location, job);
    }

    private void finish(UUID id, String state, String reason, int delay) {
        jdbc.sql("""
                UPDATE repair_job SET state=:state,lease_until=NULL,terminal_reason=:reason,
                    available_at=clock_timestamp()+(:delay*interval '1 second') WHERE job_id=:job
                """).param("job", id).param("state", state).param("reason", reason).param("delay", delay).update();
        jdbc.sql("UPDATE artifact_work_slot SET repair_id=NULL WHERE repair_id=:job").param("job", id).update();
    }

    private boolean eligible(Location location) {
        var registration = ledger.lock(new ActivationLedger.Slot(location.bank(), location.version())).orElseThrow();
        if (registration.epoch() != location.epoch() || !registration.state().equals("ACTIVE")) return false;
        return IncidentIntake.eligible(jdbc.sql("SELECT state FROM incident WHERE incident_id=:id FOR UPDATE")
                .param("id", location.incident()).query(String.class).single());
    }

    private Location location(UUID id) {
        return jdbc.sql("""
                SELECT i.incident_id,i.bank_id,i.script_version,i.epoch,a.artifact_digest,j.diagnosis_input::text
                FROM repair_job x JOIN diagnosis_job j ON j.job_id=x.diagnosis_id
                    JOIN incident i ON i.incident_id=j.incident_id
                    JOIN script_activation a ON (a.bank_id,a.script_version,a.epoch)=(i.bank_id,i.script_version,i.epoch)
                WHERE x.job_id=:id
                """).param("id", id).query((row, n) -> new Location(row.getObject(1, UUID.class),
                row.getString(2), row.getString(3), row.getLong(4), row.getString(5), row.getString(6)))
                .optional().orElse(null);
    }

    private Job job(UUID id) {
        return jdbc.sql("""
                SELECT state,claim_key,fence,lease_until>clock_timestamp() AND created_at>clock_timestamp()-interval '24 hours',
                    model,input_digest,policy_digest,view_digest,assessment::text,suggestion::text
                FROM repair_job WHERE job_id=:job FOR UPDATE
                """).param("job", id).query((row, n) -> new Job(row.getString(1),row.getObject(2, UUID.class),
                row.getLong(3),row.getBoolean(4),row.getString(5),row.getString(6),row.getString(7),row.getString(8),
                decode(row.getString(9), Assessment.class),decode(row.getString(10), Suggestion.class))).single();
    }

    private boolean diagnosisWaiting(String digest) {
        return jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM diagnosis_job j JOIN incident i USING(incident_id)
                    JOIN script_registration r USING(bank_id,script_version,epoch)
                    JOIN script_activation a USING(bank_id,script_version,epoch)
                    WHERE a.artifact_digest=:digest AND j.state='WAITING' AND r.state='ACTIVE'
                      AND i.state IN ('OPEN','NEEDS_REVIEW') AND j.available_at<=clock_timestamp()-interval '15 seconds')
                """).param("digest", digest).query(Boolean.class).single();
    }

    private void lockQuota() {
        String settings = daily + "/" + rpm + "/" + tpm;
        jdbc.sql("INSERT INTO repair_quota(settings) VALUES (:settings) ON CONFLICT DO NOTHING")
                .param("settings", settings).update();
        String active = jdbc.sql("SELECT settings FROM repair_quota FOR UPDATE").query(String.class).single();
        if (!settings.equals(active)) throw capacity("GLOBAL_MODEL_BUDGET");
    }

    static boolean withinJobBudget(long sends, long stageSends, long input, long output,
                                   int nextInput, int nextOutput) {
        return sends < MAX_SENDS_PER_JOB && stageSends < MAX_SENDS_PER_STAGE
                && input + nextInput <= MAX_JOB_INPUT_TOKENS
                && output + nextOutput <= MAX_JOB_OUTPUT_TOKENS;
    }

    private record Send(Stage stage, String resultDigest, int inputCap, int outputCap) {}
    private static boolean outOfBounds(Integer n, int max) { return n != null && (n < 0 || n > max); }
    private static boolean references(List<String> refs) {
        return refs != null && refs.size() <= 3 && refs.stream().allMatch(
                ref -> ref != null && Set.of("baseline","failure","source").contains(ref))
                && new HashSet<>(refs).size() == refs.size();
    }
    private static boolean grounded(Hypothesis h) {
        return h.cause().equals("LOCATOR_CHANGED") && h.evidence().containsAll(List.of("baseline","failure","source"));
    }
    private static String json(Object value) { return FailureEvent.JSON.writeValueAsString(value); }
    private static <T> T decode(String value, Class<T> type) {
        return value == null ? null : FailureEvent.JSON.readValue(value, type);
    }
    static ResponseStatusException conflict() { return new ResponseStatusException(HttpStatus.CONFLICT); }
    static ResponseStatusException invalid() { return new ResponseStatusException(HttpStatus.BAD_REQUEST); }
    private static ResponseStatusException capacity(String kind) {
        return new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, kind);
    }
}
