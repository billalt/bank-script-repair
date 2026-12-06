package local.bankscriptrepair.incident;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import local.bankscriptrepair.incident.SnapshotEvidenceClient.EvidenceFailure;
import local.bankscriptrepair.incident.WorkflowOwnership.Ownership;

@Component
@ConditionalOnProperty(name = "incident.diagnosis.enabled", havingValue = "true")
final class DiagnosisRunner implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisRunner.class);
    private final DiagnosisQueue queue;
    private final WorkflowOwnership ownership;
    private final SnapshotEvidenceClient evidence;
    private final DiagnosisInputPreparation preparation;
    private volatile ScheduledExecutorService executor;

    DiagnosisRunner(DiagnosisQueue queue, WorkflowOwnership ownership, SnapshotEvidenceClient evidence,
                    DiagnosisInputPreparation preparation) {
        this.queue = queue;
        this.ownership = ownership;
        this.evidence = evidence;
        this.preparation = preparation;
    }

    @Override public synchronized void start() {
        if (executor != null) return;
        executor = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("incident-diagnosis").factory());
        executor.scheduleWithFixedDelay(this::runOne, 0, 500, TimeUnit.MILLISECONDS);
    }

    @Override public synchronized void stop() {
        var current = executor;
        if (current == null) return;
        current.shutdownNow();
        try {
            current.awaitTermination(6, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } finally {
            executor = null;
        }
    }

    @Override public boolean isRunning() { return executor != null; }

    private void runOne() {
        try {
            for (var expired : queue.expired()) {
                if (Thread.currentThread().isInterrupted()) return;
                ownership.recoverReadOnly(expired);
            }
            for (var job : queue.ready()) {
                if (Thread.currentThread().isInterrupted()) return;
                var claimed = ownership.claimReadOnly(job);
                if (claimed.isPresent()) {
                    diagnose(claimed.get());
                    return;
                }
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException error) {
            // A failed state write leaves the database lease for fenced recovery.
            LOG.warn("Read-only diagnosis operation deferred");
        }
    }

    void diagnose(Ownership owner) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        var context = queue.context(owner);
        if (context == null) return;
        if (context.failure() == null) {
            ownership.finishReadOnly(owner, DiagnosisFinding.EVIDENCE_MISSING, false);
            return;
        }
        try {
            var failureShape = evidence.verify(context.failure());
            if (context.normalizedFailureSha256() != null
                    && (context.profileId() != null || failureShape.sha256() != null)
                    && !context.normalizedFailureSha256().equals(failureShape.sha256())) {
                ownership.finishReadOnly(owner, DiagnosisFinding.NORMALIZATION_UNKNOWN,
                        DiagnosisInput.Preparation.blocked(DiagnosisInput.Status.POLICY_MISMATCH));
                return;
            }
            if (context.baselineAbsent()) {
                ownership.finishReadOnly(owner, DiagnosisFinding.NO_BASELINE, false);
                return;
            }
            var baseline = context.baseline();
            if (baseline == null) {
                var selected = evidence.baseline(context.failure());
                if (selected.isEmpty() && !context.baselineDue()) {
                    ownership.finishReadOnly(owner, null, false);
                    return;
                }
                baseline = selected.orElse(null);
                if (!ownership.pinBaseline(owner, baseline)) return;
            }
            if (baseline == null) {
                ownership.finishReadOnly(owner, DiagnosisFinding.NO_BASELINE, false);
                return;
            }
            if (!baseline.baselineFor(context.failure())) {
                ownership.finishReadOnly(owner, DiagnosisFinding.EVIDENCE_CORRUPT, false);
                return;
            }
            var baselineShape = evidence.verify(baseline);
            var finding = DiagnosisFinding.compare(context.failure(), failureShape, baseline, baselineShape);
            var input = preparation.prepare(owner.job(), context, baseline, failureShape, baselineShape,
                    evidence.profileId(context.failure()), deadline);
            ownership.finishReadOnly(owner, finding, input);
        } catch (EvidenceFailure error) {
            var finding = switch (error.fault) {
                case MISSING -> DiagnosisFinding.EVIDENCE_MISSING;
                case CORRUPT -> DiagnosisFinding.EVIDENCE_CORRUPT;
                case ACCESS_DENIED -> DiagnosisFinding.EVIDENCE_ACCESS_DENIED;
                case UNAVAILABLE -> DiagnosisFinding.EVIDENCE_UNAVAILABLE;
            };
            ownership.finishReadOnly(owner, finding, error.fault == SnapshotEvidenceClient.Fault.UNAVAILABLE);
        }
    }
}
