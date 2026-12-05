package local.bankscriptrepair.ngwi.supervision;

import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.producer.Callback;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents.Stored;

import static local.bankscriptrepair.ngwi.supervision.SnapshotKafkaDeliveryTest.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "ngwi.kafka.it.bootstrap", matches = ".+")
@EnabledIfSystemProperty(named = "ngwi.redis.it.port", matches = "[0-9]+")
@Timeout(30)
class SnapshotKafkaDeliveryIT {
    private static final Duration COOLDOWN = Duration.ofSeconds(30);
    private SnapshotKafkaDelivery.Settings settings;
    private RedisClient redis;
    private StatefulRedisConnection<String, String> connection;
    private RedisSnapshotSampler.Settings redisSettings;
    private RedisSnapshotSampler producerSampler;
    private RedisSnapshotSampler consumerSampler;
    private KafkaProducer<String, byte[]> kafka;
    private Admin admin;

    @BeforeEach void setup() throws Exception {
        settings = settings(System.getProperty("ngwi.kafka.it.bootstrap"));
        int port = Integer.getInteger("ngwi.redis.it.port");
        redis = RedisClient.create(RedisURI.Builder.redis("127.0.0.1", port).withTimeout(Duration.ofSeconds(2)).build());
        connection = redis.connect();
        redisSettings = new RedisSnapshotSampler.Settings("127.0.0.1", port, settings.receiptGroup(),
                Duration.ofMillis(100), Duration.ofMillis(150));
        producerSampler = new RedisSnapshotSampler(redisSettings, COOLDOWN, true);
        consumerSampler = new RedisSnapshotSampler(redisSettings, COOLDOWN, true);
        kafka = new KafkaProducer<>(SnapshotKafkaDelivery.producerConfig(settings), new StringSerializer(), new ByteArraySerializer());
        admin = Admin.create(settings.clientConfig());
        kafka.partitionsFor(SnapshotKafkaEvents.STORED);
        kafka.partitionsFor(SnapshotKafkaEvents.OBSERVED);
    }

    @AfterEach void cleanup() {
        if (kafka != null) kafka.close(Duration.ofSeconds(1));
        if (admin != null) admin.close(Duration.ofSeconds(1));
        if (producerSampler != null) producerSampler.close();
        if (consumerSampler != null) consumerSampler.close();
        if (connection != null) connection.close();
        if (redis != null) redis.shutdown();
    }

    @Test void ambiguousProducerAckAndProducerDepartureStillAllowSharedConsumerToFinalizeOnce() throws Exception {
        var capture = capture(Outcome.SUCCESS);
        var receipt = SnapshotReceipts.expected(capture, 0);
        var key = SnapshotReceipts.samplingKey(receipt);
        var reservation = reserve(producerSampler, receipt, Duration.ofSeconds(20));
        var redisKey = producerSampler.redisKey(key);
        var receiptKey = producerSampler.receiptKey(key, receipt);
        assertEquals(io.lettuce.core.cluster.SlotHash.getSlot(redisKey), io.lettuce.core.cluster.SlotHash.getSlot(receiptKey));
        long originalExpiry = connection.sync().pexpiretime(redisKey);

        // The broker acknowledges the real send. Hide that acknowledgment from the dispatcher.
        var loseAck = new MockProducer<String, byte[]>() {
            @Override public Future<RecordMetadata> send(ProducerRecord<String, byte[]> record, Callback callback) {
                var result = new CompletableFuture<RecordMetadata>();
                kafka.send(record, (metadata, error) -> result.completeExceptionally(
                        error == null ? new TimeoutException("synthetic lost ack") : error));
                return result;
            }
        };
        long before = observedEnd();
        try (var takeover = new SnapshotKafkaDelivery(settings, consumerSampler)) {
            try (var producer = new SnapshotKafkaDelivery(settings, () -> loseAck, producerSampler)) {
                await(() -> members() == 2);
                assertEquals(key.operation(), producer.dispatch(List.of(capture),
                        Map.of(key.operation(), reservation)).iterator().next());
                await(() -> producer.unconfirmedSnapshots() == 1);
                assertEquals(originalExpiry, connection.sync().pexpiretime(receiptKey));
                assertEquals(before + 1, observedEnd());
            }
            producerSampler.close();
            producerSampler = null;
            await(() -> members() == 1);

            var wrong = new Stored(receipt.schemaVersion(), receipt.eventId(), receipt.run(), receipt.observationNo(),
                    receipt.observedAt(), receipt.operation(), receipt.pageRole(), receipt.outcome(),
                    receipt.structuralSha256(), "c".repeat(64), receipt.byteLength());
            awaitCommitted(sendReceipt(wrong));
            assertTrue(connection.sync().get(redisKey).startsWith("pending:"));
            awaitCommitted(sendReceipt(receipt));
            assertEquals("delivered", connection.sync().get(redisKey));
            assertNull(connection.sync().get(receiptKey));
            long expiry = connection.sync().pexpiretime(redisKey);
            awaitCommitted(sendReceipt(receipt));
            assertEquals(expiry, connection.sync().pexpiretime(redisKey));
        }
    }

    @Test void abruptProducerProcessDeathLeavesReceiptMappingForAnotherProcess() throws Exception {
        var receipt = SnapshotReceipts.expected(capture(Outcome.SUCCESS), 0);
        var key = SnapshotReceipts.samplingKey(receipt);
        long before = observedEnd();
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        var child = new ProcessBuilder(java, "-cp", classpath, CrashProducer.class.getName(), settings.bootstrapServers(),
                settings.receiptGroup(), redisSettings.port().toString(), receipt.run().runId().toString(), receipt.observedAt())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            await(() -> !child.isAlive() || observedEnd() > before);
            assertTrue(child.isAlive(), "producer process exited before its observation was published");
            assertTrue(connection.sync().pttl(producerSampler.receiptKey(key, receipt)) > 0);
        } finally {
            child.destroyForcibly();
            assertTrue(child.waitFor(5, TimeUnit.SECONDS));
        }
        try (var consumer = new SnapshotKafkaDelivery(settings, consumerSampler)) {
            awaitCommitted(sendReceipt(receipt));
            assertEquals("delivered", connection.sync().get(producerSampler.redisKey(key)));
        }
    }

    public static class CrashProducer {
        public static void main(String[] args) throws Exception {
            var settings = new SnapshotKafkaDelivery.Settings(args[0], args[1], 4, 1, Duration.ofSeconds(5), null);
            var redis = new RedisSnapshotSampler.Settings("127.0.0.1", Integer.parseInt(args[2]), args[1],
                    Duration.ofMillis(100), Duration.ofMillis(150));
            try (var sampler = new RedisSnapshotSampler(redis, COOLDOWN, true);
                 var delivery = new SnapshotKafkaDelivery(settings, null)) {
                var capture = capture(Outcome.SUCCESS, UUID.fromString(args[3]), Instant.parse(args[4]));
                var key = SnapshotReceipts.samplingKey(SnapshotReceipts.expected(capture, 0));
                SnapshotSampler.Reservation reservation;
                do {
                    reservation = sampler.reserve(key, new SnapshotSampler.Budget(Deadline.after(Duration.ofSeconds(20)),
                            Duration.ZERO, Duration.ZERO)).orElse(null);
                    if (reservation == null) Thread.sleep(25);
                } while (reservation == null);
                delivery.dispatch(List.of(capture), Map.of(key.operation(), reservation));
                new CountDownLatch(1).await();
            }
        }
    }

    @Test void staleReceiptCannotAffectExpiredLeaseOrReplacementToken() throws Exception {
        var first = SnapshotReceipts.expected(capture(Outcome.SUCCESS), 0);
        var key = SnapshotReceipts.samplingKey(first);
        var redisKey = producerSampler.redisKey(key);
        var firstBinding = producerSampler.receiptKey(key, first);
        reserve(producerSampler, first, Duration.ofSeconds(2)).bindReceipt(first);
        assertNotNull(connection.sync().get(firstBinding));
        await(() -> connection.sync().get(redisKey) == null && connection.sync().get(firstBinding) == null);

        var second = SnapshotReceipts.expected(capture(Outcome.SUCCESS), 0);
        reserve(producerSampler, second, Duration.ofSeconds(15)).bindReceipt(second);
        var secondBinding = producerSampler.receiptKey(key, second);
        assertNotNull(connection.sync().get(secondBinding));
        connection.sync().del(redisKey); // Lose the reservation while its original mapping survives.
        var third = SnapshotReceipts.expected(capture(Outcome.SUCCESS), 0);
        var replacement = reserve(producerSampler, third, Duration.ofSeconds(15));
        String replacementToken = connection.sync().get(redisKey);
        replacement.bindReceipt(third);
        try (var consumer = new SnapshotKafkaDelivery(settings, consumerSampler)) {
            awaitCommitted(sendReceipt(first));
            awaitCommitted(sendReceipt(second));
            assertEquals(replacementToken, connection.sync().get(redisKey));
            awaitCommitted(sendReceipt(third));
            assertEquals("delivered", connection.sync().get(redisKey));
        }
    }

    @Test void redisMemoryPressureKeepsFailureEvidenceDeliverableAndReceiptOffsetsRecover() throws Exception {
        var success = capture(Outcome.SUCCESS);
        var expected = SnapshotReceipts.expected(success, 0);
        var key = SnapshotReceipts.samplingKey(expected);
        var reservation = reserve(producerSampler, expected, Duration.ofSeconds(20));
        var maxmemory = connection.sync().configGet("maxmemory").get("maxmemory");
        assertEquals("noeviction", connection.sync().configGet("maxmemory-policy").get("maxmemory-policy"));
        try (var delivery = new SnapshotKafkaDelivery(settings, consumerSampler)) {
            long before = observedEnd();
            try {
                connection.sync().configSet("maxmemory", "1");
                delivery.dispatch(List.of(capture(Outcome.FAILURE), success), Map.of(key.operation(), reservation));
                await(() -> observedEnd() >= before + 2);
                assertNull(connection.sync().get(producerSampler.receiptKey(key, expected)));
            } finally {
                connection.sync().configSet("maxmemory", maxmemory);
            }

            var other = SnapshotReceipts.expected(capture(Outcome.SUCCESS), 0);
            connection.sync().del(producerSampler.redisKey(key));
            reserve(producerSampler, other, Duration.ofSeconds(20)).bindReceipt(other);
            var redisKey = producerSampler.redisKey(key);
            assertNotNull(connection.sync().get(producerSampler.receiptKey(key, other)));
            RecordMetadata metadata;
            try {
                connection.sync().configSet("maxmemory", "1");
                metadata = sendReceipt(other);
                Thread.sleep(1000);
                assertFalse(committed(metadata));
                assertTrue(connection.sync().get(redisKey).startsWith("pending:"));
            } finally {
                connection.sync().configSet("maxmemory", maxmemory);
            }
            awaitCommitted(metadata);
            assertEquals("delivered", connection.sync().get(redisKey));
        }
    }

    @Test void kafkaOutageReturnsFromIntakeImmediatelyAndLeavesBoundedUncertainLease() throws Exception {
        var success = capture(Outcome.SUCCESS);
        var expected = SnapshotReceipts.expected(success, 0);
        var key = SnapshotReceipts.samplingKey(expected);
        var reservation = reserve(producerSampler, expected, Duration.ofSeconds(12));
        var redisKey = producerSampler.redisKey(key);
        long originalExpiry = connection.sync().pexpiretime(redisKey);
        try (var absent = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress());
             var delivery = new SnapshotKafkaDelivery(settings("127.0.0.1:" + absent.getLocalPort()), null)) {
            long started = System.nanoTime();
            delivery.dispatch(List.of(success, capture(Outcome.FAILURE)), Map.of(key.operation(), reservation));
            assertTrue(System.nanoTime() - started < Duration.ofMillis(100).toNanos());
            await(() -> delivery.unconfirmedSnapshots() == 2);
            long mappingExpiry = connection.sync().pexpiretime(producerSampler.receiptKey(key, expected));
            assertTrue(mappingExpiry == -2 || mappingExpiry == originalExpiry);
            assertEquals(originalExpiry, connection.sync().pexpiretime(redisKey));
            assertTrue(connection.sync().get(redisKey).startsWith("pending:"));
        }
    }

    private SnapshotSampler.Reservation reserve(RedisSnapshotSampler sampler, Stored receipt, Duration lease) throws Exception {
        var key = SnapshotReceipts.samplingKey(receipt);
        var result = new java.util.concurrent.atomic.AtomicReference<SnapshotSampler.Reservation>();
        await(() -> {
            sampler.reserve(key, new SnapshotSampler.Budget(Deadline.after(lease), Duration.ZERO, Duration.ZERO))
                    .ifPresent(result::set);
            return result.get() != null;
        });
        return result.get();
    }

    private RecordMetadata sendReceipt(Stored receipt) throws Exception {
        return kafka.send(new ProducerRecord<>(SnapshotKafkaEvents.STORED, receipt.run().bankId(),
                SnapshotReceipts.JSON.writeValueAsBytes(receipt))).get(5, TimeUnit.SECONDS);
    }

    private void awaitCommitted(RecordMetadata metadata) throws InterruptedException {
        await(() -> committed(metadata));
    }

    private boolean committed(RecordMetadata metadata) {
        var partition = new org.apache.kafka.common.TopicPartition(metadata.topic(), metadata.partition());
        try {
            var offset = admin.listConsumerGroupOffsets(settings.receiptGroup())
                    .partitionsToOffsetAndMetadata().get(2, TimeUnit.SECONDS).get(partition);
            return offset != null && offset.offset() > metadata.offset();
        } catch (Exception error) {
            return false;
        }
    }

    private int members() {
        try {
            return admin.describeConsumerGroups(List.of(settings.receiptGroup()))
                    .describedGroups().get(settings.receiptGroup()).get(2, TimeUnit.SECONDS).members().size();
        } catch (Exception error) {
            return 0;
        }
    }

    private long observedEnd() {
        try {
            var partitions = kafka.partitionsFor(SnapshotKafkaEvents.OBSERVED);
            var offsets = new java.util.HashMap<org.apache.kafka.common.TopicPartition, org.apache.kafka.clients.admin.OffsetSpec>();
            for (var part : partitions) offsets.put(new org.apache.kafka.common.TopicPartition(part.topic(), part.partition()),
                    org.apache.kafka.clients.admin.OffsetSpec.latest());
            return admin.listOffsets(offsets).all().get(2, TimeUnit.SECONDS).values().stream()
                    .mapToLong(info -> info.offset()).sum();
        } catch (Exception error) {
            throw new AssertionError(error);
        }
    }
}
