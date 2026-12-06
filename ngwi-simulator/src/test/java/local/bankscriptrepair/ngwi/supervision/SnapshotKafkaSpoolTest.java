package local.bankscriptrepair.ngwi.supervision;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;

import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents.Observed;
import local.bankscriptrepair.hintsdk.SnapshotSubmission;

import static local.bankscriptrepair.ngwi.supervision.SnapshotKafkaDeliveryTest.*;
import static org.junit.jupiter.api.Assertions.*;

class SnapshotKafkaSpoolTest {
    @TempDir Path directory;
    private final LongAdder dropped = new LongAdder();

    @Test void classifiedFailureRetainsItsTopicAndBytesAcrossRestart() throws Exception {
        var legacy = event(Outcome.FAILURE, 0);
        var context = new local.bankscriptrepair.hintsdk.FailureContext(legacy.observation().operation(),
                local.bankscriptrepair.bankscript.api.FailureReason.SELECTOR_MISMATCH, "login.require-form",
                local.bankscriptrepair.hintsdk.FailureContext.Category.LAYOUT_CANDIDATE);
        var event = new SnapshotKafkaEvents.ClassifiedObservation(2, legacy, context);
        byte[] payload = SnapshotReceipts.JSON.writeValueAsBytes(event);
        try (var spool = spool(4096, 4, Duration.ofHours(1))) {
            assertTrue(spool.append(event, payload));
        }
        try (var restarted = spool(4096, 4, Duration.ofHours(1))) {
            var replay = restarted.take();
            assertNotNull(replay);
            assertEquals(SnapshotKafkaEvents.OBSERVED_V2, replay.topic());
            assertArrayEquals(payload, replay.payload());
            restarted.complete(replay, true);
        }
    }

    @Test void reservesEntriesAndEvictsOldestEligibleSuccessAheadOfFailures() throws Exception {
        try (var spool = spool(4096, 4, Duration.ofHours(1))) {
            var inFlight = append(spool, Outcome.SUCCESS, 0);
            var protectedReplay = spool.take();
            assertEquals(inFlight.eventId(), observation(protectedReplay.payload()).eventId());
            var evicted = append(spool, Outcome.SUCCESS, 1);
            var retained = append(spool, Outcome.SUCCESS, 2);
            var overflow = event(Outcome.SUCCESS, 3);
            assertFalse(spool.append(overflow, encode(overflow)));

            var firstFailure = append(spool, Outcome.FAILURE, 4);
            var secondFailure = append(spool, Outcome.FAILURE, 5);
            assertEquals(2, dropped.sum());
            assertFalse(Files.exists(file(evicted)));
            assertTrue(Files.exists(file(inFlight)));

            var replayed = drain(spool);
            assertEquals(Set.of(firstFailure.eventId(), secondFailure.eventId()), Set.copyOf(replayed.subList(0, 2)));
            assertEquals(retained.eventId(), replayed.getLast());
            spool.complete(protectedReplay, true);
        }
    }

    @Test void reservesBytesAndDoesNotEvictIfFailureStillCannotFit() throws Exception {
        var first = event(Outcome.SUCCESS, 0);
        var second = event(Outcome.SUCCESS, 1);
        var failure = event(Outcome.FAILURE, 2);
        int size = encode(first).length;
        int limit = Math.max(size * 4 / 3 + 8, encode(failure).length);
        try (var spool = spool(limit, 16, Duration.ofHours(1))) {
            assertTrue(spool.append(first, encode(first)));
            assertFalse(spool.append(second, encode(second)));
            var inFlight = spool.take();
            assertFalse(spool.append(failure, encode(failure)));
            assertEquals(2, dropped.sum());
            assertTrue(Files.exists(file(first)));
            spool.complete(inFlight, true);
            assertTrue(spool.append(failure, encode(failure)));
        }
    }

    @Test void restartExpiresOldFilesAndRevalidatesMalformedPayloadBeforeReplay() throws Exception {
        Observed expired;
        Observed damaged;
        Observed retained;
        try (var spool = spool(4096, 4, Duration.ofHours(1))) {
            expired = append(spool, Outcome.FAILURE, 0);
            damaged = append(spool, Outcome.FAILURE, 1);
            retained = append(spool, Outcome.SUCCESS, 2);
        }
        Files.setLastModifiedTime(file(expired), java.nio.file.attribute.FileTime.from(Instant.now().minusSeconds(7200)));
        Files.writeString(file(damaged), "{}");
        try (var spool = spool(4096, 4, Duration.ofHours(1))) {
            assertEquals(List.of(retained.eventId()), drain(spool));
            assertEquals(2, dropped.sum());
            assertFalse(spool.hasPending());
        }
    }

    @Test void refusesToConsumeFilesOwnedByTheHttpTransport() throws Exception {
        Path path = directory.resolve("spool");
        String id = java.util.UUID.randomUUID() + "-0";
        try (var httpSpool = new SnapshotSpool(path)) {
            httpSpool.publish(id, "{}".getBytes(StandardCharsets.UTF_8));
        }
        try (var kafkaSpool = spool(4096, 4, Duration.ofHours(1))) {
            assertNull(kafkaSpool.take());
            assertFalse(kafkaSpool.hasPending());
            assertTrue(Files.exists(path.resolve(id + ".json")));
        }
    }

    @Test void rejectedProducerFallsBackAndRestartReplaysIdenticalBytesUntilBrokerAcknowledges() throws Exception {
        var initial = settings(null);
        var config = new SnapshotKafkaDelivery.Settings(initial.bootstrapServers(), initial.receiptGroup(), 4, 1,
                initial.deliveryTimeout(), null,
                new SnapshotKafkaDelivery.SpoolSettings(directory.resolve("spool"), 4096L, 4, null));
        var failure = capture(Outcome.FAILURE);
        var id = failure.snapshot().run().runId();
        var unavailable = new MockProducer<String, byte[]>(true, null, new StringSerializer(), new ByteArraySerializer());
        unavailable.sendException = new org.apache.kafka.common.errors.TimeoutException("synthetic outage");
        Path file = directory.resolve("spool").resolve("kafka-" + id + "-0.json");
        byte[] saved;
        try (var delivery = new SnapshotKafkaDelivery(config, () -> unavailable, null)) {
            delivery.dispatch(List.of(failure), Map.of());
            await(() -> Files.exists(file));
            saved = Files.readAllBytes(file);
        }
        assertEquals(SnapshotKafkaEvents.id("observed", id, 0), observation(saved).eventId());
        assertFalse(new String(saved, StandardCharsets.UTF_8).contains("token"));

        var resumed = new MockProducer<String, byte[]>(false, null, new StringSerializer(), new ByteArraySerializer());
        try (var delivery = new SnapshotKafkaDelivery(config, () -> resumed, null)) {
            await(() -> resumed.history().size() == 1);
            assertArrayEquals(saved, resumed.history().getFirst().value());
            assertTrue(Files.exists(file));
            resumed.completeNext();
            await(() -> !Files.exists(file));
        }
    }

    private SnapshotKafkaSpool spool(long maxBytes, int maxFiles, Duration retention) {
        return new SnapshotKafkaSpool(new SnapshotKafkaDelivery.SpoolSettings(directory.resolve("spool"),
                maxBytes, maxFiles, retention), Set.of(), dropped::add);
    }

    private static Observed append(SnapshotKafkaSpool spool, Outcome outcome, int number) {
        var event = event(outcome, number);
        assertTrue(spool.append(event, encode(event)));
        return event;
    }

    private static Observed event(Outcome outcome, int number) {
        var submission = SnapshotSubmission.from(capture(outcome), number);
        return new Observed(1, SnapshotKafkaEvents.id("observed", submission.run().runId(), number), submission);
    }

    private static byte[] encode(Observed event) {
        return SnapshotReceipts.JSON.writeValueAsBytes(event);
    }

    private Path file(Observed observation) {
        return directory.resolve("spool").resolve("kafka-" + observation.observation().run().runId()
                + "-" + observation.observation().observationNo() + ".json");
    }

    private static List<String> drain(SnapshotKafkaSpool spool) {
        var events = new ArrayList<String>();
        SnapshotKafkaSpool.Replay replay;
        while ((replay = spool.take()) != null) {
            events.add(observation(replay.payload()).eventId());
            spool.complete(replay, true);
        }
        return events;
    }
}
