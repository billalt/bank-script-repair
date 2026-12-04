package local.bankscriptrepair.ngwi.supervision;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import local.bankscriptrepair.bankscript.api.BankOperation;

import static org.junit.jupiter.api.Assertions.*;

class InMemorySnapshotSamplerTest {
    private static final SnapshotSampler.Key LOGIN =
            new SnapshotSampler.Key("bank", "v1", "a".repeat(64), BankOperation.LOGIN);

    @Test void concurrentRequestsGrantExactlyOneReservationAndReleaseAllowsRetry() throws Exception {
        var sampler = new InMemorySnapshotSampler(Duration.ofHours(1), 10, System::nanoTime);
        var start = new CountDownLatch(1);
        var futures = new ArrayList<Future<Optional<SnapshotSampler.Reservation>>>();
        var granted = new ArrayList<SnapshotSampler.Reservation>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 24; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return sampler.reserve(LOGIN);
                }));
            }
            start.countDown();
            for (var future : futures) future.get(3, TimeUnit.SECONDS).ifPresent(granted::add);
        }
        assertEquals(1, granted.size());
        assertTrue(sampler.reserve(LOGIN).isEmpty());
        granted.getFirst().close();
        try (var ignored = sampler.reserve(LOGIN).orElseThrow()) {
            granted.getFirst().delivered();
            assertTrue(sampler.reserve(LOGIN).isEmpty());
        }
        assertTrue(sampler.reserve(LOGIN).isPresent());
    }

    @Test void commitsAnHourFromDeliveryAndSamplesEachKeyDimensionIndependently() {
        var now = new AtomicLong();
        var interval = Duration.ofHours(1);
        var sampler = new InMemorySnapshotSampler(interval, 10, now::get);
        try (var pending = sampler.reserve(LOGIN).orElseThrow()) {
            now.set(interval.toNanos());
            assertTrue(sampler.reserve(LOGIN).isEmpty());
            pending.delivered();
        }
        try (var bank = sampler.reserve(new SnapshotSampler.Key("other", "v1", LOGIN.artifactDigest(), LOGIN.operation())).orElseThrow();
             var version = sampler.reserve(new SnapshotSampler.Key(LOGIN.bankId(), "v2", LOGIN.artifactDigest(), LOGIN.operation())).orElseThrow();
             var digest = sampler.reserve(new SnapshotSampler.Key(LOGIN.bankId(), "v1", "b".repeat(64), LOGIN.operation())).orElseThrow();
             var operation = sampler.reserve(new SnapshotSampler.Key(LOGIN.bankId(), "v1", LOGIN.artifactDigest(), BankOperation.GET_ACCOUNTS)).orElseThrow()) {
            now.set(interval.toNanos() * 2 - 1);
            assertTrue(sampler.reserve(LOGIN).isEmpty());
            now.incrementAndGet();
            assertTrue(sampler.reserve(LOGIN).isPresent());
        }
    }

    @Test void fullTableProtectsReservationsAndReclaimsExpiredSuccesses() {
        var now = new AtomicLong();
        var sampler = new InMemorySnapshotSampler(Duration.ofSeconds(1), 1, now::get);
        var other = new SnapshotSampler.Key("other", "v1", LOGIN.artifactDigest(), BankOperation.LOGIN);
        try (var pending = sampler.reserve(LOGIN).orElseThrow()) {
            assertTrue(sampler.reserve(other).isEmpty());
            pending.delivered();
        }
        assertTrue(sampler.reserve(other).isEmpty());
        now.set(Duration.ofSeconds(1).toNanos());
        assertTrue(sampler.reserve(other).isPresent());
    }

    @Test void pendingLeaseExpiresAndStaleAcknowledgmentCannotChangeItsReplacement() {
        var now = new AtomicLong();
        var sampler = new InMemorySnapshotSampler(Duration.ofSeconds(30), 1, now::get);
        var budget = new SnapshotSampler.Budget(Deadline.from(0, Duration.ofSeconds(1)),
                Duration.ofSeconds(1), Duration.ZERO);
        var original = sampler.reserve(LOGIN, budget).orElseThrow();
        assertTrue(sampler.reserve(LOGIN).isEmpty());
        now.set(Duration.ofSeconds(2).toNanos());
        assertTrue(original.expired());
        try (var replacement = sampler.reserve(LOGIN).orElseThrow()) {
            original.deliveredAfterStorage();
            original.releaseAfterStorage();
            assertTrue(sampler.reserve(LOGIN).isEmpty());
        }
        assertTrue(sampler.reserve(LOGIN).isPresent());
    }
}
