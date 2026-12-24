package local.bankscriptrepair.incident;

import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Small durable hand-off loop for the local POC; all work remains in existing queues. */
@Component
@ConditionalOnProperty(name = "incident.workflow.automatic", havingValue = "true")
class AutomaticWorkflow {
    private final JdbcClient jdbc;
    private final InvestigationQueue investigations;
    private final PatchValidation validation;

    AutomaticWorkflow(JdbcClient jdbc, InvestigationQueue investigations, PatchValidation validation) {
        this.jdbc = jdbc;
        this.investigations = investigations;
        this.validation = validation;
    }

    @Scheduled(fixedDelay = 1500, initialDelay = 1000)
    void advance() {
        for (UUID diagnosis : jdbc.sql("""
                SELECT d.job_id FROM diagnosis_job d JOIN incident i USING(incident_id)
                WHERE d.state='COMPLETED' AND i.state IN ('OPEN','NEEDS_REVIEW')
                  AND d.preparation_status='READY' AND d.result->>'finding'='STRUCTURE_CHANGED'
                  AND NOT EXISTS (SELECT 1 FROM investigation_job j WHERE j.diagnosis_id=d.job_id
                                  AND j.parent_investigation IS NULL)
                ORDER BY d.created_at,d.job_id LIMIT 8
                """).query(UUID.class).list()) safe(() -> investigations.admit(diagnosis));

        for (UUID parent : jdbc.sql("""
                SELECT p.job_id FROM investigation_job p JOIN diagnosis_job d ON d.job_id=p.diagnosis_id
                WHERE p.parent_investigation IS NULL AND p.state='COMPLETED'
                  AND d.preparation_status='READY' AND d.result->>'finding'='STRUCTURE_CHANGED'
                  AND p.result->>'disposition'='FINDINGS'
                  AND NOT EXISTS (SELECT 1 FROM investigation_job c WHERE c.parent_investigation=p.job_id)
                ORDER BY p.created_at,p.job_id LIMIT 8
                """).query(UUID.class).list()) safe(() -> investigations.admitRepair(parent));

        for (var candidate : jdbc.sql("""
                SELECT c.job_id,i.operation,(c.candidate->>'validationProfileDigest') IS NOT NULL FROM java_repair_candidate c
                JOIN investigation_job j ON j.job_id=c.job_id
                JOIN incident i ON i.incident_id=j.incident_id
                WHERE NOT EXISTS (SELECT 1 FROM patch_validation v WHERE v.job_id=c.job_id)
                ORDER BY j.created_at,c.job_id LIMIT 8
                """).query((r,n) -> new Candidate(r.getObject(1, UUID.class), r.getString(2), r.getBoolean(3))).list()) {
            var profile = switch (candidate.operation()) {
                case "LOGIN" -> PatchValidation.Profile.SELECTOR;
                case "GET_ACCOUNTS" -> PatchValidation.Profile.ACCOUNTS;
                case "GET_TRANSACTIONS" -> candidate.reviewed()
                        ? PatchValidation.Profile.TRANSACTIONS : PatchValidation.Profile.PAGINATION;
                default -> null;
            };
            if (profile != null) safe(() -> validation.submit(candidate.job(), profile));
        }
    }

    private static void safe(Runnable step) {
        try { step.run(); } catch (RuntimeException ignored) {
            // Eligibility is rechecked by the existing transactional queue on each pass.
        }
    }

    private record Candidate(UUID job, String operation, boolean reviewed) {}
}
