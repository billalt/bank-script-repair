package local.bankscriptrepair.ngwi.supervision;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Policy;
import local.bankscriptrepair.hintsdk.HtmlSnapshot;
import local.bankscriptrepair.ngwi.worker.protocol.SnapshotEvidence;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerRequest;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerResult;

/** Owns one run's reservations, including all early and exceptional exits. */
final class RunSnapshotDelivery implements AutoCloseable {
    private final Policy policy;
    private final SnapshotSampler sampler;
    private final Predicate<List<HtmlSnapshot>> deliver;
    private final EnumMap<BankOperation, SnapshotSampler.Reservation> reservations = new EnumMap<>(BankOperation.class);

    RunSnapshotDelivery(Policy policy, SnapshotSampler sampler, Predicate<List<HtmlSnapshot>> deliver) {
        this.policy = policy;
        this.sampler = sampler;
        this.deliver = deliver;
    }

    WorkerRequest plan(WorkerRequest request, Deadline deadline) {
        if (policy == null || deadline.expired()) return request;
        try {
            var script = request.script();
            for (BankOperation operation : SnapshotEvidence.OPERATIONS) {
                var key = new SnapshotSampler.Key(script.bankId(), script.scriptVersion(), script.artifactDigest(), operation);
                sampler.reserve(key).ifPresent(reservation -> reservations.put(operation, reservation));
            }
            var issuedAt = Instant.now();
            var remaining = Duration.ofNanos(deadline.remaining());
            var evidence = new SnapshotEvidence.Plan(policy, reservations.keySet(), issuedAt, remaining);
            return new WorkerRequest(request.protocolVersion(), request.runId(), script, request.implementationClass(),
                    request.bundleLocation(), request.config(), evidence);
        } catch (RuntimeException | TimeoutException error) {
            close();
            return request;
        }
    }

    void accept(WorkerRequest request, WorkerResult result, Deadline deadline) {
        if (request.evidence() == null || deadline.expired() || Thread.currentThread().isInterrupted()) return;
        try {
            var snapshots = SnapshotEvidence.decode(request, result);
            if (snapshots.isEmpty() || deadline.expired() || !deliver.test(snapshots)) return;
            for (var snapshot : snapshots) {
                if (snapshot.outcome() == Outcome.SUCCESS) {
                    var reservation = reservations.get(snapshot.operation());
                    if (reservation != null) reservation.delivered();
                }
            }
        } catch (RuntimeException error) {
            // Evidence delivery is optional. Uncommitted reservations are released on close.
        }
    }

    @Override public void close() {
        for (var reservation : reservations.values()) {
            try {
                reservation.close();
            } catch (RuntimeException ignored) {
                // A sampling backend failure must not replace the banking outcome.
            }
        }
        reservations.clear();
    }
}
