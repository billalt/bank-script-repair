package local.bankscriptrepair.incident;

import local.bankscriptrepair.observability.RepairTelemetry;
import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@ConditionalOnProperty(name = "incident.validation.enabled", havingValue = "true")
class PatchValidation {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(PatchValidation.class);
    enum Profile { SELECTOR, MULTI_FILE, PAGINATION, ACCOUNTS, TRANSACTIONS }
    enum State { QUEUED, RUNNING, PASSED, FAILED }
    enum Stage { SOURCE, PATCH, ORIGINAL, COMPILE, TESTS, TARGET, PRESERVATION, AUTHENTICATION, FAILURE }
    enum Code { OK, SOURCE_UNVERIFIED, PATCH_REJECTED, BASELINE_MISMATCH, COMPILE_FAILED, TESTS_FAILED,
        MISSING_RECORDS, DUPLICATE_RECORDS, INCORRECT_RECORDS, BEHAVIOR_MISMATCH, TIMEOUT, EXECUTION_FAILED, WORKER_LOST }

    record Report(Code code, Stage stage, List<Stage> passed) {
        boolean valid() {
            return code != null && stage != null && passed != null
                    && passed.size() <= Stage.values().length && passed.stream().noneMatch(java.util.Objects::isNull)
                    && passed.stream().distinct().count() == passed.size()
                    && (code != Code.OK || passed.containsAll(List.of(Stage.values())));
        }
    }

    record Status(UUID job, Profile profile, State state, int attempt, Report report, boolean approvalEligible,
                  UUID run, String candidateHash, List<Stage> progress, String operationalId) {}
    record Claim(UUID key, Profile profile, JavaRepairWorkspace.Candidate candidate) {}
    record Finish(UUID key, Report report) {}
    record Progress(UUID key, Stage stage) {}

    private static final String WORKER_LOST = """
            '{"code":"WORKER_LOST","stage":"SOURCE","passed":[]}'::jsonb
            """;

    private final JdbcClient jdbc;
    private final InvestigationQueue repairs;

    PatchValidation(JdbcClient jdbc, InvestigationQueue repairs) {
        this.jdbc = jdbc;
        this.repairs = repairs;
    }

    @Transactional
    public Status submit(UUID job, Profile profile) {
        if (profile == null) throw RepairQueue.invalid();
        var candidate = repairs.candidate(job);
        String operation = jdbc.sql("""
                SELECT i.operation FROM investigation_job j JOIN incident i USING(incident_id) WHERE j.job_id=:job
                """).param("job", job).query(String.class).single();
        boolean reviewed = candidate.validationProfileDigest() != null;
        boolean transactions = "GET_TRANSACTIONS".equals(operation) && reviewed;
        if (("GET_ACCOUNTS".equals(operation)) != (profile == Profile.ACCOUNTS)
                || transactions != (profile == Profile.TRANSACTIONS)
                || ("GET_ACCOUNTS".equals(operation) && !reviewed)
                || (reviewed && profile != Profile.SELECTOR && profile != Profile.ACCOUNTS && profile != Profile.TRANSACTIONS))
            throw RepairQueue.conflict();
        jdbc.sql("""
                INSERT INTO patch_validation(job_id,profile,candidate_hash)
                SELECT job_id,:profile,encode(sha256(convert_to(candidate::text,'UTF8')),'hex')
                FROM java_repair_candidate WHERE job_id=:job ON CONFLICT DO NOTHING
                """).param("job", job).param("profile", profile.name()).update();
        var status = status(job);
        if (status.profile() != profile) throw RepairQueue.conflict();
        return status;
    }

    @Transactional
    public Claim claim() {
        jdbc.sql("""
                UPDATE patch_validation v SET state='FAILED',lease_until=NULL,
                    report='{"code":"PATCH_REJECTED","stage":"PATCH","passed":[]}'::jsonb
                FROM java_repair_candidate c WHERE c.job_id=v.job_id AND v.state IN ('QUEUED','RUNNING')
                  AND v.candidate_hash<>encode(sha256(convert_to(c.candidate::text,'UTF8')),'hex')
                """).update();
        jdbc.sql("""
                UPDATE patch_validation SET state='FAILED', lease_until=NULL, report=
                """ + WORKER_LOST + """
                WHERE state='RUNNING' AND lease_until<=clock_timestamp() AND attempt=2
                """).update();
        return jdbc.sql("""
                WITH next AS (
                    SELECT v.job_id FROM patch_validation v JOIN java_repair_candidate c USING(job_id)
                    WHERE (v.state='QUEUED' OR (v.state='RUNNING' AND v.lease_until<=clock_timestamp() AND v.attempt<2))
                      AND v.candidate_hash=encode(sha256(convert_to(c.candidate::text,'UTF8')),'hex')
                    ORDER BY v.created_at, v.job_id LIMIT 1 FOR UPDATE OF v SKIP LOCKED
                )
                UPDATE patch_validation v SET state='RUNNING', claim_key=gen_random_uuid(), attempt=attempt+1,
                    lease_until=clock_timestamp()+interval '10 minutes', progress='[]'::jsonb
                FROM next, java_repair_candidate c WHERE v.job_id=next.job_id AND c.job_id=v.job_id
                  AND v.candidate_hash=encode(sha256(convert_to(c.candidate::text,'UTF8')),'hex')
                RETURNING v.claim_key,v.profile,c.candidate::text
                """).query((r, i) -> new Claim(r.getObject(1, UUID.class), Profile.valueOf(r.getString(2)),
                        JavaRepairWorkspace.decodeCandidate(r.getString(3))))
                .optional().orElse(null);
    }

    @Transactional
    public Status finish(UUID job, Finish finish) {
        if (finish == null || finish.key() == null || finish.report() == null || !finish.report().valid())
            throw RepairQueue.invalid();
        var report = finish.report();
        int updated = jdbc.sql("""
                UPDATE patch_validation SET state=:state, report=CAST(:report AS jsonb), lease_until=NULL
                WHERE job_id=:job AND claim_key=:key AND state='RUNNING' AND lease_until>clock_timestamp()
                  AND candidate_hash=(SELECT encode(sha256(convert_to(candidate::text,'UTF8')),'hex')
                                      FROM java_repair_candidate WHERE job_id=:job)
                """).param("state", report.code() == Code.OK ? "PASSED" : "FAILED")
                .param("report", FailureEvent.JSON.writeValueAsString(report))
                .param("job", job).param("key", finish.key()).update();
        if (updated == 0) {
            var replay = jdbc.sql("""
                    SELECT EXISTS(SELECT 1 FROM patch_validation WHERE job_id=:job AND claim_key=:key
                        AND state IN ('PASSED','FAILED') AND report=CAST(:report AS jsonb))
                    """).param("job", job).param("key", finish.key())
                    .param("report", FailureEvent.JSON.writeValueAsString(report)).query(Boolean.class).single();
            if (!replay) return jdbc.sql("""
                    SELECT h.profile,h.state,h.attempt,h.report::text,h.run_id,v.candidate_hash,ids.operational_id
                    FROM patch_validation_history h JOIN patch_validation v USING(job_id)
                    JOIN validation_operational_id ids ON (ids.job_id,ids.run_id)=(h.job_id,h.run_id)
                    WHERE h.job_id=:job AND h.claim_key=:key AND h.report=CAST(:report AS jsonb)
                    """).param("job", job).param("key", finish.key())
                    .param("report", FailureEvent.JSON.writeValueAsString(report))
                    .query((r,i) -> historical(job, r)).optional().orElseThrow(RepairQueue::conflict);
        }
        var status = status(job);
        try (var span = RepairTelemetry.anchorSpan("validation.finish", "validation:" + job, status.run(),
                RepairTelemetry.anchor("candidate", job))) {
            span.identity(status.operationalId(), status.run());
            span.outcome(status.state() == State.PASSED ? "ok" : "failed");
        }
        LOG.info("component=validation operation=finish candidateId={} runId={} operationalId={} state={}",
                job, status.run(), status.operationalId(), status.state());
        return status;
    }

    void lock(UUID job) {
        jdbc.sql("SELECT job_id FROM patch_validation WHERE job_id=:job FOR UPDATE")
                .param("job", job).query(UUID.class).optional().orElseThrow(RepairQueue::conflict);
    }

    @Transactional
    public Status progress(UUID job, Progress progress) {
        if (progress.key() == null || progress.stage() == null) throw RepairQueue.invalid();
        lock(job);
        var current = status(job);
        if (!jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM patch_validation WHERE job_id=:job AND claim_key=:key
                    AND state='RUNNING' AND lease_until>clock_timestamp())
                """).param("job", job).param("key", progress.key()).query(Boolean.class).single())
            throw RepairQueue.conflict();
        int position = progress.stage().ordinal();
        if (position > current.progress().size()) throw RepairQueue.conflict();
        if (position == current.progress().size()) {
            jdbc.sql("UPDATE patch_validation SET progress=progress || jsonb_build_array(CAST(:stage AS text)) WHERE job_id=:job")
                    .param("stage", progress.stage().name()).param("job", job).update();
        }
        return status(job);
    }

    // Called under the validation row lock by the review transaction.
    Status requeue(UUID job, UUID request, UUID expectedRun, String hash) {
        var latest = status(job);
        if (!latest.candidateHash().equals(hash)) throw RepairQueue.conflict();
        if (latest.run().equals(request)) {
            boolean same = jdbc.sql("SELECT previous_run_id=:expected FROM patch_validation WHERE job_id=:job")
                    .param("expected", expectedRun).param("job", job).query(Boolean.class).optional().orElse(false);
            if (!same) throw RepairQueue.conflict();
            return latest;
        }
        var old = jdbc.sql("""
                SELECT h.profile,h.state,h.attempt,h.report::text,h.run_id,v.candidate_hash,ids.operational_id
                FROM patch_validation_history h JOIN patch_validation v USING(job_id)
                    JOIN validation_operational_id ids ON (ids.job_id,ids.run_id)=(h.job_id,h.run_id)
                WHERE h.job_id=:job AND h.run_id=:request AND h.previous_run_id=:expected
                """).param("job", job).param("request", request).param("expected", expectedRun)
                .query((r,i) -> historical(job, r)).optional();
        if (old.isPresent()) return old.get();
        if (!latest.run().equals(expectedRun) || latest.report() == null || jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM patch_validation_history WHERE job_id=:job AND run_id=:request)
                """).param("job", job).param("request", request).query(Boolean.class).single())
            throw RepairQueue.conflict();
        jdbc.sql("""
                INSERT INTO patch_validation_history(job_id,run_id,previous_run_id,profile,state,attempt,claim_key,report)
                SELECT job_id,run_id,previous_run_id,profile,state,attempt,claim_key,report FROM patch_validation WHERE job_id=:job
                """).param("job", job).update();
        jdbc.sql("""
                UPDATE patch_validation SET previous_run_id=run_id,run_id=:run,state='QUEUED',attempt=0,claim_key=NULL,
                    report=NULL,progress='[]'::jsonb,
                    created_at=clock_timestamp() WHERE job_id=:job
                """).param("job", job).param("run", request).update();
        return status(job);
    }

    List<Status> history(UUID job) {
        return jdbc.sql("""
                SELECT h.profile,h.state,h.attempt,h.report::text,h.run_id,v.candidate_hash,ids.operational_id
                FROM patch_validation_history h JOIN patch_validation v USING(job_id)
                    JOIN validation_operational_id ids ON (ids.job_id,ids.run_id)=(h.job_id,h.run_id)
                WHERE h.job_id=:job ORDER BY h.archived_at,h.run_id
                """).param("job", job).query((r,i) -> historical(job, r)).list();
    }

    private static Status historical(UUID job, java.sql.ResultSet r) throws java.sql.SQLException {
        var report = FailureEvent.JSON.readValue(r.getString(4), Report.class);
        return new Status(job, Profile.valueOf(r.getString(1)), State.valueOf(r.getString(2)), r.getInt(3),
                report, false, r.getObject(5, UUID.class), r.getString(6), report.passed(), r.getString(7));
    }

    Status status(UUID job) {
        return jdbc.sql("""
                SELECT v.profile,v.state,v.attempt,v.report::text,v.run_id,v.candidate_hash,
                    v.candidate_hash=encode(sha256(convert_to(c.candidate::text,'UTF8')),'hex'),v.progress::text,ids.operational_id
                FROM patch_validation v JOIN java_repair_candidate c USING(job_id)
                JOIN validation_operational_id ids ON (ids.job_id,ids.run_id)=(v.job_id,v.run_id) WHERE v.job_id=:job
                """).param("job", job).query((r, i) -> {
                    var state = State.valueOf(r.getString(2));
                    var report = r.getString(4) == null ? null : FailureEvent.JSON.readValue(r.getString(4), Report.class);
                    return new Status(job, Profile.valueOf(r.getString(1)), state, r.getInt(3), report,
                            state == State.PASSED && r.getBoolean(7), r.getObject(5, UUID.class), r.getString(6),
                            report == null ? List.of(FailureEvent.JSON.readValue(r.getString(8), Stage[].class))
                                    : report.passed(), r.getString(9));
                }).optional().orElseThrow(RepairQueue::conflict);
    }
}
