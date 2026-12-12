package local.bankscriptrepair.ngwi.supervision;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisException;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import local.bankscriptrepair.bankscript.api.BankOperation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "ngwi.redis.it.port", matches = "[0-9]+")
@Timeout(15)
class RedisSnapshotSamplerIT {
    private static final Duration INTERVAL = Duration.ofSeconds(3);
    private static final Duration CLEANUP = Duration.ofSeconds(2);
    private static final SnapshotSampler.Key LOGIN =
            new SnapshotSampler.Key("bank", "v1", "a".repeat(64), BankOperation.LOGIN);
    private final List<String> keys = new ArrayList<>();
    private RedisClient admin;
    private StatefulRedisConnection<String, String> connection;
    private RedisSnapshotSampler first;
    private RedisSnapshotSampler second;
    private String namespace;

    @BeforeEach void connect() {
        int port = Integer.getInteger("ngwi.redis.it.port");
        admin = RedisClient.create(RedisURI.Builder.redis("127.0.0.1", port)
                .withTimeout(Duration.ofSeconds(2)).build());
        connection = admin.connect();
        namespace = "it-" + UUID.randomUUID();
        first = sampler(port, INTERVAL);
        second = sampler(port, INTERVAL);
        warm(first, BankOperation.GET_ACCOUNTS);
        warm(second, BankOperation.GET_TRANSACTIONS);
    }

    @AfterEach void cleanUp() {
        if (first != null) first.close();
        if (second != null) second.close();
        try {
            if (connection != null && !keys.isEmpty()) connection.sync().del(keys.toArray(String[]::new));
        } finally {
            if (connection != null) connection.close();
            if (admin != null) admin.shutdown();
        }
    }

    @Test void onlyOneOfTwoClientsAcquiresSameKeyAndReleaseAllowsNewOwner() throws Exception {
        String redisKey = track(LOGIN);
        try (var threads = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var a = threads.submit(() -> { start.await(); return first.reserve(LOGIN, budget()); });
            var b = threads.submit(() -> { start.await(); return second.reserve(LOGIN, budget()); });
            start.countDown();
            var winners = Stream.of(a.get(2, TimeUnit.SECONDS), b.get(2, TimeUnit.SECONDS))
                    .flatMap(Optional::stream).toList();
            assertEquals(1, winners.size());
            assertTrue(connection.sync().pttl(redisKey) > CLEANUP.toMillis(), "lease includes cleanup time");
            winners.getFirst().close();
            assertNull(connection.sync().get(redisKey));
            try (var next = second.reserve(LOGIN, budget()).orElseThrow()) {
                assertTrue(first.reserve(LOGIN, budget()).isEmpty());
            }
        }
    }

    @Test void boundedStartupWarmupMakesFirstRealEvidenceReservationsAvailable() {
        try (var cold = sampler(Integer.getInteger("ngwi.redis.it.port"), INTERVAL)) {
            assertTrue(cold.warmup());
            for (var operation : local.bankscriptrepair.ngwi.worker.protocol.SnapshotEvidence.OPERATIONS) {
                var key = new SnapshotSampler.Key("bank-" + UUID.randomUUID(), "v1", "b".repeat(64), operation);
                var reservation = cold.reserve(key, budget());
                assertTrue(reservation.isPresent(), "first post-startup reservation for " + operation);
                reservation.orElseThrow().close();
            }
        }
    }

    @Test void startsCooldownOnlyAtDeliveryAndDoesNotExtendItOnRepeat() {
        String redisKey = track(LOGIN);
        try (var reservation = first.reserve(LOGIN, budget()).orElseThrow()) {
            assertTrue(connection.sync().pttl(redisKey) > INTERVAL.toMillis());
            reservation.delivered();
            assertEquals("delivered", connection.sync().get(redisKey));
            long ttl = connection.sync().pttl(redisKey);
            assertTrue(ttl > 0 && ttl <= INTERVAL.toMillis());
            await(() -> connection.sync().pttl(redisKey) < ttl - 100);
            reservation.delivered();
            assertTrue(connection.sync().pttl(redisKey) < ttl - 100);
        }
        assertTrue(second.reserve(LOGIN, budget()).isEmpty());
        await(() -> connection.sync().get(redisKey) == null);
        try (var next = second.reserve(LOGIN, budget()).orElseThrow()) {
            assertNotNull(connection.sync().get(redisKey));
        }
    }

    @Test void storageAcknowledgmentUsesAnIndependentBudgetWithoutRenewingTheLease() {
        String redisKey = track(LOGIN);
        var run = Deadline.after(Duration.ofMillis(300));
        var budget = new SnapshotSampler.Budget(run, CLEANUP, Duration.ZERO);
        try (var reservation = first.reserve(LOGIN, budget).orElseThrow()) {
            await(run::expired);
            assertTrue(connection.sync().get(redisKey).startsWith("pending:"));
            reservation.deliveredAfterStorage();
            assertEquals("delivered", connection.sync().get(redisKey));
        }
        connection.sync().del(redisKey);

        var shortBudget = new SnapshotSampler.Budget(Deadline.after(Duration.ofMillis(300)), Duration.ZERO, Duration.ZERO);
        var expired = first.reserve(LOGIN, shortBudget).orElseThrow();
        await(() -> expired.expired() && connection.sync().get(redisKey) == null);
        try (var replacement = second.reserve(LOGIN, budget()).orElseThrow()) {
            String token = connection.sync().get(redisKey);
            expired.deliveredAfterStorage();
            assertEquals(token, connection.sync().get(redisKey));
        }
    }

    @Test void staleDeliveryAndReleaseCannotChangeReplacementReservations() {
        String redisKey = track(LOGIN);
        var expiredDelivery = first.reserve(LOGIN, budget()).orElseThrow();
        expire(redisKey);
        var expiredRelease = first.reserve(LOGIN, budget()).orElseThrow();
        expire(redisKey);
        try (var current = second.reserve(LOGIN, budget()).orElseThrow()) {
            String token = connection.sync().get(redisKey);
            expiredDelivery.delivered();
            assertEquals(token, connection.sync().get(redisKey));
            expiredRelease.close();
            assertEquals(token, connection.sync().get(redisKey));
            current.delivered();
            assertEquals("delivered", connection.sync().get(redisKey));
        }
    }

    @Test void abandonedLeaseExpiresAfterExecutionAndCleanupBudget() {
        String redisKey = track(LOGIN);
        var shortBudget = new SnapshotSampler.Budget(Deadline.after(Duration.ofMillis(300)),
                Duration.ofMillis(400), Duration.ZERO);
        assertTrue(first.reserve(LOGIN, shortBudget).isPresent());
        long ttl = connection.sync().pttl(redisKey);
        assertTrue(ttl > 400 && ttl <= 700, () -> "unexpected lease in milliseconds: " + ttl);
        await(() -> connection.sync().get(redisKey) == null);
        try (var replacement = second.reserve(LOGIN, budget()).orElseThrow()) {
            assertNotNull(connection.sync().get(redisKey));
        }
    }

    @Test void eachIdentityFieldChangesTheSamplingKey() {
        var variants = List.of(new SnapshotSampler.Key("other", "v1", LOGIN.artifactDigest(), LOGIN.operation()),
                new SnapshotSampler.Key(LOGIN.bankId(), "v2", LOGIN.artifactDigest(), LOGIN.operation()),
                new SnapshotSampler.Key(LOGIN.bankId(), "v1", "b".repeat(64), LOGIN.operation()),
                new SnapshotSampler.Key(LOGIN.bankId(), "v1", LOGIN.artifactDigest(), BankOperation.GET_ACCOUNTS));
        track(LOGIN);
        try (var original = first.reserve(LOGIN, budget()).orElseThrow()) {
            for (var variant : variants) {
                assertNotEquals(first.redisKey(LOGIN), track(variant));
                try (var other = second.reserve(variant, budget()).orElseThrow()) {
                    assertTrue(first.reserve(variant, budget()).isEmpty());
                }
            }
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "ngwi.redis.it.compose-project", matches = "ngwi-redis-it-[a-z0-9-]+")
    @Timeout(30)
    void persistentAofSurvivesContainerRecreation() throws Exception {
        var commands = connection.sync();
        assertEquals("yes", commands.configGet("appendonly").get("appendonly"));
        assertEquals("everysec", commands.configGet("appendfsync").get("appendfsync"));
        String project = System.getProperty("ngwi.redis.it.compose-project");
        int port = Integer.getInteger("ngwi.redis.it.port");
        String redisRun = serverRunId();
        String deliveredKey = track(LOGIN);
        var pendingKey = new SnapshotSampler.Key(LOGIN.bankId(), LOGIN.scriptVersion(), LOGIN.artifactDigest(),
                BankOperation.GET_ACCOUNTS);
        String leasedKey = track(pendingKey);
        try (var writer = sampler(port, Duration.ofMinutes(2))) {
            warm(writer, BankOperation.GET_TRANSACTIONS);
            var budget = new SnapshotSampler.Budget(Deadline.after(Duration.ofMinutes(1)), CLEANUP, Duration.ZERO);
            assertTrue(writer.reserve(pendingKey, budget).isPresent());
            String owner = commands.get(leasedKey);
            assertNotNull(owner);
            try (var reservation = writer.reserve(LOGIN, budget).orElseThrow()) {
                reservation.delivered();
            }
            assertEquals("delivered", commands.get(deliveredKey));
            long priorTtl = commands.pttl(deliveredKey);
            long priorLease = commands.pttl(leasedKey);

            recreateRedis(project, port);

            await(() -> {
                try {
                    return !redisRun.equals(serverRunId());
                } catch (RedisException unavailable) {
                    return false;
                }
            });
            assertEquals(owner, commands.get(leasedKey));
            assertEquals("delivered", commands.get(deliveredKey));
            long remaining = commands.pttl(deliveredKey);
            assertTrue(remaining > 0 && remaining < priorTtl);
            long remainingLease = commands.pttl(leasedKey);
            assertTrue(remainingLease > 0 && remainingLease < priorLease);
            warm(second, BankOperation.GET_TRANSACTIONS);
            assertTrue(second.reserve(pendingKey, budget()).isEmpty());
            assertTrue(second.reserve(LOGIN, budget()).isEmpty());
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "ngwi.redis.it.compose-project", matches = "ngwi-redis-it-[a-z0-9-]+")
    void noevictionRejectsNewReservationsAndKeepsExistingOwnerUnderMemoryPressure() throws Exception {
        assertComposePort(System.getProperty("ngwi.redis.it.compose-project"), Integer.getInteger("ngwi.redis.it.port"));
        var commands = connection.sync();
        assertEquals("noeviction", commands.configGet("maxmemory-policy").get("maxmemory-policy"));
        String maxmemory = commands.configGet("maxmemory").get("maxmemory");
        assertEquals(Long.toString(64L << 20), maxmemory);
        String redisKey = track(LOGIN);
        var budget = new SnapshotSampler.Budget(Deadline.after(Duration.ofSeconds(25)), CLEANUP, Duration.ZERO);
        try (var reservation = first.reserve(LOGIN, budget).orElseThrow()) {
            String owner = commands.get(redisKey);
            String filler = "x".repeat(1 << 20);
            for (int i = 0; i < 4; i++) {
                String key = namespace + ":fill:" + i;
                keys.add(key);
                assertEquals("OK", commands.set(key, filler));
            }
            var other = new SnapshotSampler.Key("other", LOGIN.scriptVersion(), LOGIN.artifactDigest(), LOGIN.operation());
            String otherKey = track(other);
            // Keep allocated values above the ceiling even after the input buffer is reclaimed.
            assertEquals("OK", commands.configSet("maxmemory", "2mb"));
            try {
                assertTrue(second.reserve(other, budget()).isEmpty());
                assertNull(commands.get(otherKey));
                assertEquals(owner, commands.get(redisKey));
                assertEquals(1L << 20, commands.strlen(namespace + ":fill:0"));
                reservation.close();
                assertNull(commands.get(redisKey));
            } finally {
                assertEquals("OK", commands.configSet("maxmemory", maxmemory));
            }
            assertTrue(commands.del(keys.toArray(String[]::new)) > 0);
            try (var recovered = second.reserve(other, budget()).orElseThrow()) {
                assertNotNull(commands.get(otherKey));
            }
        }
    }

    @Test void lostRepliesDoNotRetryReserveDeliveryOrRelease() throws Exception {
        int port = Integer.getInteger("ngwi.redis.it.port");
        try (var proxy = new RedisReplyDropper(port); var proxied = sampler(proxy.port(), INTERVAL)) {
            warm(proxied, BankOperation.GET_ACCOUNTS);
            var commands = connection.sync();
            String key = track(LOGIN);
            long sets = calls("set");
            var lostReserve = proxy.dropNextReply();
            assertTrue(proxied.reserve(LOGIN, budget()).isEmpty());
            assertTrue(lostReserve.await(1, TimeUnit.SECONDS));
            String pending = commands.get(key);
            assertNotNull(pending);
            assertTrue(pending.startsWith("pending:"));
            assertTrue(commands.pttl(key) > 0);
            assertTrue(second.reserve(LOGIN, budget()).isEmpty());
            try (var ignored = reserveAfterReconnect(proxied, "after-reserve")) {
                // Include the contended SET and the successful reconnect probe.
                assertEquals(sets + 3, calls("set"));
            }
            commands.del(key);

            try (var reservation = proxied.reserve(LOGIN, budget()).orElseThrow()) {
                long evals = calls("eval");
                var lostDelivery = proxy.dropNextReply();
                reservation.delivered();
                assertTrue(lostDelivery.await(1, TimeUnit.SECONDS));
                assertEquals("delivered", commands.get(key));
                long cooldown = commands.pttl(key);
                assertTrue(cooldown > 0 && cooldown <= INTERVAL.toMillis());
                try (var ignored = reserveAfterReconnect(proxied, "after-delivery")) {
                    reservation.delivered();
                    reservation.close();
                    assertEquals(evals + 1, calls("eval"));
                    assertTrue(commands.pttl(key) <= cooldown);
                }
            }
            commands.del(key);

            try (var reservation = proxied.reserve(LOGIN, budget()).orElseThrow()) {
                long evals = calls("eval");
                var lostRelease = proxy.dropNextReply();
                reservation.close();
                assertTrue(lostRelease.await(1, TimeUnit.SECONDS));
                assertNull(commands.get(key));
                try (var replacement = second.reserve(LOGIN, budget()).orElseThrow();
                     var ignored = reserveAfterReconnect(proxied, "after-release")) {
                    String owner = commands.get(key);
                    reservation.close();
                    assertNotNull(owner);
                    assertEquals(owner, commands.get(key));
                    assertEquals(evals + 1, calls("eval"));
                }
            }
        }
    }

    private SnapshotSampler.Reservation reserveAfterReconnect(RedisSnapshotSampler sampler, String bank) {
        var probe = new SnapshotSampler.Key(bank, LOGIN.scriptVersion(), LOGIN.artifactDigest(), LOGIN.operation());
        track(probe);
        var reservation = new AtomicReference<SnapshotSampler.Reservation>();
        await(() -> sampler.reserve(probe, budget()).map(acquired -> {
            reservation.set(acquired);
            return true;
        }).orElse(false));
        return reservation.get();
    }

    private long calls(String command) {
        String marker = "cmdstat_" + command + ":calls=";
        return connection.sync().info("commandstats").lines().filter(line -> line.startsWith(marker))
                .mapToLong(line -> Long.parseLong(line.substring(marker.length(), line.indexOf(','))))
                .findFirst().orElse(0);
    }

    private RedisSnapshotSampler sampler(int port, Duration interval) {
        return new RedisSnapshotSampler(new RedisSnapshotSampler.Settings(null, port, namespace,
                Duration.ofMillis(200), Duration.ofMillis(150)), interval);
    }

    private String serverRunId() {
        return connection.sync().info("server").lines().filter(line -> line.startsWith("run_id:"))
                .findFirst().orElseThrow();
    }

    private static void recreateRedis(String project, int port) throws Exception {
        assertComposePort(project, port);
        compose(project, "up", "-d", "--force-recreate", "--wait", "--wait-timeout", "10", "redis");
    }

    private static void assertComposePort(String project, int port) throws Exception {
        assertEquals("127.0.0.1:" + port, compose(project, "port", "redis", "6379"));
    }

    private static String compose(String project, String... args) throws Exception {
        var command = new ArrayList<>(List.of("docker", "compose", "-f", "../infrastructure/compose.yaml", "-p", project));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try {
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "Redis Compose command timed out");
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            assertEquals(0, process.exitValue(), output);
            return output;
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private void warm(RedisSnapshotSampler sampler, BankOperation operation) {
        var key = new SnapshotSampler.Key("warmup", "v1", LOGIN.artifactDigest(), operation);
        String redisKey = track(key);
        await(() -> {
            // A cold connection may time out after Redis has accepted the reservation.
            connection.sync().del(redisKey);
            var reservation = sampler.reserve(key, budget());
            reservation.ifPresent(SnapshotSampler.Reservation::close);
            return reservation.isPresent();
        });
    }

    private String track(SnapshotSampler.Key key) {
        String redisKey = first.redisKey(key);
        keys.add(redisKey);
        return redisKey;
    }

    private void expire(String redisKey) {
        assertTrue(connection.sync().pexpire(redisKey, 15));
        await(() -> connection.sync().get(redisKey) == null);
    }

    private static SnapshotSampler.Budget budget() {
        return new SnapshotSampler.Budget(Deadline.after(Duration.ofSeconds(10)), CLEANUP, Duration.ZERO);
    }

    private static void await(BooleanSupplier ready) {
        var deadline = Deadline.after(Duration.ofSeconds(5));
        while (!ready.getAsBoolean()) {
            assertFalse(deadline.expired(), "Redis condition did not become true");
            try {
                Thread.sleep(10);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                fail("Interrupted awaiting Redis state");
            }
        }
    }
}
