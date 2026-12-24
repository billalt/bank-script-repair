package local.bankscriptrepair.incident;

import local.bankscriptrepair.observability.RepairTelemetry;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import local.bankscriptrepair.hintsdk.FailureContext;
import tools.jackson.databind.JsonNode;

import static local.bankscriptrepair.incident.InvestigationContract.*;

@Component
@ConditionalOnProperty(name = "incident.investigation.enabled", havingValue = "true")
class InvestigationQueue {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(InvestigationQueue.class);
    private static final String CORRECTABLE_OUTPUT = "CORRECTABLE_OUTPUT";
    private final JdbcClient jdbc;
    private final ActivationLedger ledger;
    private final InvestigationEvidence evidence;
    private final SharedAiBudget sharedBudget;
    private final String model;
    private final String repairModel;
    private final boolean repairEnabled;
    private final long daily;
    private final int rpm;
    private final boolean offline;

    record Admission(UUID diagnosis, UUID job, int version, String operationalId) {
        Admission(UUID diagnosis, UUID job, int version) { this(diagnosis, job, version, null); }
    }
    record EvidenceRequirement(UUID codingJob, String question) {}
    record Status(String state, String reason, JsonNode result, List<Turn> turns, String diagnostic,
                  List<EvidenceRequirement> codingEvidenceRequirements, String operationalId) {}
    record Work(Pin pin, Turn turn) {}
    enum HistoryDecision { INCLUDED, CONTEXT_LIMIT, INSUFFICIENT_SUMMARY, NOT_AVAILABLE_AT_RENDER, NO_LONGER_ELIGIBLE }
    record PromptAllocation(int inputUnits, int targetUnits, int currentOnlyUnits,
                            Map<UUID, HistoryDecision> decisions) {}
    record RequestBinding(String packageDigest, String requestDigest, int inputUnits,
                          PromptAllocation promptAllocation) {
        RequestBinding(String packageDigest, String requestDigest, int inputUnits) {
            this(packageDigest, requestDigest, inputUnits, null);
        }
    }
    record Capacity(long reservedMicro, long requestsPerMinute, long unsettledRecent) {}
    static final class LimitExceeded extends ResponseStatusException {
        final String code;
        LimitExceeded(String code) {
            super(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS);
            this.code = code;
        }
    }
    private record Binding(UUID diagnosis, UUID incident, String bank, String version, long epoch, String artifact,
                           String revision, EvidenceReference anchor, EvidenceReference baseline, FailureContext context,
                           String finding, String preparation, boolean inputConsistent) {}
    private record Job(UUID id, UUID diagnosis, Pin pin, String model, String state, String reason, UUID key, long fence,
                       boolean live, boolean expired, UUID parent) {}
    private record Send(UUID ticket, int step, long fence, boolean settled, boolean uncertainLive, String outcome) {}

    InvestigationQueue(JdbcClient jdbc, ActivationLedger ledger, InvestigationEvidence evidence,
                       SharedAiBudget sharedBudget,
                       @Value("${incident.investigation.model:gpt-6.2-sol}") String model,
                       @Value("${incident.java-repair.model:gpt-6.2-sol}") String repairModel,
                       @Value("${incident.java-repair.enabled:false}") boolean repairEnabled,
                       @Value("${incident.investigation.daily-micro:0}") long daily,
                       @Value("${incident.investigation.requests-per-minute:8}") int rpm,
                       @Value("${incident.investigation.offline:false}") boolean offline) {
        require(List.of("gpt-5.4-mini", "gpt-6.2-sol").contains(model) && daily >= 0 && rpm >= 1 && rpm <= 60);
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.evidence = evidence;
        this.sharedBudget = sharedBudget;
        reservationMicro(repairModel);
        this.model = model;
        this.repairModel = repairModel;
        this.repairEnabled = repairEnabled;
        this.daily = daily;
        this.rpm = rpm;
        this.offline = offline;
    }

    @Transactional
    public Admission admit(UUID diagnosis) {
        var binding = binding(diagnosis);
        if (!active(binding) || binding.anchor() == null) throw RepairQueue.conflict();
        requireEligible(binding);
        var anchor = binding.anchor();
        var run = anchor.run();
        require(run.bankId().equals(binding.bank()) && run.scriptVersion().equals(binding.version())
                && run.artifactDigest().equals(binding.artifact()) && run.artifactRevision().equals(binding.revision())
                && "FAILURE".equals(anchor.outcome().name()));
        var baseline = binding.baseline();
        require(baseline == null || baseline.baselineFor(anchor));
        var classification = evidence.trustedContext(binding.artifact(), binding.context());
        lockQuota();
        var existing = jdbc.sql("SELECT job_id FROM investigation_job WHERE incident_id=:incident AND parent_investigation IS NULL AND manual_parent IS NULL AND retry_of IS NULL")
                .param("incident", binding.incident()).query(UUID.class).optional();
        if (existing.isPresent()) {
            var prior = job(existing.orElseThrow(), false);
            var previous = prior.pin();
            var bound = new Pin(VERSION, binding.incident(), binding.epoch(), anchor, baseline,
                    classification, previous.source());
            if (!diagnosis.equals(prior.diagnosis()) || !bound.equals(previous)
                    || !evidence.authorizes(binding.bank(), binding.artifact(), previous.source(), anchor.operation()))
                throw RepairQueue.conflict();
            return new Admission(diagnosis, prior.id(), VERSION);
        }
        var source = evidence.authorizedSource(binding.bank(), binding.artifact(), anchor.operation());
        var pin = new Pin(VERSION, binding.incident(), binding.epoch(), anchor, baseline, classification, source);
        return enqueue(binding, pin, model, null);
    }

    @Transactional
    public Admission retry(UUID priorId, UUID requestId, boolean providerReady) {
        if (requestId == null) throw RepairQueue.invalid();
        var prior = job(priorId, true);
        if (prior.parent() != null) throw RepairQueue.conflict();
        int priorTurns = jdbc.sql("SELECT count(*) FROM investigation_turn WHERE job_id=:id")
                .param("id", priorId).query(Integer.class).single();
        boolean settled = jdbc.sql("SELECT count(*) FILTER (WHERE settled_at IS NULL)=0 FROM investigation_turn WHERE job_id=:id")
                .param("id", priorId).query(Boolean.class).single();
        if (!retryableInvestigationAttempt(prior.state(), prior.reason(), priorTurns, settled, providerReady))
            throw RepairQueue.conflict();
        var binding = binding(prior.diagnosis());
        if (!active(binding) || !pinMatches(prior, binding)) throw RepairQueue.conflict();
        requireEligible(binding);

        lockQuota();
        var repeated = jdbc.sql("""
                SELECT retry_of,job_id FROM investigation_job WHERE retry_request_id=:request
                """).param("request", requestId).query((row,n) -> new UUID[]{
                row.getObject(1, UUID.class), row.getObject(2, UUID.class)}).optional();
        if (repeated.isPresent()) {
            var value = repeated.orElseThrow();
            if (!priorId.equals(value[0])) throw RepairQueue.conflict();
            return new Admission(prior.diagnosis(), value[1], VERSION);
        }
        var priorRetry = jdbc.sql("SELECT job_id FROM investigation_job WHERE retry_of=:job")
                .param("job", priorId).query(UUID.class).optional();
        if (priorRetry.isPresent()) throw RepairQueue.conflict();
        boolean activeAttempt = jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM investigation_job WHERE incident_id=:incident
                    AND state IN ('QUEUED','RUNNING') AND deadline>clock_timestamp())
                """).param("incident", binding.incident()).query(Boolean.class).single();
        if (activeAttempt) throw RepairQueue.conflict();
        boolean room = jdbc.sql("""
                SELECT count(*)<64 AND count(*) FILTER (WHERE pin->'anchor'->'run'->>'bankId'=:bank)<8
                FROM investigation_job WHERE state IN ('QUEUED','RUNNING') AND deadline>clock_timestamp()
                """).param("bank", binding.bank()).query(Boolean.class).single();
        if (!room) throw limited();
        UUID retry = jdbc.sql("""
                INSERT INTO investigation_job(incident_id,diagnosis_id,pin,model,retry_of,retry_request_id)
                VALUES (:incident,:diagnosis,CAST(:pin AS jsonb),:model,:prior,:request) RETURNING job_id
                """).param("incident", binding.incident()).param("diagnosis", prior.diagnosis())
                .param("pin", json(prior.pin())).param("model", model).param("prior", priorId)
                .param("request", requestId).query(UUID.class).single();
        return new Admission(prior.diagnosis(), retry, VERSION);
    }

    @Transactional
    public Admission admitRepair(UUID investigation) {
        requireRepairEnabled();
        var parent = job(investigation, false);
        var binding = binding(parent.diagnosis());
        if (parent.parent() != null || !"COMPLETED".equals(parent.state()) || !active(binding)
                || !pinMatches(parent, binding) || findings(investigation).disposition() != Disposition.FINDINGS)
            throw RepairQueue.conflict();
        requireEligible(binding);
        lockQuota();
        var existing = jdbc.sql("SELECT job_id FROM investigation_job WHERE parent_investigation=:id AND manual_parent IS NULL AND retry_of IS NULL")
                .param("id", investigation).query(UUID.class).optional();
        return existing.map(id -> new Admission(parent.diagnosis(), id, VERSION))
                .orElseGet(() -> enqueue(binding, parent.pin(), repairModel, investigation));
    }

    @Transactional
    public Admission retryRepair(UUID priorId, UUID requestId, boolean providerReady) {
        requireRepairEnabled();
        if (requestId == null) throw RepairQueue.invalid();
        var prior = job(priorId, true);
        if (prior.parent() == null) throw RepairQueue.conflict();
        var root = job(prior.parent(), true);
        var binding = binding(prior.diagnosis());
        if (root.parent() != null || !"COMPLETED".equals(root.state()) || !active(binding)
                || !pinMatches(root, binding) || !pinMatches(prior, binding)
                || findings(root.id()).disposition() != Disposition.FINDINGS) throw RepairQueue.conflict();
        requireEligible(binding);
        int turns = jdbc.sql("SELECT count(*) FROM investigation_turn WHERE job_id=:id")
                .param("id", priorId).query(Integer.class).single();
        boolean settled = jdbc.sql("SELECT count(*) FILTER (WHERE settled_at IS NULL)=0 FROM investigation_turn WHERE job_id=:id")
                .param("id", priorId).query(Boolean.class).single();
        // Old coding workers used one terminal code for range errors and authorization failures.
        // Require explicit readiness for that legacy code. Every successor gets fresh authorization checks.
        boolean legacyRepairDiagnostic = "INVALID_OUTPUT".equals(prior.reason()) && jdbc.sql("""
                SELECT COALESCE((SELECT diagnostic='TOOL_DECISION_INVALID' AND outcome='INVALID_OUTPUT'
                    FROM investigation_turn WHERE job_id=:id ORDER BY step DESC LIMIT 1), false)
                """).param("id", priorId).query(Boolean.class).single();
        if (!retryableCodingAttempt(prior.state(), prior.reason(), turns, settled, providerReady, legacyRepairDiagnostic))
            throw RepairQueue.conflict();
        var repeated = jdbc.sql("SELECT retry_of,job_id FROM investigation_job WHERE retry_request_id=:request")
                .param("request", requestId).query((row,n) -> new UUID[]{row.getObject(1, UUID.class), row.getObject(2, UUID.class)}).optional();
        if (repeated.isPresent()) {
            var value = repeated.orElseThrow();
            if (!priorId.equals(value[0])) throw RepairQueue.conflict();
            return new Admission(prior.diagnosis(), value[1], VERSION);
        }
        var latest = jdbc.sql("SELECT job_id FROM investigation_job WHERE parent_investigation=:parent AND manual_parent IS NULL ORDER BY created_at DESC,job_id DESC LIMIT 1")
                .param("parent", root.id()).query(UUID.class).optional().orElseThrow(RepairQueue::conflict);
        if (!latest.equals(priorId)) throw RepairQueue.conflict();
        lockQuota();
        if ("BUDGET_LIMIT".equals(prior.reason()) && !sharedBudget.allows(reservationMicro(repairModel, offline)))
            throw new LimitExceeded("BUDGET_LIMIT");
        if (jdbc.sql("SELECT EXISTS(SELECT 1 FROM investigation_job WHERE retry_of=:job)")
                .param("job", priorId).query(Boolean.class).single()) throw RepairQueue.conflict();
        if (jdbc.sql("SELECT EXISTS(SELECT 1 FROM investigation_job WHERE parent_investigation=:parent AND manual_parent IS NULL AND state IN ('QUEUED','RUNNING') AND deadline>clock_timestamp())")
                .param("parent", root.id()).query(Boolean.class).single()) throw RepairQueue.conflict();
        boolean room = jdbc.sql("SELECT count(*)<64 AND count(*) FILTER (WHERE pin->'anchor'->'run'->>'bankId'=:bank)<8 FROM investigation_job WHERE state IN ('QUEUED','RUNNING') AND deadline>clock_timestamp()")
                .param("bank", binding.bank()).query(Boolean.class).single();
        if (!room) throw limited();
        UUID successor = jdbc.sql("""
                INSERT INTO investigation_job(incident_id,diagnosis_id,pin,model,parent_investigation,retry_of,retry_request_id)
                VALUES (:incident,:diagnosis,CAST(:pin AS jsonb),:model,:parent,:prior,:request) RETURNING job_id
                """).param("incident", binding.incident()).param("diagnosis", prior.diagnosis()).param("pin", json(root.pin()))
                .param("model", repairModel).param("parent", root.id()).param("prior", priorId).param("request", requestId)
                .query(UUID.class).single();
        return new Admission(prior.diagnosis(), successor, VERSION);
    }

    private Admission enqueue(Binding binding, Pin pin, String chosenModel, UUID parent) {
        boolean room = jdbc.sql("""
                SELECT count(*)<64 AND count(*) FILTER (WHERE pin->'anchor'->'run'->>'bankId'=:bank)<8
                FROM investigation_job WHERE state IN ('QUEUED','RUNNING') AND deadline>clock_timestamp()
                """).param("bank", binding.bank()).query(Boolean.class).single();
        if (!room) throw limited();
        UUID id = jdbc.sql("""
                INSERT INTO investigation_job(incident_id,diagnosis_id,pin,model,parent_investigation)
                VALUES (:incident,:diagnosis,CAST(:pin AS jsonb),:model,:parent) RETURNING job_id
                """).param("incident", binding.incident()).param("diagnosis", binding.diagnosis()).param("pin", json(pin))
                .param("model", chosenModel).param("parent", parent).query(UUID.class).single();
        return new Admission(binding.diagnosis(), id, VERSION);
    }

    List<UUID> candidates(boolean repair) {
        if (repair) requireRepairEnabled();
        return jdbc.sql("""
                SELECT next.job_id FROM investigation_job next
                WHERE (next.parent_investigation IS NOT NULL)=:repair
                    AND (next.state='QUEUED' OR (next.state='RUNNING' AND next.lease_until<=clock_timestamp()))
                    AND (next.deadline<=clock_timestamp() OR NOT EXISTS (
                        SELECT 1 FROM investigation_job running WHERE running.state='RUNNING'
                            AND running.lease_until>clock_timestamp()
                            AND running.pin->'anchor'->'run'->>'bankId'=next.pin->'anchor'->'run'->>'bankId'))
                ORDER BY next.created_at, next.job_id LIMIT 16
                """).param("repair", repair).query(UUID.class).list();
    }

    @Transactional
    public RepairClaim claim(UUID id) {
        var initial = job(id, false);
        var binding = binding(initial.diagnosis());
        boolean eligible = active(binding);
        var job = job(id, true);
        if (!List.of("QUEUED", "RUNNING").contains(job.state()) || job.live()) return null;
        if (!eligible || !pinMatches(job, binding)) {
            finish(id, "CANCELLED", "ACTIVATION_CHANGED", null);
            return null;
        }
        if (!triage(binding).repairEligible()) {
            finish(id, "BLOCKED", "INVESTIGATION_EVIDENCE_MISSING", null);
            return null;
        }
        if (job.expired() || job.fence() >= 5) {
            String reason = job.expired() ? "ABSOLUTE_DEADLINE_EXCEEDED" : "RECOVERY_ATTEMPTS_EXCEEDED";
            LOG.warn(
                    "job={} operationalId={} agent={} component=incident-manager operation=claim failure={} fence={} lease=EXPIRED",
                    id, operationalId(id), job.parent() == null ? "investigation" : "coding", reason, job.fence());
            finish(id, "EXPIRED", reason, null);
            return null;
        }
        lockQuota();
        boolean room = jdbc.sql("""
                SELECT count(*)<4 AND count(*) FILTER (WHERE pin->'anchor'->'run'->>'bankId'=:bank)=0
                FROM investigation_job WHERE state='RUNNING' AND lease_until>clock_timestamp()
                """).param("bank", binding.bank()).query(Boolean.class).single();
        if (!room) return null;
        RepairContext repair = null;
        if (job.parent() != null) {
            var packet = collectedEvidence(job.parent(), job.pin());
            var findings = findings(job.parent());
            var parent = parentEvidence(job);
            var task = taskPackage(job, packet, findings, parent);
            if (!"READY".equals(task.readinessStatus())) {
                finish(id, "BLOCKED", "CODING_EVIDENCE_MISSING", null);
                return null;
            }
            repair = new RepairContext(job.parent(), findings, parent, packet, task.sourceFiles(), task);
        }
        UUID key = UUID.randomUUID();
        long fence = job.fence() + 1;
        jdbc.sql("""
                UPDATE investigation_job SET state='RUNNING',claim_key=:key,fence=:fence,
                    lease_until=least(deadline,clock_timestamp()+interval '75 seconds') WHERE job_id=:id
                """).param("key", key).param("fence", fence).param("id", id).update();
        var last = last(id);
        int lastStep = last == null ? 0 : last.step();
        var collected = job.parent() == null ? collectedEvidence(id, job.pin()) : null;
        if (collected != null && !readyForInvestigation(job.pin(), collected)) {
            finish(id, "BLOCKED", "INVESTIGATION_EVIDENCE_MISSING", null);
            return null;
        }
        return new RepairClaim(new Claim(VERSION, id, new Lease(key, fence), job.model(), lastStep,
                history(id), correction(id, lastStep), collected), repair);
    }

    private boolean readyForInvestigation(Pin pin, InvestigationEvidence.Packet packet) {
        if (!evidence.hasVerifiedRuntimeAndCaptures(packet)) return false;
        if (pin.anchor().operation() == local.bankscriptrepair.bankscript.api.BankOperation.LOGIN && evidence.hasBehavioralProfile()) {
            var forms = evidence.verifiedForms(pin);
            return CodingTaskPackage.reviewedFormShape(forms.current(), forms.baseline(), forms.unchangedSanitizedControls());
        }
        if (!evidence.usesPreparedSelectorProfile(pin)) return true;
        return CodingTaskPackage.verifiedIdChange(packet)
                && packet.items().stream().anyMatch(item ->
                        "PARSER_COMPATIBILITY".equals(item.kind()) && "OK".equals(item.status()))
                && packet.items().stream().anyMatch(item -> "RUNTIME".equals(item.kind())
                        && item.data().path("events").valueStream().anyMatch(event -> "MATCH_COUNT".equals(event.path("kind").asText())
                                && event.path("count").asInt(-1) == 0))
                && packet.items().stream().anyMatch(item -> "SOURCE".equals(item.kind())
                        && "FAILURE_REFERENCE".equals(item.data().path("role").asText())
                        && item.data().path("file").path("editable").asBoolean());
    }

    private CodingTaskPackage taskPackage(Job job, InvestigationEvidence.Packet packet, Findings findings, List<Turn> parent) {
        var stored = storedPackage(job.id());
        if (stored != null) {
            if (!stored.verifies(job.parent(), job.pin(), findings, packet)) throw RepairQueue.conflict();
            return stored;
        }
        try (var span = RepairTelemetry.linked("coding.package", RepairTelemetry.anchor("agent", job.parent()))) {
            return storePackage(job, packet, findings, parent, span);
        }
    }

    private CodingTaskPackage storePackage(Job job, InvestigationEvidence.Packet packet, Findings findings, List<Turn> parent,
                                           RepairTelemetry.Span span) {
        var task = CodingTaskPackage.prepare(job.parent(), job.pin(), findings, packet, parent, evidence);
        String display = jdbc.sql("""
                INSERT INTO coding_task_package(package_id,coding_job,investigation_id,package_digest,manifest)
                VALUES (:package,:job,:investigation,:digest,CAST(:manifest AS jsonb)) RETURNING operational_id
                """).param("package", task.packageId()).param("job", job.id()).param("investigation", job.parent())
                .param("digest", task.packageDigest()).param("manifest", FailureEvent.JSON.writeValueAsString(task)).query(String.class).single();
        span.identity(display, task.packageId());
        LOG.info("component=incident-manager operation=prepare-package packageId={} operationalId={} codingJobId={}",
                task.packageId(), display, job.id());
        return task;
    }

    private CodingTaskPackage storedPackage(UUID id) {
        return jdbc.sql("SELECT manifest::text,package_id,package_digest FROM coding_task_package WHERE coding_job=:id")
                .param("id", id).query((row, index) -> {
                    var task = CodingTaskPackage.decode(row.getString(1));
                    if (!task.packageId().equals(row.getObject(2, UUID.class))
                            || !task.packageDigest().equals(row.getString(3))) throw RepairQueue.conflict();
                    return task;
                }).optional().orElse(null);
    }

    @Transactional
    public CodingTaskPackage previewPackage(UUID priorId) {
        requireRepairEnabled();
        var job = job(priorId, false);
        if (job.parent() == null) throw RepairQueue.conflict();
        var parent = job(job.parent(), false);
        var binding = binding(parent.diagnosis());
        if (!"COMPLETED".equals(parent.state()) || !active(binding) || !pinMatches(job, binding) || !pinMatches(parent, binding))
            throw RepairQueue.conflict();
        var accepted = findings(job.parent());
        if (accepted.disposition() != Disposition.FINDINGS) throw RepairQueue.conflict();
        return CodingTaskPackage.prepare(job.parent(), job.pin(), accepted, collectedEvidence(job.parent(), job.pin()),
                parentEvidence(job), evidence);
    }

    @Transactional
    public Ticket reserve(UUID id, Lease lease, RequestBinding binding) {
        var job = owns(id, lease);
        requireEligible(binding(job.diagnosis()));
        var last = last(id);
        if (job.parent() != null) {
            if (last != null) throw new LimitExceeded("TURN_LIMIT");
            var task = storedPackage(id);
            if (task == null || task.schemaVersion() != 3 || !"READY".equals(task.readinessStatus())
                    || !task.verifies(job.parent(), job.pin(), findings(job.parent()), collectedEvidence(job.parent(), job.pin())))
                throw RepairQueue.conflict();
            require(binding != null && task.packageDigest().equals(binding.packageDigest())
                    && FailureEvent.hash(binding.requestDigest()) && binding.inputUnits() > 0 && binding.inputUnits() <= 15232);
        } else {
            if (!readyForInvestigation(job.pin(), collectedEvidence(id, job.pin()))) throw RepairQueue.conflict();
            require(binding == null || binding.packageDigest() == null
                    && binding.requestDigest() == null && binding.inputUnits() == 0);
        }
        var allocation = binding == null ? null : binding.promptAllocation();
        if (allocation != null) {
            require(job.parent() == null || binding.inputUnits() == allocation.inputUnits());
            allocation = verifyPromptAllocation(id, allocation);
        }
        var turns = history(id);
        if (pending(turns) != null || (last != null && last.uncertainLive())) throw RepairQueue.conflict();
        int step = last == null ? 1 : last.step() + 1;
        if (step > MAX_TURNS || step > 1 && evidence.usesPreparedSelectorProfile(job.pin()))
            throw new LimitExceeded("TURN_LIMIT");
        var correction = correction(id, step - 1);
        if (correction != null && correction.remainingAttempts() == 0)
            throw new LimitExceeded("CORRECTION_EXHAUSTED");
        lockQuota();
        int cost = reservationMicro(job.model(), offline);
        if (!sharedBudget.allows(cost)) throw new LimitExceeded("BUDGET_LIMIT");
        var capacity = jdbc.sql("""
                SELECT coalesce(sum(cost_micro),0),
                       count(*) FILTER(WHERE sent_at>clock_timestamp()-interval '1 minute'),
                       count(*) FILTER(WHERE settled_at IS NULL AND sent_at>clock_timestamp()-interval '65 seconds')
                FROM investigation_turn WHERE sent_at>clock_timestamp()-interval '24 hours'
                """).query((row, index) -> new Capacity(row.getLong(1), row.getLong(2), row.getLong(3))).single();
        if (capacity.reservedMicro() + cost > daily) throw new LimitExceeded("BUDGET_LIMIT");
        if (capacity.requestsPerMinute() >= rpm) throw new LimitExceeded("RATE_LIMIT");
        if (capacity.unsettledRecent() >= 4) throw new LimitExceeded("CONCURRENCY_LIMIT");
        UUID ticket = jdbc.sql("""
                INSERT INTO investigation_turn (job_id,fence,step,cost_micro,coding_package_digest,coding_request_digest,coding_input_units,prompt_allocation)
                VALUES (:id,:fence,:step,:cost,:packageDigest,:requestDigest,:units,CAST(:allocation AS jsonb)) RETURNING ticket
                """).param("id", id).param("fence", lease.fence()).param("step", step).param("cost", cost)
                .param("packageDigest", binding == null ? null : binding.packageDigest())
                .param("requestDigest", binding == null ? null : binding.requestDigest())
                .param("units", job.parent() == null ? null : binding.inputUnits())
                .param("allocation", allocation == null ? null : json(allocation)).query(UUID.class).single();
        extend(id);
        return new Ticket(ticket, step, INPUT_CAP, OUTPUT_CAP);
    }

    private PromptAllocation verifyPromptAllocation(UUID job, PromptAllocation input) {
        require(input.currentOnlyUnits() > 0 && input.currentOnlyUnits() <= input.inputUnits()
                && input.inputUnits() <= input.targetUnits() && input.targetUnits() <= 15232
                && input.decisions() != null && input.decisions().size() <= 5
                && input.decisions().values().stream()
                    .allMatch(value -> value == HistoryDecision.INCLUDED || value == HistoryDecision.CONTEXT_LIMIT
                            || value == HistoryDecision.INSUFFICIENT_SUMMARY));
        var recorded = jdbc.sql("""
                SELECT (m->>'id')::uuid,e.job_id IS NOT NULL
                FROM investigation_knowledge_context x CROSS JOIN LATERAL jsonb_array_elements(x.matches) m
                LEFT JOIN eligible_repair_knowledge e ON e.job_id=(m->>'id')::uuid
                    AND e.run_id=(m->>'run')::uuid AND e.candidate_hash=m->>'hash'
                WHERE x.job_id=:job
                """).param("job", job).query((row, index) -> Map.entry(row.getObject(1, UUID.class), row.getBoolean(2))).list();
        var decisions = new java.util.LinkedHashMap<UUID, HistoryDecision>();
        recorded.forEach(entry -> decisions.put(entry.getKey(), input.decisions().getOrDefault(entry.getKey(),
                entry.getValue() ? HistoryDecision.NOT_AVAILABLE_AT_RENDER : HistoryDecision.NO_LONGER_ELIGIBLE)));
        require(decisions.keySet().containsAll(input.decisions().keySet()));
        return new PromptAllocation(input.inputUnits(), input.targetUnits(), input.currentOnlyUnits(), decisions);
    }

    @Transactional
    public Rejection record(UUID id, Lease lease, Decision decision) {
        var job = owns(id, lease);
        var last = last(id);
        require(decision.outcome() != null && within(decision.inputUsed(), INPUT_CAP)
                && within(decision.outputUsed(), OUTPUT_CAP)
                && (decision.providerStatus() == null || decision.providerStatus() >= 100 && decision.providerStatus() <= 599)
                && (decision.outcome() != ModelOutcome.SUCCESS || decision.diagnostic() == null)
                && ((decision.outcome() == ModelOutcome.SUCCESS) == (decision.action() != null)));
        if (last == null || last.fence() != lease.fence() || !last.ticket().equals(decision.ticket()))
            throw RepairQueue.conflict();
        if (last.settled()) {
            // A rejected ticket is immutable. Replays get its warning and cannot replace it with an action.
            if (CORRECTABLE_OUTPUT.equals(last.outcome())) {
                var correction = correction(id, last.step());
                return new Rejection(correction.diagnostic(), correction);
            }
            boolean identical = jdbc.sql("""
                    SELECT action IS NOT DISTINCT FROM CAST(:action AS jsonb) AND outcome=:outcome
                        AND input_used IS NOT DISTINCT FROM CAST(:input AS integer)
                        AND output_used IS NOT DISTINCT FROM CAST(:output AS integer)
                        AND diagnostic IS NOT DISTINCT FROM CAST(:diagnostic AS varchar)
                        AND provider_status IS NOT DISTINCT FROM CAST(:providerStatus AS integer)
                    FROM investigation_turn WHERE ticket=:ticket
                    """).param("action", decision.action() == null ? null : json(decision.action()))
                    .param("outcome", decision.outcome().name())
                    .param("input", decision.inputUsed()).param("output", decision.outputUsed())
                    .param("diagnostic", decision.diagnostic() == null ? null : decision.diagnostic().name())
                    .param("providerStatus", decision.providerStatus())
                    .param("ticket", last.ticket()).query(Boolean.class).single();
            if (!identical) throw RepairQueue.conflict();
            return null;
        }
        var outcome = decision.outcome();
        var diagnostic = decision.diagnostic();
        String action = null;
        if (decision.action() != null) {
            try {
                validateAction(job, last.step(), decision.action());
                action = json(decision.action());
            } catch (DecisionRejected reject) {
                outcome = ModelOutcome.INVALID_OUTPUT;
                diagnostic = reject.diagnostic;
            }
        }
        boolean correctable = job.parent() == null && outcome == ModelOutcome.INVALID_OUTPUT
                && diagnostic != null && diagnostic.correctable();
        jdbc.sql("""
                UPDATE investigation_turn SET settled_at=clock_timestamp(), outcome=:outcome, action=CAST(:action AS jsonb),
                    input_used=:input,output_used=:output,diagnostic=:diagnostic,provider_status=:providerStatus WHERE ticket=:ticket
                """).param("outcome", correctable ? CORRECTABLE_OUTPUT : outcome.name()).param("action", action)
                .param("input", decision.inputUsed()).param("output", decision.outputUsed())
                .param("diagnostic", diagnostic == null ? null : diagnostic.name())
                .param("providerStatus", decision.providerStatus()).param("ticket", last.ticket()).update();
        if (correctable) {
            var correction = correction(id, last.step());
            if (correction.remainingAttempts() == 0) {
                finish(id, "BLOCKED", "CORRECTION_EXHAUSTED", null);
                return new Rejection(diagnostic, null);
            }
            extend(id);
            return new Rejection(diagnostic, correction);
        }
        if (outcome != ModelOutcome.SUCCESS && (job.parent() != null || outcome != ModelOutcome.RETRYABLE)) {
            finish(id, "BLOCKED", outcome.name(), null);
        } else extend(id);
        return outcome == ModelOutcome.INVALID_OUTPUT ? new Rejection(diagnostic, null) : null;
    }

    private void validateAction(Job job, int step, Action action) {
        try {
            if (job.parent() != null && action.tool() != Tool.SUBMIT_PATCH)
                throw new DecisionRejected(Diagnostic.REPAIR_AUTHORIZATION_DENIED);
            if (job.parent() == null && (action.tool() == Tool.EDIT_SOURCE || action.tool() == Tool.SUBMIT_PATCH
                    || action.tool() == Tool.REQUEST_REPAIR_EVIDENCE))
                throw new DecisionRejected(Diagnostic.TOOL_DECISION_INVALID);
            action.validate();
            if (action.tool() == Tool.RECALL_EVIDENCE) {
                var requested = action.args(EvidenceRecall.class).evidence().replaceFirst("^r-", "");
                boolean authorized = java.util.stream.Stream.concat(history(job.id()).stream(),
                                job.parent() == null ? java.util.stream.Stream.empty() : parentHistory(job).stream())
                        .anyMatch(turn -> turn.receipt() != null && "OK".equals(turn.receipt().status())
                                && requested.equals(turn.receipt().id()));
                if (!authorized) throw new DecisionRejected(job.parent() == null
                        ? Diagnostic.TOOL_DECISION_INVALID : Diagnostic.REPAIR_AUTHORIZATION_DENIED);
            }
            if (action.tool() == Tool.SUBMIT_PATCH) {
                var submission = action.args(JavaRepairWorkspace.Submission.class);
                boolean patch = submission.disposition() == JavaRepairWorkspace.Disposition.PATCH;
                if (submission.edits() == null || patch == submission.edits().isEmpty()
                        || !patch && submission.summary() != null && submission.summary().length() > 320)
                    throw new DecisionRejected(Diagnostic.REPAIR_SUBMISSION_INVALID);
                candidate(job, submission, history(job.id()));
            }
            if (action.tool() == Tool.SUBMIT_FINDINGS) {
                var findings = action.args(Findings.class);
                var history = history(job.id());
                var collected = collectedEvidence(job.id(), job.pin());
                validateFindings(findings, history, collected);
                InvestigationReview.requireReviewed(job.pin().classification(), findings.disposition(), history, step, collected);
            }
            if (action.tool() == Tool.REQUEST_EVIDENCE)
                require(history(job.id()).stream().filter(t -> t.action().tool() == Tool.REQUEST_EVIDENCE).count() < 2);
        } catch (ResponseStatusException error) {
            if (error.getStatusCode().value() != 400) throw error;
            var diagnostic = Diagnostic.TOOL_DECISION_INVALID;
            if (action.tool() == Tool.SUBMIT_FINDINGS) diagnostic = Diagnostic.FINDINGS_INVALID;
            if (job.parent() != null) {
                diagnostic = Diagnostic.REPAIR_SUBMISSION_INVALID;
            }
            throw new DecisionRejected(diagnostic);
        }
    }

    @Transactional
    public Work work(UUID id, Lease lease, UUID ticket) {
        var job = owns(id, lease);
        var turns = history(id);
        var turn = turns.stream().filter(t -> t.ticket().equals(ticket)).findFirst().orElseThrow(RepairQueue::conflict);
        if (turn.receipt() == null && (!turn.equals(pending(turns))
                || job.parent() != null && turn.action().tool() != Tool.SUBMIT_PATCH)) throw RepairQueue.conflict();
        extend(id);
        return new Work(job.pin(), turn);
    }

    @Transactional
    public Receipt complete(UUID id, Lease lease, UUID ticket, Receipt receipt) {
        var job = owns(id, lease);
        var turns = history(id);
        var turn = turns.stream().filter(t -> ticket.equals(t.ticket())).findFirst().orElseThrow(RepairQueue::conflict);
        if (turn.receipt() != null) return turn.receipt();
        if (!turn.equals(pending(turns)) || job.parent() != null && turn.action().tool() != Tool.SUBMIT_PATCH)
            throw RepairQueue.conflict();
        if (turn.action().tool() == Tool.REQUEST_EVIDENCE) {
            var request = turn.action().args(Request.class);
            jdbc.sql("""
                    INSERT INTO investigation_evidence_request(request_id,job_id,kind,question) VALUES (:ticket,:id,:kind,:question)
                    """).param("ticket", ticket).param("id", id).param("kind", request.kind().name())
                    .param("question", request.question()).update();
        }
        if (turn.action().tool() == Tool.SUBMIT_FINDINGS) {
            var findings = turn.action().args(Findings.class);
            finish(id, findings.disposition() == Disposition.ABSTAIN ? "ABSTAINED" : "COMPLETED", null, json(findings));
        } else if (turn.action().tool() == Tool.SUBMIT_PATCH) {
            receipt = finishRepair(job, turn, turns, receipt);
        } else extend(id);
        jdbc.sql("UPDATE investigation_turn SET receipt=CAST(:receipt AS jsonb) WHERE ticket=:ticket")
                .param("receipt", new String(receiptBytes(receipt), StandardCharsets.UTF_8)).param("ticket", ticket).update();
        return receipt;
    }

    private Receipt finishRepair(Job job, Turn turn, List<Turn> turns, Receipt receipt) {
        requireEligible(binding(job.diagnosis()));
        var submission = turn.action().args(JavaRepairWorkspace.Submission.class);
        JavaRepairWorkspace.Candidate candidate;
        try {
            candidate = candidate(job, submission, turns);
        } catch (DecisionRejected unavailable) {
            finish(job.id(), "BLOCKED", "CANDIDATE_UNAVAILABLE", null);
            return new Receipt(receipt.id(), "CANDIDATE_UNAVAILABLE", FailureEvent.JSON.createObjectNode(), List.of());
        }
        if (candidate != null) {
            String display = jdbc.sql("""
                    INSERT INTO java_repair_candidate(job_id,candidate) VALUES (:id,CAST(:candidate AS jsonb))
                    RETURNING operational_id
                    """).param("id", job.id()).param("candidate", FailureEvent.JSON.writeValueAsString(candidate))
                    .query(String.class).single();
            try (var span = RepairTelemetry.anchorSpan("candidate.create", "candidate", job.id(),
                    RepairTelemetry.anchor("agent", job.id()))) {
                span.identity(display, job.id());
            }
            LOG.info("component=incident-manager operation=create-candidate codingJobId={} operationalId={}",
                    job.id(), display);
        } else {
            // Route the requirement to the accepted investigation without changing its findings or dispatching a model.
            jdbc.sql("""
                    INSERT INTO investigation_evidence_request(request_id,job_id,kind,question)
                    VALUES (:ticket,:parent,'CODING_INPUT',left(:question,320))
                    """).param("ticket", turn.ticket()).param("parent", job.parent())
                    .param("question", submission.summary()).update();
        }
        finish(job.id(), candidate == null ? "ABSTAINED" : "COMPLETED", null, json(submission));
        return receipt;
    }

    private List<Turn> parentHistory(Job job) {
        return history(job.parent()).stream()
                .filter(t -> t.receipt() != null && t.action().tool() != Tool.SUBMIT_FINDINGS
                        && t.action().tool() != Tool.REQUEST_EVIDENCE).toList();
    }

    /** Collector receipts are projected as read-only source receipts for the coding job.
     * IDs and source ranges remain those of the durable packet; every packet is reverified
     * against the same source pin before it is exposed or used to authorize an edit.
     */
    private List<Turn> parentEvidence(Job job) {
        var turns = new java.util.ArrayList<>(parentHistory(job));
        turns.addAll(projectCollectorEvidence(job.parent(), collectedEvidence(job.parent(), job.pin())));
        return List.copyOf(turns);
    }

    static List<Turn> projectCollectorEvidence(UUID parent, InvestigationEvidence.Packet packet) {
        var turns = new java.util.ArrayList<Turn>();
        for (var item : packet.items()) {
            if (!"OK".equals(item.status())) continue;
            Tool tool;
            Object arguments;
            List<SourceRange> ranges = List.of();
            JsonNode data;
            if ("SOURCE".equals(item.kind()) && item.file() != null && item.first() >= 1
                    && item.last() >= item.first() && item.last() <= 65535) {
                var file = item.data().path("file");
                tool = file.path("sdk").asBoolean() ? Tool.READ_SDK : Tool.READ_SOURCE;
                arguments = new Read(item.file(), item.first(), item.last());
                var range = new SourceRange(item.file(), item.first(), item.last());
                ranges = List.of(range);
                var projected = FailureEvent.JSON.createObjectNode();
                projected.set("file", FailureEvent.JSON.valueToTree(Map.of("id", item.file(),
                        "path", file.path("path").asText(), "digest", item.digest(),
                        "sdk", file.path("sdk").asBoolean(), "editable", file.path("editable").asBoolean())));
                projected.set("range", FailureEvent.JSON.valueToTree(range));
                projected.set("role", item.data().path("role"));
                projected.set("lines", item.data().path("lines"));
                data = projected;
            } else if ("RUNTIME".equals(item.kind())) {
                tool = Tool.RUN_EVIDENCE;
                arguments = new Page(0);
                var projected = FailureEvent.JSON.createObjectNode();
                projected.setAll((tools.jackson.databind.node.ObjectNode) item.data());
                projected.set("failureFrames", item.data().path("frames"));
                data = projected;
            } else if ("SNAPSHOT".equals(item.kind()) || "BASELINE".equals(item.kind())) {
                tool = Tool.SNAPSHOT;
                arguments = new Snapshot("BASELINE".equals(item.kind()) ? "baseline" : "anchor", 0);
                data = item.data();
            } else continue;
            var action = new Action(tool, FailureEvent.JSON.valueToTree(arguments));
            var receipt = new Receipt(item.id(), "OK", data, ranges);
            turns.add(new Turn(UUID.nameUUIDFromBytes((parent + ":" + item.id()).getBytes(StandardCharsets.UTF_8)),
                    0, action, receipt));
        }
        return List.copyOf(turns);
    }

    private Findings findings(UUID id) {
        return jdbc.sql("SELECT result::text FROM investigation_job WHERE job_id=:id AND state='COMPLETED'")
                .param("id", id).query((r, n) -> FailureEvent.JSON.treeToValue(findingsWithDefaults(FailureEvent.JSON.readTree(r.getString(1))), Findings.class)).single();
    }

    private JavaRepairWorkspace.Candidate candidate(Job job, JavaRepairWorkspace.Submission submission, List<Turn> turns) {
        var parent = new java.util.ArrayList<>(parentEvidence(job));
        var task = storedPackage(job.id());
        if (task == null || !"READY".equals(task.readinessStatus()) || !task.verifies(job.parent(), job.pin(),
                findings(job.parent()), collectedEvidence(job.parent(), job.pin()))) throw RepairQueue.conflict();
        parent.addAll(task.additionalEvidence());
        return JavaRepairWorkspace.submission(submission, job.id(), job.parent(), job.pin(), parent, turns, evidence, task);
    }

    JavaRepairWorkspace.Candidate candidate(UUID id) {
        requireRepairEnabled();
        if (!"COMPLETED".equals(status(id).state())) throw RepairQueue.conflict();
        return jdbc.sql("SELECT candidate::text FROM java_repair_candidate WHERE job_id=:id")
                .param("id", id).query((r, n) -> JavaRepairWorkspace.decodeCandidate(r.getString(1)))
                .optional().orElseThrow(RepairQueue::conflict);
    }

    String pinnedSource(UUID investigation, String path) {
        if (path == null || !path.matches("bank-scripts/mock-bank-v1/src/(?:main|test)/java/[A-Za-z0-9_./-]{1,240}\\.java"))
            throw RepairQueue.invalid();
        var job = job(investigation, false);
        if (job.parent() != null || !"COMPLETED".equals(job.state())) throw RepairQueue.conflict();
        try {
            var entry = evidence.inventory(job.pin().source()).stream()
                    .filter(file -> path.equals(file.path()) && JavaRepairWorkspace.editable(file))
                    .findFirst().orElseThrow(RepairQueue::conflict);
            return evidence.sourceText(entry);
        } catch (java.io.IOException | IllegalArgumentException unavailable) {
            throw RepairQueue.conflict();
        }
    }

    // Review calls this inside its validation-row transaction so approval and activation serialize.
    void requireCurrentCandidate(UUID id, JavaRepairWorkspace.Candidate candidate) {
        var job = job(id, false);
        var binding = binding(job.diagnosis());
        var task = storedPackage(id);
        if (task != null && !task.packageDigest().equals(candidate.codingPackageDigest())) throw RepairQueue.conflict();
        if (!"COMPLETED".equals(job.state()) || !id.equals(candidate.job())
                || !job.pin().incident().equals(candidate.incident()) || job.pin().epoch() != candidate.epoch()
                || !java.util.Objects.equals(job.parent(), candidate.investigation()) || !job.pin().source().equals(candidate.source())
                || !active(binding) || !pinMatches(job, binding)) throw RepairQueue.conflict();
    }

    private void requireRepairEnabled() {
        if (!repairEnabled) throw new ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND);
    }

    @Transactional
    public void stop(UUID id, Lease lease, StopReason reason) {
        owns(id, lease);
        require(reason != null);
        finish(id, "BLOCKED", reason.name(), null);
    }

    String observeClaim(UUID id, long fence) {
        if (!RepairTelemetry.enabled()) return null;
        try {
            var row = jdbc.sql("SELECT operational_id,incident_id FROM investigation_job WHERE job_id=:id")
                    .param("id", id).query((r,n) -> Map.entry(r.getString(1),r.getObject(2, UUID.class))).single();
            if (fence == 1) {
                try (var span = RepairTelemetry.anchorSpan("agent.claim", "agent", id,
                        RepairTelemetry.anchor("incident", row.getValue()))) {
                    span.identity(row.getKey(), id);
                }
            } else {
                try (var span = RepairTelemetry.linked("agent.reclaim", RepairTelemetry.anchor("agent", id))) {
                    span.identity(row.getKey(), id);
                    span.outcome("retry");
                }
            }
            return row.getKey();
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    String operationalId(UUID id) {
        return jdbc.sql("SELECT operational_id FROM investigation_job WHERE job_id=:id")
                .param("id", id).query(String.class).single();
    }

    Admission display(Admission admission) {
        String display = operationalId(admission.job());
        LOG.info(
                "component=incident-manager operation=admit jobId={} operationalId={}", admission.job(), display);
        return new Admission(admission.diagnosis(), admission.job(), admission.version(), display);
    }

    Status status(UUID id) {
        var job = job(id, false);
        if (job.parent() != null) requireRepairEnabled();
        var pin = job.pin();
        var run = pin.anchor().run();
        if (!evidence.authorizes(run.bankId(), run.artifactDigest(), pin.source(), pin.anchor().operation())) throw RepairQueue.conflict();
        var turns = history(id);
        var requirements = jdbc.sql("""
                SELECT t.job_id, r.question FROM investigation_evidence_request r
                JOIN investigation_turn t ON t.ticket=r.request_id
                WHERE r.job_id=:id AND r.kind='CODING_INPUT'
                ORDER BY r.created_at DESC LIMIT 16
                """).param("id", id).query((row, n) ->
                        new EvidenceRequirement(row.getObject(1, UUID.class), row.getString(2))).list();
        return jdbc.sql("""
                SELECT state,reason,result::text,
                    (SELECT diagnostic FROM investigation_turn WHERE job_id=:id ORDER BY step DESC LIMIT 1), operational_id
                FROM investigation_job WHERE job_id=:id
                """)
                .param("id", id).query((r,n) -> new Status(r.getString(1), r.getString(2),
                        decode(r.getString(3), JsonNode.class), turns, r.getString(4), requirements, r.getString(5)))
                .optional().orElseThrow(RepairQueue::conflict);
    }

    private boolean active(Binding b) {
        var reg = ledger.lock(new ActivationLedger.Slot(b.bank(), b.version())).orElseThrow(RepairQueue::conflict);
        return reg.epoch() == b.epoch() && "ACTIVE".equals(reg.state()) && IncidentIntake.eligible(jdbc.sql(
                "SELECT state FROM incident WHERE incident_id=:id FOR UPDATE").param("id", b.incident())
                .query(String.class).single());
    }

    private Job owns(UUID id, Lease lease) {
        var initial = job(id, false);
        if (initial.parent() != null) requireRepairEnabled();
        var b = binding(initial.diagnosis());
        if (!active(b) || !pinMatches(initial, b)) throw RepairQueue.conflict();
        var job = job(id, true);
        if (!"RUNNING".equals(job.state()) || !lease.key().equals(job.key()) || lease.fence() != job.fence())
            throw RepairQueue.conflict();
        if (!job.live()) throw new ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,
                job.expired() ? "ABSOLUTE_DEADLINE_EXCEEDED" : "LEASE_EXPIRED");
        return job;
    }

    Pin knowledgePin(UUID id, Lease lease) {
        return owns(id, lease).pin();
    }

    String knowledgeQuery(UUID id, String operation, String category) {
        var query = jdbc.sql("""
                SELECT i.page_role, d.result->>'finding', d.failure_context->>'reason', p.result::text
                FROM investigation_job j JOIN incident i USING (incident_id)
                JOIN diagnosis_job d ON d.job_id=j.diagnosis_id
                LEFT JOIN investigation_job p ON p.job_id=j.parent_investigation
                WHERE j.job_id=:id
                """).param("id", id).query((r,n) -> {
                    var terms = new StringBuilder(operation + " " + category);
                    for (int column = 1; column <= 3; column++) {
                        var value = r.getString(column);
                        if (value != null && value.matches("[A-Z_]{1,64}")) terms.append(' ').append(value);
                    }
                    if (r.getString(4) != null) {
                        var findings = FailureEvent.JSON.readTree(r.getString(4));
                        for (var hypothesis : findings.path("hypotheses")) {
                            if (hypothesis.path("evidence").isArray() && !hypothesis.path("evidence").isEmpty())
                                terms.append(' ').append(RepairKnowledge.safe(hypothesis.path("cause").asText()));
                        }
                    }
                    return terms.toString().replace('_', ' ');
                }).single();
        return RepairKnowledge.bounded(query);
    }

    private boolean pinMatches(Job job, Binding b) {
        var pin = job.pin();
        return pin.version() == VERSION && pin.incident().equals(b.incident()) && pin.epoch() == b.epoch()
                && pin.anchor().equals(b.anchor()) && java.util.Objects.equals(pin.baseline(), b.baseline())
                && java.util.Objects.equals(pin.classification(), evidence.trustedContext(b.artifact(), b.context()))
                && evidence.authorizes(b.bank(), b.artifact(), pin.source(), pin.anchor().operation());
    }

    private FailureTriage triage(Binding binding) {
        var context = evidence.trustedContext(binding.artifact(), binding.context());
        if (!binding.inputConsistent() || context != null && (binding.anchor() == null
                || context.operation() != binding.anchor().operation()))
            return FailureTriage.assess(null, "COMPLETED", "EVIDENCE_CORRUPT", null);
        return FailureTriage.assess(context, "COMPLETED", binding.finding(), binding.preparation());
    }

    private void requireEligible(Binding binding) {
        var triage = triage(binding);
        if (triage.repairEligible()) return;
        try (var span = RepairTelemetry.linked("repair.eligibility", RepairTelemetry.anchor("incident", binding.incident()))) {
            span.outcome("blocked");
        }
        LOG.info("component=incident-manager operation=repair-eligibility failure={}", triage.reason());
        throw RepairQueue.conflict();
    }

    private Binding binding(UUID diagnosis) {
        return jdbc.sql("""
                SELECT j.job_id,i.incident_id,i.bank_id,i.script_version,i.epoch,a.artifact_digest,a.artifact_revision,
                       j.failure_ref::text,j.baseline_ref::text,j.failure_context::text,j.result->>'finding',j.preparation_status,
                       j.preparation_status IS DISTINCT FROM 'READY' OR COALESCE(
                           j.diagnosis_input->'failure'=j.failure_ref AND j.diagnosis_input->'baseline'=j.baseline_ref
                           AND j.diagnosis_input->'failureContext'=j.failure_context, false)
                FROM diagnosis_job j JOIN incident i USING(incident_id)
                JOIN script_activation a USING(bank_id,script_version,epoch)
                WHERE j.job_id=:id AND j.state='COMPLETED'
                """).param("id", diagnosis).query((r,n) -> new Binding(r.getObject(1, UUID.class),
                        r.getObject(2, UUID.class), r.getString(3), r.getString(4), r.getLong(5), r.getString(6),
                        r.getString(7), decode(r.getString(8), EvidenceReference.class),
                        decode(r.getString(9), EvidenceReference.class), decode(r.getString(10), FailureContext.class),
                        r.getString(11), r.getString(12), r.getBoolean(13)))
                .optional().orElseThrow(RepairQueue::conflict);
    }

    private Job job(UUID id, boolean lock) {
        return jdbc.sql("""
                SELECT job_id,diagnosis_id,pin::text,model,state,reason,claim_key,fence,
                       lease_until>clock_timestamp() AND deadline>clock_timestamp(),deadline<=clock_timestamp(),parent_investigation
                FROM investigation_job WHERE job_id=:id
                """ + (lock ? " FOR UPDATE" : "")).param("id", id).query((r,n) -> new Job(r.getObject(1, UUID.class),
                        r.getObject(2, UUID.class), decode(r.getString(3), Pin.class), r.getString(4), r.getString(5),
                        r.getString(6), r.getObject(7, UUID.class), r.getLong(8), r.getBoolean(9), r.getBoolean(10),
                        r.getObject(11, UUID.class)))
                .optional().orElseThrow(RepairQueue::conflict);
    }

    private List<Turn> history(UUID id) {
        return jdbc.sql("""
                SELECT ticket,step,action::text,receipt::text FROM investigation_turn WHERE job_id=:id AND action IS NOT NULL ORDER BY step
                """).param("id", id).query((r,n) -> new Turn(r.getObject(1, UUID.class), r.getInt(2),
                        decode(r.getString(3), Action.class), decode(r.getString(4), Receipt.class))).list();
    }

    private InvestigationEvidence.Packet collectedEvidence(UUID id, Pin pin) {
        var stored = jdbc.sql("SELECT packet::text,packet_sha256 FROM investigation_collected_evidence WHERE job_id=:id")
                .param("id", id).query((row, index) -> new String[]{row.getString(1), row.getString(2)}).optional();
        if (stored.isPresent()) {
            var value = stored.orElseThrow();
            var packet = decode(value[0], InvestigationEvidence.Packet.class);
            if (!packet.sourceRevision().equals(pin.source().commit())
                    || !packet.manifestSha256().equals(pin.source().manifestSha256())
                    || !packet.digest().equals(value[1])
                    || !packet.digest().equals(InvestigationEvidence.packetDigest(packet))) throw RepairQueue.conflict();
            return packet;
        }
        var packet = evidence.collect(pin);
        String encoded = FailureEvent.JSON.writeValueAsString(packet);
        if (encoded.getBytes(StandardCharsets.UTF_8).length > 12_000)
            throw new IllegalStateException("Evidence packet exceeds durable bound");
        jdbc.sql("INSERT INTO investigation_collected_evidence(job_id,packet,packet_sha256) "
                        + "VALUES (:id,CAST(:packet AS jsonb),:digest)")
                .param("id", id).param("packet", encoded).param("digest", packet.digest()).update();
        return packet;
    }

    private Send last(UUID id) {
        return jdbc.sql("""
                SELECT ticket,step,fence,settled_at IS NOT NULL,
                       settled_at IS NULL AND sent_at>clock_timestamp()-interval '65 seconds',outcome
                FROM investigation_turn WHERE job_id=:id ORDER BY step DESC LIMIT 1
                """).param("id", id).query((r,n) -> new Send(r.getObject(1, UUID.class), r.getInt(2), r.getLong(3),
                        r.getBoolean(4), r.getBoolean(5), r.getString(6))).optional().orElse(null);
    }

    private Correction correction(UUID id, int lastStep) {
        return jdbc.sql("""
                SELECT min(step) OVER (),diagnostic FROM investigation_turn WHERE job_id=:id AND outcome=:outcome
                    AND step > coalesce((SELECT max(step) FROM investigation_turn
                        WHERE job_id=:id AND outcome='SUCCESS'), 0)
                ORDER BY step DESC LIMIT 1
                """).param("id", id).param("outcome", CORRECTABLE_OUTPUT)
                .query((r, n) -> new Correction(Diagnostic.valueOf(r.getString(2)),
                        Math.max(0, Math.min(MAX_CORRECTIONS - (lastStep - r.getInt(1)), MAX_TURNS - lastStep))))
                .optional().orElse(null);
    }

    private static Turn pending(List<Turn> turns) {
        return !turns.isEmpty() && turns.getLast().receipt() == null ? turns.getLast() : null;
    }

    private void extend(UUID id) {
        jdbc.sql("""
                UPDATE investigation_job SET lease_until=least(deadline,clock_timestamp()+interval '75 seconds') WHERE job_id=:id
                """).param("id", id).update();
    }

    private void finish(UUID id, String state, String reason, String result) {
        jdbc.sql("""
                UPDATE investigation_job SET state=:state,lease_until=NULL,reason=:reason,result=CAST(:result AS jsonb)
                WHERE job_id=:id
                """).param("id", id).param("state", state).param("reason", reason).param("result", result).update();
    }

    private void lockQuota() {
        String settings = model + "/" + daily + "/" + rpm;
        jdbc.sql("INSERT INTO investigation_quota(settings) VALUES (:settings) ON CONFLICT DO NOTHING")
                .param("settings", settings).update();
        if (!settings.equals(jdbc.sql("SELECT settings FROM investigation_quota FOR UPDATE").query(String.class).single()))
            throw RepairQueue.conflict();
    }

    private static boolean within(Integer tokens, int cap) { return tokens == null || tokens >= 0 && tokens <= cap; }

    static byte[] receiptBytes(Receipt receipt) {
        byte[] encoded = FailureEvent.JSON.writeValueAsBytes(receipt);
        if (encoded.length > ADVANCE_RESPONSE_BYTES)
            throw new ResponseStatusException(org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR,
                    "TRANSPORT_RESPONSE_LIMIT");
        return encoded;
    }

    private static String json(Object payload) {
        String json = FailureEvent.JSON.writeValueAsString(payload);
        require(json.getBytes(StandardCharsets.UTF_8).length <= 7200);
        return json;
    }

    private static <T> T decode(String json, Class<T> type) {
        return json == null ? null : FailureEvent.JSON.readValue(json, type);
    }

    private static org.springframework.web.server.ResponseStatusException limited() {
        return new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS);
    }
}
