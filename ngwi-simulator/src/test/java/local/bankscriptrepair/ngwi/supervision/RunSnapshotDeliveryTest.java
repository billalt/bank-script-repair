package local.bankscriptrepair.ngwi.supervision;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Currency;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Policy;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankSnapshot;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector;
import local.bankscriptrepair.ngwi.worker.protocol.ScriptIdentity;
import local.bankscriptrepair.ngwi.worker.protocol.SnapshotEvidence;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerRequest;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerResult;

import static org.junit.jupiter.api.Assertions.*;

class RunSnapshotDeliveryTest {
    private static final Duration TIME = Duration.ofSeconds(5);
    private static final Policy POLICY = Policy.defaults(Set.of("loginForm"), new byte[32]);
    private static final ScriptIdentity SCRIPT = new ScriptIdentity("bank", "v1", "r1", "a".repeat(64));
    private static final SnapshotSampler.Key LOGIN =
            new SnapshotSampler.Key(SCRIPT.bankId(), SCRIPT.scriptVersion(), SCRIPT.artifactDigest(), BankOperation.LOGIN);

    @Test void releasesMissingRejectedAndAbandonedEvidence() {
        var sampler = new InMemorySnapshotSampler(Duration.ofHours(1), 8, System::nanoTime);
        for (int path = 0; path < 3; path++) {
            try (var delivery = new RunSnapshotDelivery(POLICY, sampler, TIME, snapshots -> false)) {
                var deadline = Deadline.after(TIME);
                var request = delivery.plan(request(), deadline);
                assertTrue(request.evidence().successes().contains(BankOperation.LOGIN));
                assertTrue(sampler.reserve(LOGIN).isEmpty());
                if (path == 0) delivery.accept(request, result(request).withEvidence(null), deadline);
                if (path == 1) delivery.accept(request, result(request), deadline);
            }
            try (var retry = sampler.reserve(LOGIN).orElseThrow()) {
                assertTrue(sampler.reserve(LOGIN).isEmpty());
            }
        }
    }

    @Test void commitsOnlySuccessfullyDeliveredOperations() {
        var sampler = new InMemorySnapshotSampler(Duration.ofHours(1), 8, System::nanoTime);
        var deadline = Deadline.after(TIME);
        try (var delivery = new RunSnapshotDelivery(POLICY, sampler, TIME, snapshots -> snapshots.size() == 1)) {
            var request = delivery.plan(request(), deadline);
            delivery.accept(request, result(request), deadline);
        }
        assertTrue(sampler.reserve(LOGIN).isEmpty());
        assertTrue(sampler.reserve(new SnapshotSampler.Key(SCRIPT.bankId(), SCRIPT.scriptVersion(),
                SCRIPT.artifactDigest(), BankOperation.GET_ACCOUNTS)).isPresent());
    }

    @Test void keepsConfirmedReservationsWhenAnotherOperationFails() {
        var acquired = EnumSet.noneOf(BankOperation.class);
        var attempts = new ArrayList<BankOperation>();
        SnapshotSampler sampler = (key, budget) -> {
            attempts.add(key.operation());
            if (attempts.size() == 2) throw new IllegalStateException("sampling unavailable");
            acquired.add(key.operation());
            return Optional.of(reservation(() -> {}, () -> acquired.remove(key.operation())));
        };
        try (var delivery = new RunSnapshotDelivery(POLICY, sampler, TIME, snapshots -> true)) {
            var plan = delivery.plan(request(), Deadline.after(TIME)).evidence();
            assertEquals(3, attempts.size());
            assertEquals(2, acquired.size());
            assertEquals(acquired, plan.successes());
        }
        assertTrue(acquired.isEmpty());
    }

    @Test void acceptsFailureEvidenceWhenEveryReservationThrows() {
        SnapshotSampler unavailable = (key, budget) -> { throw new IllegalStateException("sampling unavailable"); };
        var accepted = new ArrayList<Outcome>();
        try (var delivery = new RunSnapshotDelivery(POLICY, unavailable, TIME, snapshots ->
                accepted.addAll(snapshots.stream().map(snapshot -> snapshot.outcome()).toList()))) {
            var deadline = Deadline.after(TIME);
            var request = delivery.plan(request(), deadline);
            assertTrue(request.evidence().successes().isEmpty());
            var collector = collector(request);
            collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.FAILURE,
                    budget -> Optional.of("0\tbody\t\t\t")).complete(Outcome.FAILURE);
            var result = WorkerResult.workerFailure(request, WorkerResult.WorkerFailureCode.SCRIPT_EXECUTION_FAILED)
                    .withEvidence(SnapshotEvidence.encode(request, collector.captures()));
            delivery.accept(request, result, deadline);
            assertEquals(List.of(Outcome.FAILURE), accepted);
        }
    }

    @Test void finalizesRemainingEvidenceWhenOneAcceptedReservationThrows() {
        var finalized = new ArrayList<BankOperation>();
        var released = EnumSet.noneOf(BankOperation.class);
        SnapshotSampler sampler = (key, budget) -> Optional.of(reservation(() -> {
            finalized.add(key.operation());
            if (finalized.size() == 1) throw new IllegalStateException("delivery reply lost");
        }, () -> released.add(key.operation())));
        var accepted = new ArrayList<BankOperation>();
        try (var delivery = new RunSnapshotDelivery(POLICY, sampler, TIME, snapshots ->
                accepted.addAll(snapshots.stream().map(snapshot -> snapshot.operation()).toList()))) {
            var deadline = Deadline.after(TIME);
            var request = delivery.plan(request(), deadline);
            var collector = collector(request);
            collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.SUCCESS,
                    budget -> Optional.of("0\tbody\t\t\t")).complete(Outcome.SUCCESS);
            collector.capture(BankOperation.GET_ACCOUNTS, PageRole.ACCOUNTS, Outcome.SUCCESS,
                    budget -> Optional.of("0\tbody\t\t\t")).complete(Outcome.SUCCESS);
            delivery.accept(request, success(request, collector), deadline);
        }
        assertEquals(Set.of(BankOperation.LOGIN, BankOperation.GET_ACCOUNTS), Set.copyOf(accepted));
        assertEquals(accepted, finalized);
        assertEquals(SnapshotEvidence.OPERATIONS, released);
    }

    private static SnapshotSampler.Reservation reservation(Runnable deliver, Runnable release) {
        return new SnapshotSampler.Reservation() {
            @Override public void delivered() { deliver.run(); }
            @Override public void close() { release.run(); }
        };
    }

    private static WorkerRequest request() {
        var config = new BankScriptConfig(URI.create("https://bank.test"), "synthetic", "synthetic-pass", TIME, TIME, TIME);
        return new WorkerRequest(1, UUID.randomUUID(), SCRIPT, "bank.Script", "/bundle", config);
    }

    private static WorkerResult result(WorkerRequest request) {
        var collector = collector(request);
        collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.SUCCESS,
                budget -> Optional.of("0\tbody\t\t\t\n1\tform\tloginForm\t\t")).complete(Outcome.SUCCESS);
        return success(request, collector);
    }

    private static HtmlSnapshotCollector collector(WorkerRequest request) {
        return new HtmlSnapshotCollector(SnapshotEvidence.identity(request), POLICY, () -> TIME.toNanos(),
                request.evidence().successes());
    }

    private static WorkerResult success(WorkerRequest request, HtmlSnapshotCollector collector) {
        return WorkerResult.success(request, new BankSnapshot(BigDecimal.ZERO, Currency.getInstance("USD"), List.of()))
                .withEvidence(SnapshotEvidence.encode(request, collector.captures()));
    }
}
