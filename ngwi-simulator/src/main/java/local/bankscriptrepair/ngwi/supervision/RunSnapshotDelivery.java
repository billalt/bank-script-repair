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
import local.bankscriptrepair.hintsdk.RunEvidence;
import local.bankscriptrepair.ngwi.worker.protocol.SnapshotEvidence;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerRequest;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerResult;

/** Owns one run's reservations, including all early and exceptional exits. */
final class RunSnapshotDelivery implements AutoCloseable {
    private final Policy policy;
    private final SnapshotSampler sampler;
    private final Duration cleanupTimeout;
    private final Predicate<List<HtmlSnapshot>> deliver;
    private final SnapshotDispatch dispatch;
    private final EnumMap<BankOperation, SnapshotSampler.Reservation> reservations = new EnumMap<>(BankOperation.class);

    RunSnapshotDelivery(Policy policy, SnapshotSampler sampler, Duration cleanupTimeout,
                        Predicate<List<HtmlSnapshot>> deliver) {
        this(policy, sampler, cleanupTimeout, deliver, null);
    }

    RunSnapshotDelivery(Policy policy, SnapshotSampler sampler, Duration cleanupTimeout,
                        Predicate<List<HtmlSnapshot>> deliver, SnapshotDispatch dispatch) {
        this.policy = policy;
        this.sampler = sampler;
        this.cleanupTimeout = cleanupTimeout;
        this.deliver = deliver;
        this.dispatch = dispatch;
    }

    int protocolVersion() { return dispatch == null ? WorkerRequest.PROTOCOL_VERSION : dispatch.protocolVersion(); }

    WorkerRequest plan(WorkerRequest request, Deadline deadline) {
        if (policy == null || deadline.expired()) return request;
        try {
            var script = request.script();
            var budget = new SnapshotSampler.Budget(deadline, cleanupTimeout, policy.headroom());
            for (BankOperation operation : SnapshotEvidence.OPERATIONS) {
                if (deadline.expired() || Thread.currentThread().isInterrupted()) break;
                var key = new SnapshotSampler.Key(script.bankId(), script.scriptVersion(), script.artifactDigest(), operation);
                try {
                    sampler.reserve(key, budget).ifPresent(reservation -> reservations.put(operation, reservation));
                } catch (RuntimeException ignored) {
                    // Failure capture and previously acquired reservations remain usable.
                }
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
            if (dispatch != null) {
                var captures = SnapshotEvidence.decodeCaptures(request, result);
                RunEvidence.Trace trace = null;
                if (request.protocolVersion() == WorkerRequest.TIMELINE_PROTOCOL_VERSION) {
                    trace = SnapshotEvidence.decodeTrace(request, result);
                    if (trace == null) trace = new RunEvidence.Trace(List.of(), true, true, null, List.of());
                }
                if ((captures.isEmpty() && trace == null) || deadline.expired()) return;
                var transferred = new EnumMap<BankOperation, SnapshotSampler.Reservation>(BankOperation.class);
                for (var capture : captures) {
                    var snapshot = capture.snapshot();
                    var reservation = reservations.get(snapshot.operation());
                    if (snapshot.outcome() == Outcome.SUCCESS && reservation != null) {
                        transferred.put(snapshot.operation(), reservation);
                    }
                }
                reservations.keySet().removeAll(dispatch.dispatch(captures, transferred, result, trace));
                return;
            }
            var snapshots = SnapshotEvidence.decode(request, result);
            if (snapshots.isEmpty() || deadline.expired() || !deliver.test(snapshots)) return;
            for (var snapshot : snapshots) {
                if (snapshot.outcome() == Outcome.SUCCESS) {
                    var reservation = reservations.get(snapshot.operation());
                    if (reservation != null) {
                        try {
                            reservation.delivered();
                        } catch (RuntimeException ignored) {
                            // The handoff has accepted this evidence. The backend owns any ambiguous lease.
                        }
                    }
                }
            }
        } catch (RuntimeException error) {
            // Evidence delivery is optional. Unused reservations are released on close.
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
