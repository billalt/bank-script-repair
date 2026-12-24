package local.bankscriptrepair.incident;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import local.bankscriptrepair.observability.RepairTelemetry;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import tools.jackson.databind.JsonNode;

@Component
@ConditionalOnProperty(name = "incident.review.enabled", havingValue = "true")
class PatchReview {
    enum PublicationMode { SIMULATED, GITHUB }
    enum Decision { APPROVE, REJECT }
    enum PublicationError { STALE, PATCH_INVALID, SOURCE_CONFLICT, GIT_FAILED, GITHUB_FAILED }
    record Repeat(UUID request, UUID run, String candidateHash) {}
    record Change(UUID request, String candidateHash, String summary, List<JavaRepairWorkspace.FileChange> files,
                  String diff) {}
    record Decide(Decision decision, UUID run, String candidateHash, String comment,
                  PublicationMode publicationMode, String publicationRepository) {}
    record Entry(UUID job, UUID incident, UUID run, String candidateHash, String summary,
                 String operationalId, String incidentOperationalId, String validationOperationalId) {}
    record Incident(UUID id, String bank, String version, long epoch, String state,
                    String operation, String pageRole, long failures, String operationalId) {}
    record Approval(Decision decision, String reviewer, String comment, OffsetDateTime decidedAt, String candidateHash,
                    String diffSha, String sourceCommit, long epoch, UUID run, PatchValidation.Report report,
                    String publicationState, String branch, String commit, String prUrl, PublicationError error,
                    PublicationMode publicationMode, String publicationRepository) {}
    record Detail(JavaRepairWorkspace.Candidate candidate, String candidateHash, Incident incident, JsonNode findings,
                  List<InvestigationContract.Turn> investigationEvidence, List<InvestigationContract.Turn> repairEvidence,
                  PatchValidation.Status validation, List<PatchValidation.Status> previousValidations, Approval review,
                  String operationalId, String investigationOperationalId) {}
    record Publication(UUID key, JavaRepairWorkspace.Candidate candidate, Approval approval, Incident incident) {}
    record Lease(UUID key) {}
    record Published(UUID key, String commit, String prUrl, PublicationError error) {}

    private final JdbcClient jdbc;
    private final InvestigationQueue repairs;
    private final PatchValidation validations;

    private final OperationalIds identifiers;

    private final PublicationMode publicationMode;
    private final String publicationRepository;

    PatchReview(JdbcClient jdbc, InvestigationQueue repairs, PatchValidation validations, OperationalIds identifiers,
                @Value("${incident.review.publication-mode:SIMULATED}") PublicationMode publicationMode,
                @Value("${incident.review.publication-repository:}") String publicationRepository) {
        this.jdbc = jdbc;
        this.repairs = repairs;
        this.validations = validations;
        this.identifiers = identifiers;
        this.publicationMode = publicationMode;
        if (publicationMode == PublicationMode.GITHUB) {
            if (!publicationRepository.matches("[A-Za-z0-9][A-Za-z0-9-]*/[A-Za-z0-9_.-]+")
                    || publicationRepository.endsWith("/.") || publicationRepository.endsWith("/..")
                    || publicationRepository.endsWith(".git")) throw new IllegalArgumentException("Invalid publication repository");
            this.publicationRepository = publicationRepository;
        } else {
            if (!publicationRepository.isEmpty()) throw new IllegalArgumentException("SIMULATED publication has no GitHub repository");
            this.publicationRepository = null;
        }
    }

    UUID candidateUuid(String reference) {
        return identifiers.uuid(OperationalIds.Kind.CANDIDATE, reference);
    }

    List<Entry> queue() {
        return jdbc.sql("""
                SELECT c.job_id,i.incident_id,v.run_id,v.candidate_hash,c.candidate->>'summary',
                    c.operational_id,i.operational_id,ids.operational_id
                FROM patch_validation v JOIN java_repair_candidate c USING(job_id)
                JOIN validation_operational_id ids ON (ids.job_id,ids.run_id)=(v.job_id,v.run_id)
                JOIN investigation_job j ON j.job_id=c.job_id JOIN incident i ON i.incident_id=j.incident_id
                JOIN script_registration s ON (s.bank_id,s.script_version)=(i.bank_id,i.script_version)
                LEFT JOIN patch_review r ON r.job_id=c.job_id
                WHERE j.state='COMPLETED' AND v.state='PASSED' AND r.job_id IS NULL
                  AND s.epoch=i.epoch AND s.state='ACTIVE' AND i.state IN ('OPEN','NEEDS_REVIEW')
                  AND v.candidate_hash=encode(sha256(convert_to(c.candidate::text,'UTF8')),'hex')
                ORDER BY v.created_at,c.job_id LIMIT 100
                """).query((r,i) -> new Entry(r.getObject(1, UUID.class), r.getObject(2, UUID.class),
                        r.getObject(3, UUID.class), r.getString(4), r.getString(5),
                        r.getString(6),r.getString(7),r.getString(8))).list();
    }

    Detail detail(UUID job) {
        var candidate = repairs.candidate(job);
        var investigation = repairs.status(candidate.investigation());
        UUID evidenceJob = jdbc.sql("SELECT coalesce(manual_parent,job_id) FROM investigation_job WHERE job_id=:job")
                .param("job", job).query(UUID.class).single();
        return new Detail(candidate, candidateHash(job), incident(candidate.incident()), investigation.result(),
                investigation.turns(), repairs.status(evidenceJob).turns(), validations.status(job),
                validations.history(job), approval(job),
                identifiers.display(OperationalIds.Kind.CANDIDATE, job),
                identifiers.display(OperationalIds.Kind.JOB, candidate.investigation()));
    }

    JavaRepairWorkspace.Candidate patch(UUID job) {
        var candidate = repairs.candidate(job);
        requireDiff(candidate.diff(), candidate.diffSha256());
        return candidate;
    }

    String pinnedSource(UUID job, String path) {
        var candidate = repairs.candidate(job);
        if (candidate.files().stream().noneMatch(file -> file.path().equals(path))) throw RepairQueue.conflict();
        return repairs.pinnedSource(candidate.investigation(), path);
    }

    @Transactional
    public PatchValidation.Status revalidate(UUID job, Repeat repeat) {
        if (repeat.request() == null || repeat.run() == null || repeat.request().equals(repeat.run()))
            throw RepairQueue.invalid();
        validations.lock(job);
        if (approval(job) != null) throw RepairQueue.conflict();
        requireCurrent(job, repeat.candidateHash());
        return validations.requeue(job, repeat.request(), repeat.run(), repeat.candidateHash());
    }

    @Transactional
    public PatchValidation.Status revise(UUID job, Change change) {
        if (change.request() == null || change.request().equals(job) || change.diff() == null || change.diff().isBlank()
                || change.files() == null || change.files().isEmpty() || change.files().size() > 8)
            throw RepairQueue.invalid();
        if (change.files().stream().anyMatch(file -> file == null || file.path() == null
                || !file.path().matches("bank-scripts/mock-bank-v1/src/(?:main|test)/java/(?:[A-Za-z0-9_]+/)*[A-Za-z0-9_]+\\.java")
                || !FailureEvent.hash(file.originalSha256()) || !FailureEvent.hash(file.candidateSha256()))
                || change.files().stream().map(JavaRepairWorkspace.FileChange::path).distinct().count() != change.files().size())
            throw RepairQueue.invalid();
        InvestigationContract.text(change.summary(), 320);
        if (change.diff().getBytes(StandardCharsets.UTF_8).length > 48000
                || InvestigationContract.containsCredential(change.diff())) throw RepairQueue.invalid();
        validations.lock(job);
        var original = requireCurrent(job, change.candidateHash());
        var sha = FailureEvent.digest(change.diff().getBytes(StandardCharsets.UTF_8));
        if (sha.equals(original.diffSha256())) throw RepairQueue.conflict();
        String applicationDigest = null;
        String composite = change.diff();
        List<JavaRepairWorkspace.FileChange> compositeFiles = change.files();
        if (original.validationProfileDigest() != null) {
            if (change.files().stream().anyMatch(file -> file.path().contains("/src/test/")))
                throw RepairQueue.conflict();
            applicationDigest = sha;
        }
        if (original.validationProfileDigest() != null
                && validations.status(job).profile() == PatchValidation.Profile.SELECTOR) {
            var companion = original.files().stream().filter(file -> file.path().contains("/src/test/")).findFirst()
                    .orElseThrow(RepairQueue::conflict);
            String marker = "diff --git a/" + companion.path() + " b/" + companion.path() + "\n";
            int offset = original.diff().indexOf(marker);
            if (offset < 0)
                throw RepairQueue.conflict();
            composite += original.diff().substring(offset);
            var files = new java.util.ArrayList<>(change.files());
            files.add(companion);
            compositeFiles = List.copyOf(files);
        }
        var revised = new JavaRepairWorkspace.Candidate(original.version(), change.request(), original.investigation(),
                original.incident(), original.epoch(), original.source(), change.summary(), original.evidence(),
                compositeFiles, FailureEvent.digest(composite.getBytes(StandardCharsets.UTF_8)), composite,
                original.codingPackageDigest(), applicationDigest, original.validationProfileDigest());
        var encoded = FailureEvent.JSON.writeValueAsString(revised);
        if (encoded.getBytes(StandardCharsets.UTF_8).length > 61000) throw RepairQueue.invalid();
        int inserted = jdbc.sql("""
                INSERT INTO investigation_job(job_id,incident_id,diagnosis_id,pin,model,state,parent_investigation,manual_parent)
                SELECT :new,incident_id,diagnosis_id,pin,model,'COMPLETED',parent_investigation,coalesce(manual_parent,job_id)
                FROM investigation_job WHERE job_id=:job ON CONFLICT DO NOTHING
                """).param("job", job).param("new", change.request()).update();
        if (inserted == 1) {
            jdbc.sql("INSERT INTO java_repair_candidate(job_id,candidate) VALUES (:new,CAST(:candidate AS jsonb))")
                    .param("new", change.request()).param("candidate", encoded).update();
        } else if (!revised.equals(repairs.candidate(change.request()))) throw RepairQueue.conflict();
        return validations.submit(change.request(), validations.status(job).profile());
    }

    @Transactional
    public Approval decide(UUID job, String reviewer, Decide input) {
        if (input.decision() == null || input.run() == null || !FailureEvent.hash(input.candidateHash()))
            throw RepairQueue.invalid();
        if (input.comment() != null) InvestigationContract.text(input.comment(), 500);
        validations.lock(job);
        boolean approved = input.decision() == Decision.APPROVE;
        var mode = input.publicationMode() == null ? PublicationMode.SIMULATED : input.publicationMode();
        var prior = approval(job);
        if (prior != null) {
            if (prior.decision() == input.decision() && prior.reviewer().equals(reviewer)
                    && prior.run().equals(input.run()) && prior.candidateHash().equals(input.candidateHash())
                    && Objects.equals(prior.comment(), input.comment())
                    && (!approved || prior.publicationMode() == mode
                        && Objects.equals(prior.publicationRepository(), input.publicationRepository()))) return prior;
            throw RepairQueue.conflict();
        }
        if (approved && !acceptsPublisher(mode, input.publicationRepository())) throw RepairQueue.conflict();
        var candidate = requireCurrent(job, input.candidateHash());
        var validation = validations.status(job);
        if (!validation.run().equals(input.run()) || validation.report() == null
                || !validation.candidateHash().equals(input.candidateHash())
                || input.decision() == Decision.APPROVE && !validation.approvalEligible()) throw RepairQueue.conflict();
        jdbc.sql("""
                INSERT INTO patch_review(job_id,decision,reviewer,comment,candidate_hash,diff_sha,source_commit,
                  activation_epoch,run_id,validation_report,publication_state,branch,publication_mode,publication_repository)
                VALUES (:job,:decision,:reviewer,:comment,:hash,:diff,:commit,:epoch,:run,CAST(:report AS jsonb),
                    :state,:branch,:mode,:repository)
                """).param("job", job).param("decision", input.decision().name()).param("reviewer", reviewer)
                .param("comment", input.comment()).param("hash", input.candidateHash()).param("diff", candidate.diffSha256())
                .param("commit", candidate.source().commit()).param("epoch", candidate.epoch()).param("run", validation.run())
                .param("report", FailureEvent.JSON.writeValueAsString(validation.report()))
                .param("state", approved ? "QUEUED" : null).param("branch", approved ? "repair/" + job : null)
                .param("mode", (approved ? mode : PublicationMode.SIMULATED).name())
                .param("repository", approved ? publicationRepository : null).update();
        return approval(job);
    }

    boolean acceptsPublisher(PublicationMode mode, String repository) {
        return mode == publicationMode && Objects.equals(publicationRepository, repository);
    }

    private boolean acceptsPublisher(Approval approval) {
        return approval != null && acceptsPublisher(approval.publicationMode(), approval.publicationRepository());
    }

    List<UUID> publicationQueue() {
        return jdbc.sql("""
                SELECT job_id FROM patch_review WHERE publication_mode=:mode
                  AND publication_repository IS NOT DISTINCT FROM CAST(:repository AS varchar)
                  AND (publication_state='QUEUED'
                       OR (publication_state='RUNNING' AND publication_until<=clock_timestamp()))
                ORDER BY decided_at,job_id LIMIT 16
                """).param("mode", publicationMode.name()).param("repository", publicationRepository)
                .query(UUID.class).list();
    }

    @Transactional
    public Publication claim(UUID job) {
        validations.lock(job);
        var prior = approval(job);
        if (!acceptsPublisher(prior) || prior.decision() != Decision.APPROVE) return null;
        var key = jdbc.sql("""
                UPDATE patch_review SET publication_state='RUNNING', publication_key=gen_random_uuid(),
                    publication_until=clock_timestamp()+interval '5 minutes',error=NULL
                WHERE job_id=:job AND (publication_state='QUEUED'
                    OR (publication_state='RUNNING' AND publication_until<=clock_timestamp()))
                RETURNING publication_key
                """).param("job", job).query(UUID.class).optional();
        if (key.isEmpty()) return null;
        try {
            var candidate = verifyApproval(job, prior);
            return new Publication(key.orElseThrow(), candidate, approval(job), incident(candidate.incident()));
        } catch (ResponseStatusException stale) {
            fail(job, PublicationError.STALE, null, null);
            return null;
        }
    }

    @Transactional
    public void verifyPublication(UUID job, UUID key) {
        validations.lock(job);
        requireLease(job, key);
        var approval = approval(job);
        if (!acceptsPublisher(approval)) throw RepairQueue.conflict();
        verifyApproval(job, approval);
    }

    @Transactional
    public Approval finish(UUID job, Published result) {
        validations.lock(job);
        var prior = approval(job);
        if (!acceptsPublisher(prior) || result.key() == null) throw RepairQueue.conflict();
        if (result.commit() != null && !result.commit().matches("[a-f0-9]{40}|[a-f0-9]{64}"))
            throw RepairQueue.invalid();
        if (result.error() == null) {
            String destination = prior.publicationMode() == PublicationMode.GITHUB
                    ? "https://github.com/" + prior.publicationRepository()
                    : "https://example.invalid/local/repairs";
            if (result.commit() == null || result.prUrl() == null || !Pattern.compile(
                    Pattern.quote(destination) + "/pull/[1-9][0-9]{0,11}", Pattern.CASE_INSENSITIVE)
                    .matcher(result.prUrl()).matches())
                throw RepairQueue.invalid();
        } else if (result.prUrl() != null) throw RepairQueue.invalid();
        boolean sameKey = jdbc.sql("SELECT publication_key=:key FROM patch_review WHERE job_id=:job")
                .param("job", job).param("key", result.key()).query(Boolean.class).single();
        if (sameKey && (("PUBLISHED".equals(prior.publicationState()) && result.error() == null
                && Objects.equals(prior.commit(), result.commit()) && Objects.equals(prior.prUrl(), result.prUrl()))
                || ("FAILED".equals(prior.publicationState()) && (result.error() == prior.error()
                    && (result.commit() == null || Objects.equals(prior.commit(), result.commit()))
                    || prior.error() == PublicationError.STALE && result.error() == null
                    && Objects.equals(prior.commit(), result.commit()) && Objects.equals(prior.prUrl(), result.prUrl())))))
            return prior;
        requireLease(job, result.key());
        if (result.error() != null) fail(job, result.error(), result.commit(), null);
        else {
            // An external result can arrive after the activation changed. It remains a failed approval.
            try {
                verifyApproval(job, prior);
            } catch (ResponseStatusException stale) {
                fail(job, PublicationError.STALE, result.commit(), result.prUrl());
                return approval(job);
            }
            jdbc.sql("""
                    UPDATE patch_review SET publication_state='PUBLISHED',publication_until=NULL,commit_sha=:commit,pr_url=:url
                    WHERE job_id=:job
                    """).param("job", job).param("commit", result.commit()).param("url", result.prUrl()).update();
        }
        return approval(job);
    }

    @Transactional
    public Approval retry(UUID job) {
        validations.lock(job);
        var prior = approval(job);
        if (!acceptsPublisher(prior) || prior.decision() != Decision.APPROVE) throw RepairQueue.conflict();
        verifyApproval(job, prior);
        jdbc.sql("""
                UPDATE patch_review SET publication_state='QUEUED',publication_key=NULL,error=NULL
                WHERE job_id=:job AND publication_state='FAILED'
                """).param("job", job).update();
        return approval(job);
    }

    private void fail(UUID job, PublicationError error, String commit, String prUrl) {
        jdbc.sql("""
                UPDATE patch_review SET publication_state='FAILED',publication_until=NULL,error=:error,
                    commit_sha=coalesce(:commit,commit_sha),pr_url=coalesce(:url,pr_url) WHERE job_id=:job
                """).param("job", job).param("error", error.name()).param("commit", commit).param("url", prUrl).update();
    }

    private void requireLease(UUID job, UUID key) {
        if (key == null || !jdbc.sql("""
                SELECT EXISTS(SELECT 1 FROM patch_review WHERE job_id=:job AND publication_key=:key
                    AND publication_state='RUNNING' AND publication_until>clock_timestamp())
                """).param("job", job).param("key", key).query(Boolean.class).single()) throw RepairQueue.conflict();
    }

    private JavaRepairWorkspace.Candidate verifyApproval(UUID job, Approval approval) {
        var candidate = requireCurrent(job, approval.candidateHash());
        var latest = validations.status(job);
        if (approval.decision() != Decision.APPROVE || !latest.approvalEligible() || !latest.run().equals(approval.run())
                || !latest.report().equals(approval.report()) || !candidate.diffSha256().equals(approval.diffSha())
                || !candidate.source().commit().equals(approval.sourceCommit()) || candidate.epoch() != approval.epoch())
            throw RepairQueue.conflict();
        return candidate;
    }

    private JavaRepairWorkspace.Candidate requireCurrent(UUID job, String hash) {
        if (!FailureEvent.hash(hash)) throw RepairQueue.invalid();
        String actual = jdbc.sql("""
                SELECT encode(sha256(convert_to(candidate::text,'UTF8')),'hex')
                FROM java_repair_candidate WHERE job_id=:job FOR SHARE
                """).param("job", job).query(String.class).optional().orElseThrow(RepairQueue::conflict);
        if (!actual.equals(hash) || !validations.status(job).candidateHash().equals(hash)) throw RepairQueue.conflict();
        var candidate = patch(job);
        repairs.requireCurrentCandidate(job, candidate);
        return candidate;
    }

    private static void requireDiff(String diff, String sha) {
        if (diff == null || !FailureEvent.digest(diff.getBytes(StandardCharsets.UTF_8)).equals(sha))
            throw RepairQueue.conflict();
    }

    void observe(String event, UUID job, String linkType, UUID linkId, String outcome) {
        if (!RepairTelemetry.enabled()) return;
        try (var span = RepairTelemetry.linked(event, RepairTelemetry.anchor(linkType, linkId))) {
            span.identity(identifiers.display(OperationalIds.Kind.CANDIDATE, job), job);
            span.outcome(outcome);
        } catch (RuntimeException ignored) {
            // The authoritative decision or publication is independent of telemetry.
        }
    }

    private String candidateHash(UUID job) {
        return jdbc.sql("""
                SELECT encode(sha256(convert_to(candidate::text,'UTF8')),'hex') FROM java_repair_candidate WHERE job_id=:job
                """).param("job", job).query(String.class).optional().orElseThrow(RepairQueue::conflict);
    }

    private Incident incident(UUID id) {
        return jdbc.sql("""
                SELECT bank_id,script_version,epoch,state,operation,page_role,failure_count,operational_id FROM incident WHERE incident_id=:id
                """).param("id", id).query((r,i) -> new Incident(id, r.getString(1), r.getString(2), r.getLong(3),
                        r.getString(4), r.getString(5), r.getString(6), r.getLong(7), r.getString(8))).single();
    }

    private Approval approval(UUID job) {
        return jdbc.sql("""
                SELECT decision,reviewer,comment,decided_at,candidate_hash,diff_sha,source_commit,activation_epoch,
                    run_id,validation_report::text,publication_state,branch,commit_sha,pr_url,error,publication_mode,publication_repository
                FROM patch_review WHERE job_id=:job
                """).param("job", job).query((r,i) -> new Approval(Decision.valueOf(r.getString(1)), r.getString(2),
                        r.getString(3), r.getObject(4, OffsetDateTime.class), r.getString(5), r.getString(6), r.getString(7),
                        r.getLong(8), r.getObject(9, UUID.class),
                        FailureEvent.JSON.readValue(r.getString(10), PatchValidation.Report.class), r.getString(11),
                        r.getString(12), r.getString(13), r.getString(14),
                        r.getString(15) == null ? null : PublicationError.valueOf(r.getString(15)),
                        PublicationMode.valueOf(r.getString(16)), r.getString(17))).optional().orElse(null);
    }
}
