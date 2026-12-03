package local.bankscriptrepair.ngwi.supervision;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.ngwi.worker.protocol.SnapshotEvidence;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

class RedisSnapshotSamplerTest {
    private static final Duration CLEANUP = Duration.ofSeconds(1);

    @Test @Timeout(5) void stallsAreBoundedAcrossCommandsAndByTheRunDeadline() throws Exception {
        try (var socket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
             var sampler = new RedisSnapshotSampler(new RedisSnapshotSampler.Settings(null, socket.getLocalPort(),
                     "blackhole", Duration.ofSeconds(1), Duration.ofMillis(150)), Duration.ofHours(1));
             var threads = Executors.newSingleThreadExecutor()) {
            // Accept the TCP connection without reading the handshake or returning a Redis reply.
            var handshake = threads.submit(() -> {
                try (var ignored = socket.accept()) {
                    Thread.sleep(Duration.ofSeconds(3));
                }
                return null;
            });
            try {
                var budget = new SnapshotSampler.Budget(Deadline.after(Duration.ofSeconds(2)), CLEANUP, Duration.ZERO);
                assertTimeout(Duration.ofMillis(500), () -> {
                    for (BankOperation operation : SnapshotEvidence.OPERATIONS) {
                        assertTrue(sampler.reserve(key(operation), budget).isEmpty());
                    }
                });
                assertEquals(0, budget.waitNanos(Duration.ofMillis(150)));

                var expired = new SnapshotSampler.Budget(Deadline.after(Duration.ZERO), CLEANUP, Duration.ZERO);
                assertTrue(sampler.reserve(key(BankOperation.LOGIN), expired).isEmpty());
            } finally {
                handshake.cancel(true);
                socket.close();
                assertTrue(handshake.isCancelled());
                threads.shutdownNow();
                assertTrue(threads.awaitTermination(1, TimeUnit.SECONDS));
            }
        }
    }

    @Test void hashesUnambiguousIdentityAndSeparatesNamespaces() {
        var a = new SnapshotSampler.Key("ab", "c", "a".repeat(64), BankOperation.LOGIN);
        var b = new SnapshotSampler.Key("a", "bc", "a".repeat(64), BankOperation.LOGIN);
        try (var first = sampler("one"); var second = sampler("two")) {
            String key = first.redisKey(a);
            assertTrue(key.matches("ngwi:snapshot-sampling:v1:one:[0-9a-f]{64}"));
            assertEquals(key, first.redisKey(a));
            assertNotEquals(key, first.redisKey(b));
            assertNotEquals(key, second.redisKey(a));
        }
    }

    @Test @Timeout(5) void simultaneousOutagesBoundPendingCommandsAndReleaseClientThreads() throws Exception {
        var existingThreads = Thread.getAllStackTraces().keySet();
        List<Thread> commandThreads;
        try (var socket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
             var sampler = new RedisSnapshotSampler(new RedisSnapshotSampler.Settings(null, socket.getLocalPort(),
                     "saturation", Duration.ofSeconds(1), Duration.ofMillis(150)), Duration.ofHours(1));
             var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new CountDownLatch(1);
            var calls = new ArrayList<Future<Boolean>>();
            for (int call = 0; call < 32; call++) {
                calls.add(callers.submit(() -> {
                    start.await();
                    var budget = new SnapshotSampler.Budget(Deadline.after(Duration.ofSeconds(2)), CLEANUP, Duration.ZERO);
                    return sampler.reserve(key(BankOperation.LOGIN), budget).isEmpty();
                }));
            }
            start.countDown();
            assertTimeout(Duration.ofSeconds(1), () -> {
                for (var call : calls) assertTrue(call.get(500, TimeUnit.MILLISECONDS));
            });
            commandThreads = Thread.getAllStackTraces().keySet().stream()
                    .filter(thread -> !existingThreads.contains(thread)
                            && thread.getName().startsWith("ngwi-redis-sampling-")).toList();
            assertEquals(4, commandThreads.size(), "one sampler must cap saturated work at four threads");
        }
        for (Thread thread : commandThreads) {
            assertTrue(thread.join(Duration.ofSeconds(1)), "Redis command thread leaked after shutdown");
        }
    }

    @Test void validatesSettings() {
        assertThrows(IllegalArgumentException.class,
                () -> new RedisSnapshotSampler.Settings(null, 0, null, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> new RedisSnapshotSampler.Settings(null, null, "bad:namespace", null, null));
        assertThrows(IllegalArgumentException.class,
                () -> new RedisSnapshotSampler.Settings(null, null, null, Duration.ZERO, null));
        assertThrows(IllegalArgumentException.class,
                () -> new RedisSnapshotSampler.Settings(null, null, null, null, Duration.ofSeconds(1)));
    }

    private static RedisSnapshotSampler sampler(String namespace) {
        return new RedisSnapshotSampler(new RedisSnapshotSampler.Settings(null, null, namespace, null, null),
                Duration.ofHours(1));
    }

    private static SnapshotSampler.Key key(BankOperation operation) {
        return new SnapshotSampler.Key("bank", "v1", "a".repeat(64), operation);
    }
}
