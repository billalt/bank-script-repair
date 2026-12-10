package local.bankscriptrepair.incident;

import java.util.List;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@ConditionalOnProperty(name = "incident.validation.enabled", havingValue = "true")
class PatchValidation {
    enum Profile { SELECTOR, MULTI_FILE, PAGINATION }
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

    record Status(UUID job, Profile profile, State state, int attempt, Report report, boolean approvalEligible) {}
    record Claim(UUID key, Profile profile, JavaRepairWorkspace.Candidate candidate) {}
    record Finish(UUID key, Report report) {}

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
        repairs.candidate(job);
        jdbc.sql("""
                INSERT INTO patch_validation(job_id,profile) VALUES (:job,:profile) ON CONFLICT DO NOTHING
                """).param("job", job).param("profile", profile.name()).update();
        var status = status(job);
        if (status.profile() != profile) throw RepairQueue.conflict();
        return status;
    }

    @Transactional
    public Claim claim() {
        jdbc.sql("""
                UPDATE patch_validation SET state='FAILED', lease_until=NULL, report=
                """ + WORKER_LOST + """
                WHERE state='RUNNING' AND lease_until<=clock_timestamp() AND attempt=2
                """).update();
        return jdbc.sql("""
                WITH next AS (
                    SELECT job_id FROM patch_validation
                    WHERE state='QUEUED' OR (state='RUNNING' AND lease_until<=clock_timestamp() AND attempt<2)
                    ORDER BY created_at, job_id LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE patch_validation v SET state='RUNNING', claim_key=gen_random_uuid(), attempt=attempt+1,
                    lease_until=clock_timestamp()+interval '10 minutes'
                FROM next, java_repair_candidate c WHERE v.job_id=next.job_id AND c.job_id=v.job_id
                RETURNING v.claim_key,v.profile,c.candidate::text
                """).query((r, i) -> new Claim(r.getObject(1, UUID.class), Profile.valueOf(r.getString(2)),
                        FailureEvent.JSON.readValue(r.getString(3), JavaRepairWorkspace.Candidate.class)))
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
                """).param("state", report.code() == Code.OK ? "PASSED" : "FAILED")
                .param("report", FailureEvent.JSON.writeValueAsString(report))
                .param("job", job).param("key", finish.key()).update();
        if (updated == 0) {
            var replay = jdbc.sql("""
                    SELECT EXISTS(SELECT 1 FROM patch_validation WHERE job_id=:job AND claim_key=:key
                        AND state IN ('PASSED','FAILED') AND report=CAST(:report AS jsonb))
                    """).param("job", job).param("key", finish.key())
                    .param("report", FailureEvent.JSON.writeValueAsString(report)).query(Boolean.class).single();
            if (!replay) throw RepairQueue.conflict();
        }
        return status(job);
    }

    Status status(UUID job) {
        return jdbc.sql("""
                SELECT profile,state,attempt,report::text FROM patch_validation WHERE job_id=:job
                """).param("job", job).query((r, i) -> {
                    var state = State.valueOf(r.getString(2));
                    String report = r.getString(4);
                    return new Status(job, Profile.valueOf(r.getString(1)), state, r.getInt(3),
                            report == null ? null : FailureEvent.JSON.readValue(report, Report.class),
                            state == State.PASSED);
                }).optional().orElseThrow(RepairQueue::conflict);
    }
}
