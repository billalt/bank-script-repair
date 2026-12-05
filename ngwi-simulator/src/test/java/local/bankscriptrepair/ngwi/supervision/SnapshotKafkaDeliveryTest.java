package local.bankscriptrepair.ngwi.supervision;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.hintsdk.HtmlSnapshot;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector.Capture;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents;

import static org.junit.jupiter.api.Assertions.*;

class SnapshotKafkaDeliveryTest {
    @Test void reservesFailureCapacityEvictsOldestSuccessAndKeepsOriginalObservationNumbers() throws Exception {
        var producer = new MockProducer<>(false, null, new StringSerializer(), new ByteArraySerializer());
        try (var delivery = new SnapshotKafkaDelivery(settings(null), () -> producer, null)) {
            var success = capture(Outcome.SUCCESS);
            var failure = capture(Outcome.FAILURE);
            delivery.dispatch(List.of(success), Map.of());
            await(() -> producer.history().size() == 1);
            delivery.dispatch(List.of(success, success, success, success), Map.of());
            delivery.dispatch(List.of(failure, failure), Map.of());
            assertEquals(2, delivery.droppedSnapshots());
            assertEquals(1, producer.history().size(), "only the first send can be in flight");

            producer.completeNext();
            await(() -> producer.history().size() == 2);
            assertEquals(Outcome.FAILURE, observation(producer.history().get(1).value()).observation().outcome());
            producer.completeNext();
            await(() -> producer.history().size() == 3);
            var next = observation(producer.history().get(2).value());
            assertEquals(1, next.observation().observationNo());
            assertEquals(SnapshotKafkaEvents.id("observed", failure.snapshot().run().runId(), 1), next.eventId());
            producer.completeNext();
            await(() -> producer.history().size() == 4);
            assertEquals(1, observation(producer.history().get(3).value()).observation().observationNo(),
                    "the oldest queued success was evicted");
        }
    }

    @Test void producerInitializationDoesNotBlockDeliveryStartOrIntake() throws Exception {
        var started = new java.util.concurrent.CountDownLatch(1);
        var unblock = new java.util.concurrent.CountDownLatch(1);
        var producer = new MockProducer<String, byte[]>(true, null, new StringSerializer(), new ByteArraySerializer());
        try (var delivery = new SnapshotKafkaDelivery(settings(null), () -> {
            started.countDown();
            try {
                if (!unblock.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("Initialization blocked");
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(error);
            }
            return producer;
        }, null)) {
            assertEquals(1, started.getCount());
            delivery.dispatch(List.of(capture(Outcome.FAILURE)), Map.of());
            assertTrue(started.await(2, java.util.concurrent.TimeUnit.SECONDS));
            delivery.dispatch(List.of(capture(Outcome.FAILURE)), Map.of());
            assertTrue(producer.history().isEmpty());
            unblock.countDown();
            await(() -> producer.history().size() == 2);
        } finally {
            unblock.countDown();
        }
    }

    @Test void rejectsMiskeyedAndMalformedReceipts() {
        var expected = SnapshotReceipts.expected(capture(Outcome.SUCCESS), 0);
        var bytes = SnapshotReceipts.JSON.writeValueAsBytes(expected);
        assertEquals(expected, SnapshotReceipts.decode("bank", bytes));
        assertNull(SnapshotReceipts.decode("other", bytes));
        assertNull(SnapshotReceipts.decode("bank", new byte[SnapshotReceipts.MAX_BYTES + 1]));
        assertNull(SnapshotReceipts.decode("bank", new byte[] {(byte) 0xc3, 0x28}));
        assertNull(SnapshotReceipts.decode("bank", SnapshotReceipts.JSON.writeValueAsBytes(
                SnapshotReceipts.expected(capture(Outcome.FAILURE), 0))));
    }

    static SnapshotKafkaDelivery.Settings settings(String bootstrap) {
        return new SnapshotKafkaDelivery.Settings(bootstrap, "receipt-it-" + UUID.randomUUID(), 4, 1,
                Duration.ofSeconds(2), null);
    }

    static Capture capture(Outcome outcome) {
        return capture(outcome, UUID.randomUUID(), Instant.now());
    }

    static Capture capture(Outcome outcome, UUID runId, Instant time) {
        return new Capture(new HtmlSnapshot(new HtmlSnapshot.RunIdentity(runId, "bank", "v1", "r1",
                "a".repeat(64)), time, BankOperation.LOGIN, PageRole.LOGIN_FORM, outcome,
                "<body></body>", "475f15f160c2e07868d5c8ac3bacc1a4271d7a16ad8522d2259c3cf5e954d1b0"), "0\tbody\t\t\t");
    }

    static SnapshotKafkaEvents.Observed observation(byte[] value) {
        return SnapshotReceipts.JSON.readValue(value, SnapshotKafkaEvents.Observed.class);
    }

    static void await(BooleanSupplier condition) throws InterruptedException {
        long limit = System.nanoTime() + Duration.ofSeconds(12).toNanos();
        while (System.nanoTime() < limit) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(25);
        }
        fail("Kafka/Redis test condition was not reached");
    }
}
