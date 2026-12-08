package local.bankscriptrepair.snapshot;

import local.bankscriptrepair.hintsdk.DomNormalization;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents;
import local.bankscriptrepair.hintsdk.RunEvidence;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.EvidenceKind;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.FrameRole;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.RecordsToDelete;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.listener.KafkaMessageListenerContainer;
import software.amazon.awssdk.services.s3.S3Client;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.hintsdk.HtmlSnapshot.RunIdentity;
import local.bankscriptrepair.hintsdk.SnapshotSubmission;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "SNAPSHOT_KAFKA_IT", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(80)
class SnapshotKafkaIT {
    private static final String BANK = "bank-kafka-it";
    private final String observedTopic = "it.observed." + UUID.randomUUID();
    private final String dlqTopic = "it.dlq." + UUID.randomUUID();
    private final TopicPartition input = new TopicPartition(observedTopic, 0);
    private final List<UUID> runs = new ArrayList<>();
    private final List<String> buckets = new ArrayList<>();
    private final String bucket = "snapshot-kafka-it-" + UUID.randomUUID();
    private final String group = "snapshot-kafka-it-" + UUID.randomUUID();
    private String bootstrap;
    private ConfigurableApplicationContext app;
    private S3Client storage;
    private JdbcClient db;
    private KafkaProducer<String, byte[]> producer;
    private Admin admin;

    @BeforeAll void start() throws Exception {
        bootstrap = System.getenv("SNAPSHOT_KAFKA_BOOTSTRAP");
        assertNotNull(bootstrap);
        storage = SnapshotObjects.client(new SnapshotSettings.S3(URI.create(System.getenv("SNAPSHOT_S3_ENDPOINT")),
                bucket, System.getenv("SNAPSHOT_S3_ACCESS_KEY"), System.getenv("SNAPSHOT_S3_SECRET_KEY")));
        createBucket(bucket);
        admin = Admin.create(Map.of("bootstrap.servers", bootstrap, "default.api.timeout.ms", "3000", "request.timeout.ms", "2000"));
        admin.createTopics(List.of(new NewTopic(observedTopic, 3, (short) 1),
                new NewTopic(dlqTopic, 3, (short) 1))).all().get(8, TimeUnit.SECONDS);
        ensureTopic(RunEvidence.OBSERVED);
        ensureTopic(RunEvidence.STORED);
        ensureTopic(SnapshotKafkaEvents.STORED);
        ensureTopic(SnapshotKafkaEvents.FAILURE_STORED);
        ensureTopic(SnapshotKafkaEvents.FAILURE_STORED_V2);
        ensureTopic(SnapshotKafkaEvents.OBSERVED_V2);
        ensureTopic(SnapshotKafkaEvents.FAILURE_STORED_V3);
        producer = new KafkaProducer<>(Map.of("bootstrap.servers", bootstrap, "acks", "all"),
                new StringSerializer(), new ByteArraySerializer());
        startConsumer();
    }

    private void ensureTopic(String name) throws Exception {
        try {
            admin.createTopics(List.of(new NewTopic(name, 3, (short) 1))).all().get(8, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException error) {
            if (!(error.getCause() instanceof org.apache.kafka.common.errors.TopicExistsException)) throw error;
        }
    }

    private void createBucket(String name) {
        storage.createBucket(request -> request.bucket(name));
        buckets.add(name);
    }

    private void startConsumer() {
        startConsumer(bucket);
    }

    private void startConsumer(String storageBucket) {
        startConsumer(storageBucket, "");
    }

    private void startConsumer(String storageBucket, String trustedSelector) {
        startConsumer(storageBucket, trustedSelector, false);
    }

    private void startConsumer(String storageBucket, String trustedSelector, boolean normalized) {
        app = new SpringApplicationBuilder(SnapshotServiceApplication.class).run("--server.port=0",
                "--snapshot.s3.bucket=" + storageBucket, "--snapshot.kafka.enabled=true", "--snapshot.kafka.group-id=" + group,
                "--spring.kafka.bootstrap-servers=" + bootstrap,
                "--snapshot.kafka.observed-topic=" + observedTopic, "--snapshot.kafka.dlq-topic=" + dlqTopic,
                "--snapshot.kafka.run-evidence=true", "--snapshot.trusted-selectors=" + trustedSelector, "--snapshot.kafka.normalized-failures=" + normalized);
        db = app.getBean(JdbcClient.class);
    }

    @AfterAll void cleanUp() throws Exception {
        try {
            if (db != null && !runs.isEmpty()) {
                db.sql("DELETE FROM snapshot_outbox WHERE run_id IN (:runs)").param("runs", runs).update();
                db.sql("DELETE FROM snapshot_run_evidence WHERE run_id IN (:runs)").param("runs", runs).update();
                db.sql("DELETE FROM snapshot_observation WHERE run_id IN (:runs)").param("runs", runs).update();
            }
        } finally {
            if (app != null) app.close();
            if (producer != null) producer.close(Duration.ofSeconds(2));
            if (admin != null) {
                try (var client = admin) {
                    client.deleteTopics(List.of(observedTopic, dlqTopic)).all().get(8, TimeUnit.SECONDS);
                }
            }
            if (storage != null) {
                try (var client = storage) {
                    for (String name : buckets) {
                        for (var page : client.listObjectsV2Paginator(request -> request.bucket(name))) {
                            for (var object : page.contents()) {
                                client.deleteObject(request -> request.bucket(name).key(object.key()));
                            }
                        }
                        client.deleteBucket(request -> request.bucket(name));
                    }
                }
            }
        }
    }

    @Test void keepsOrderedManifestOnKafkaReplayAndRejectsConflictingContent() throws Exception {
        UUID run = run();
        var when = Instant.now();
        var identity = new RunIdentity(run, BANK, "v1", "r1", "a".repeat(64));
        var events = List.of(
                new RunEvidence.Event(0, when, BankOperation.LOGIN, PageRole.LOGIN_FORM, FrameRole.MAIN,
                        0, EvidenceKind.NAVIGATION_STARTED, null),
                new RunEvidence.Event(1, when.plusNanos(1), BankOperation.LOGIN, PageRole.LOGIN_FORM, FrameRole.MAIN,
                        1, EvidenceKind.DOCUMENT_CHANGED, null));
        var reference = new RunEvidence.Observation(0, when, BankOperation.LOGIN, PageRole.LOGIN_FORM,
                Outcome.SUCCESS, "b".repeat(64));
        var manifest = new RunEvidence(1, 1, identity, RunEvidence.Terminal.SUCCESS,
                new RunEvidence.Trace(events, false, false, null, List.of()), List.of(reference));
        var conflict = new RunEvidence(1, 1, identity, RunEvidence.Terminal.SUCCESS,
                new RunEvidence.Trace(events, true, false, null, List.of()), List.of());
        var source = new TopicPartition(RunEvidence.OBSERVED, 0);
        sendManifest(source, manifest);
        sendManifest(source, manifest);
        long offset = sendManifest(source, conflict);
        assertEquals("OBSERVATION_ID_CONFLICT", decodeRejection(rejectedRecord(source, offset)).reason());
        await(() -> outboxSent(run));
        assertEquals(1, count("snapshot_run_evidence", run));
        assertEquals(1, count("snapshot_outbox", run));
        assertEquals(0, count("snapshot_observation", run));
        assertEquals(RunEvidence.STORED, outboxTopic(run));
        var view = app.getBean(RunEvidenceStore.class).read(run);
        assertEquals(manifest, view.manifest());
        assertEquals(events, view.timeline().stream().map(RunEvidenceStore.Step::event).toList());
        assertEquals(RunEvidenceStore.Availability.UNAVAILABLE, view.references().getFirst().availability());
    }

    @Test void reportsAmbiguousMarkersAndRechecksLateSnapshotMetadata() throws Exception {
        UUID run = run();
        var when = Instant.now();
        var identity = new RunIdentity(run, BANK, "v1", "r1", "a".repeat(64));
        var payload = event(run, when, Outcome.SUCCESS);
        var ref = new RunEvidence.Observation(0, when, BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.SUCCESS,
                SnapshotIngestion.decode(payload, SnapshotKafkaEvents.Observed.class).observation().structuralSha256());
        var capture = new RunEvidence.Event(0, when, BankOperation.LOGIN, PageRole.LOGIN_FORM, FrameRole.MAIN,
                1, EvidenceKind.CAPTURED, null);
        var duplicate = new RunEvidence.Event(1, when, BankOperation.LOGIN, PageRole.LOGIN_FORM, FrameRole.MAIN,
                2, EvidenceKind.CAPTURED, null);
        var trace = new RunEvidence.Trace(List.of(capture, duplicate), false, false, null, List.of());
        assertTrue(trace.hasUnlinkedCaptures(List.of(ref, new RunEvidence.Observation(1, when.plusNanos(1),
                ref.operation(), ref.pageRole(), ref.outcome(), ref.structuralSha256()))));
        sendManifest(new TopicPartition(RunEvidence.OBSERVED, 0), new RunEvidence(1, 1, identity,
                RunEvidence.Terminal.SUCCESS, trace.withoutSnapshots(), List.of(ref)));
        await(() -> outboxSent(run));
        var store = app.getBean(RunEvidenceStore.class);
        var before = store.read(run);
        assertTrue(before.timeline().stream().allMatch(step -> step.link() == RunEvidenceStore.Link.UNLINKED
                && step.observationNo() == null));
        assertEquals(RunEvidenceStore.Availability.UNAVAILABLE, before.references().getFirst().availability());

        long offset = send(BANK, payload);
        await(() -> committed() > offset);
        var after = store.read(run);
        assertEquals(before.timeline(), after.timeline());
        assertEquals(RunEvidenceStore.Availability.METADATA_MATCHED, after.references().getFirst().availability());
        assertEquals(SnapshotObjects.sha256(html(run).getBytes(StandardCharsets.UTF_8)),
                after.references().getFirst().contentSha256());
    }

    private long sendManifest(TopicPartition source, RunEvidence manifest) throws Exception {
        return producer.send(new ProducerRecord<>(source.topic(), source.partition(), manifest.run().bankId(),
                SnapshotIngestion.JSON.writeValueAsBytes(manifest))).get(8, TimeUnit.SECONDS).offset();
    }

    @Test void duplicateAndConflictingRecordsProduceOneObservationAndOutboxEvent() throws Exception {
        var run = run();
        var time = Instant.now();
        var payload = event(run, time, Outcome.SUCCESS);
        var stored = send(BANK, payload);
        send(BANK, payload);
        var conflict = send(BANK, event(run, time.plusNanos(1), Outcome.SUCCESS));
        await(() -> committed() > conflict);
        assertEquals(1, count("snapshot_observation", run));
        assertEquals(1, count("snapshot_outbox", run));
        assertEquals(SnapshotKafkaEvents.STORED, outboxTopic(run));
        assertEquals(time.getNano(), db.sql("SELECT observed_nano FROM snapshot_observation WHERE run_id = :run")
                .param("run", run).query(Integer.class).single());
        assertTrue(committed() > stored);
        assertEquals("OBSERVATION_ID_CONFLICT", rejected(conflict).reason());
    }

    @Test void skipsAbortedKafkaTransactionAndStoresFollowingCommittedRecord() throws Exception {
        UUID aborted = run();
        UUID committed = run();
        long offset;
        try (var transactional = new KafkaProducer<>(Map.of("bootstrap.servers", bootstrap,
                "transactional.id", "snapshots-it-" + UUID.randomUUID(), "max.block.ms", 8000),
                new StringSerializer(), new ByteArraySerializer())) {
            transactional.initTransactions();
            transactional.beginTransaction();
            transactional.send(new ProducerRecord<>(observedTopic, 0, BANK, event(aborted, Instant.now(), Outcome.SUCCESS)))
                    .get(8, TimeUnit.SECONDS);
            transactional.abortTransaction();
            transactional.beginTransaction();
            offset = transactional.send(new ProducerRecord<>(observedTopic, 0, BANK,
                    event(committed, Instant.now(), Outcome.SUCCESS))).get(8, TimeUnit.SECONDS).offset();
            transactional.commitTransaction();
        }
        await(() -> committed() > offset && outboxSent(committed));
        assertEquals(0, count("snapshot_observation", aborted));
        assertEquals(0, count("snapshot_outbox", aborted));
        assertEquals(1, count("snapshot_observation", committed));
    }

    @Test void publishesMetadataOnlyFailureAndKeepsSentLedgerAcrossInputReplay() throws Exception {
        UUID run = run();
        var payload = event(run, Instant.now(), Outcome.FAILURE);
        var offset = send(BANK, payload);
        await(() -> committed() > offset && outboxSent(run));
        var stored = publishedFailure(run);
        assertEquals(SnapshotKafkaEvents.id("failure-stored", run, 0), stored.eventId());
        assertEquals(Outcome.FAILURE, stored.outcome());
        assertEquals(SnapshotObjects.sha256(html(run).getBytes(StandardCharsets.UTF_8)), stored.contentSha256());
        assertEquals(html(run).length(), stored.byteLength());

        var sentAt = sentAt(run);
        app.close();
        admin.alterConsumerGroupOffsets(group, Map.of(input, new OffsetAndMetadata(offset)))
                .all().get(8, TimeUnit.SECONDS);
        startConsumer();
        await(() -> committed() > offset);
        assertEquals(1, count("snapshot_outbox", run));
        assertEquals(sentAt, sentAt(run));
    }

    @Test void redriveReadsExactReferencePreservesIdentityAndRejectsExpiredOrInvalidInput() throws Exception {
        var run = run();
        String selector = "loginForm";
        byte[] payload = event(run, Instant.now(), Outcome.SUCCESS, selector);
        long sourceOffset = send(BANK, payload);
        await(() -> committed() > sourceOffset);
        assertEquals(0, count("snapshot_observation", run));
        var dlq = rejectedRecord(sourceOffset);
        assertEquals(SnapshotObjects.sha256(payload), decodeRejection(dlq).payloadSha256());
        app.close();
        startConsumer(bucket, selector);
        try (var reader = reader()) {
            assertEquals(SnapshotKafkaEvents.id("observed", run, 0),
                    SnapshotDlqRedrive.redrive(reader, producer, dlqTopic, observedTopic, dlq.partition(),
                            dlq.offset(), Set.of(selector)));
        }
        try (var reader = reader()) {
            var partitions = reader.partitionsFor(observedTopic).stream()
                    .map(info -> new TopicPartition(info.topic(), info.partition())).toList();
            reader.assign(partitions);
            reader.seekToBeginning(partitions);
            int copies = 0;
            var deadline = Instant.now().plusSeconds(8);
            while (copies < 2 && Instant.now().isBefore(deadline)) {
                for (var record : reader.poll(Duration.ofMillis(250))) {
                    if (java.util.Arrays.equals(payload, record.value())) {
                        assertEquals(BANK, record.key());
                        copies++;
                    }
                }
            }
            assertEquals(2, copies);
        }
        await(() -> count("snapshot_outbox", run) == 1 && outboxSent(run));

        var mismatch = writeRejection(rejection(sourceOffset, "0".repeat(64)));
        try (var reader = reader()) {
            assertThrows(SnapshotDlqRedrive.RedriveFailure.class, () -> SnapshotDlqRedrive.redrive(reader, producer,
                    dlqTopic, observedTopic, mismatch.partition(), mismatch.offset(), Set.of(selector)));
        }
        byte[] invalid = "{invalid}".getBytes(StandardCharsets.UTF_8);
        long invalidOffset = send(BANK, invalid);
        await(() -> committed() > invalidOffset);
        var invalidDlq = rejectedRecord(invalidOffset);
        try (var reader = reader()) {
            var error = assertThrows(SnapshotDlqRedrive.RedriveFailure.class, () -> SnapshotDlqRedrive.redrive(
                    reader, producer, dlqTopic, observedTopic, invalidDlq.partition(), invalidDlq.offset(), Set.of(selector)));
            assertEquals("Retained source fails snapshot validation", error.getMessage());
        }

        admin.deleteRecords(Map.of(input, RecordsToDelete.beforeOffset(sourceOffset + 1))).all().get(8, TimeUnit.SECONDS);
        try (var reader = reader()) {
            var error = assertThrows(SnapshotDlqRedrive.RedriveFailure.class, () -> SnapshotDlqRedrive.redrive(
                    reader, producer, dlqTopic, observedTopic, dlq.partition(), dlq.offset(), Set.of(selector)));
            assertEquals("Requested Kafka record is unavailable at the exact retained offset", error.getMessage());
        }
        app.close();
        startConsumer();
    }

    private SnapshotKafkaEvents.Rejected rejection(long offset, String digest) {
        return new SnapshotKafkaEvents.Rejected(1, "rejected/" + observedTopic + "/0/" + offset,
                observedTopic, 0, offset, digest, "INVALID_SNAPSHOT_REQUEST");
    }

    private org.apache.kafka.clients.producer.RecordMetadata writeRejection(SnapshotKafkaEvents.Rejected event) throws Exception {
        return producer.send(new ProducerRecord<>(dlqTopic, event.eventId(),
                SnapshotIngestion.JSON.writeValueAsBytes(event))).get(8, TimeUnit.SECONDS);
    }

    private KafkaConsumer<String, byte[]> reader() {
        return new KafkaConsumer<>(Map.of("bootstrap.servers", bootstrap, "enable.auto.commit", false,
                "auto.offset.reset", "none"), new StringDeserializer(), new ByteArrayDeserializer());
    }

    private java.time.OffsetDateTime sentAt(UUID run) {
        return db.sql("SELECT sent_at FROM snapshot_outbox WHERE run_id = :run").param("run", run)
                .query(java.time.OffsetDateTime.class).single();
    }

    private boolean outboxSent(UUID run) {
        return db.sql("SELECT EXISTS (SELECT 1 FROM snapshot_outbox WHERE run_id = :run AND sent_at IS NOT NULL)")
                .param("run", run).query(Boolean.class).single();
    }

    private SnapshotKafkaEvents.Stored publishedFailure(UUID run) {
        try (var consumer = reader()) {
            var partitions = consumer.partitionsFor(SnapshotKafkaEvents.FAILURE_STORED).stream()
                    .map(info -> new TopicPartition(info.topic(), info.partition())).toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            var end = Instant.now().plusSeconds(8);
            while (Instant.now().isBefore(end)) {
                for (var record : consumer.poll(Duration.ofMillis(250))) {
                    var event = SnapshotIngestion.decode(record.value(), SnapshotKafkaEvents.Stored.class);
                    if (event.run().runId().equals(run)) {
                        assertEquals(BANK, record.key());
                        assertEquals(0, record.headers().toArray().length);
                        return event;
                    }
                }
            }
        }
        throw new AssertionError("Missing failure outbox event");
    }

    @Test void optionallyPublishesBothImmutableFailureProjectionsWithoutChangingV1() throws Exception {
        app.close();
        try {
            startConsumer(bucket, "", true);
            UUID run = run();
            byte[] observed = event(run, Instant.now(), Outcome.FAILURE);
            long offset = send(BANK, observed);
            await(() -> committed() > offset && db.sql("""
                    SELECT count(*)=2 FROM snapshot_outbox WHERE run_id=:run AND sent_at IS NOT NULL
                    """).param("run", run).query(Boolean.class).single());
            var legacy = publishedFailure(run);
            String body = db.sql("SELECT payload::text FROM snapshot_outbox WHERE run_id=:run AND topic=:topic")
                    .param("run", run).param("topic", SnapshotKafkaEvents.FAILURE_STORED_V2).query(String.class).single();
            var normalized = SnapshotIngestion.decode(body.getBytes(StandardCharsets.UTF_8),
                    SnapshotKafkaEvents.NormalizedFailure.class);
            assertEquals(2, normalized.schemaVersion());
            assertEquals(legacy, normalized.stored());
            assertEquals(DomNormalization.Status.UNSUPPORTED, normalized.normalization().status());
            assertNull(normalized.normalization().sha256());
            assertEquals(1, count("snapshot_observation", run));
            long replay = send(BANK, observed);
            await(() -> committed() > replay);
            assertEquals(2, count("snapshot_outbox", run));
        } finally {
            app.close();
            startConsumer();
        }
    }

    @Test void persistsClassifiedInputWithStableV1AndV3Projections(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root)
            throws Exception {
        var catalog = java.nio.file.Files.writeString(root.resolve("release.tsv"), "step\t" + "a".repeat(64)
                + "\tLOGIN\tAUTHENTICATION_FAILED\tlogin.check-authentication\tAUTHENTICATION\n");
        app.close();
        try {
            app = new SpringApplicationBuilder(SnapshotServiceApplication.class).run("--server.port=0",
                    "--snapshot.s3.bucket=" + bucket, "--snapshot.kafka.enabled=true", "--snapshot.kafka.group-id=" + group,
                    "--spring.kafka.bootstrap-servers=" + bootstrap, "--snapshot.kafka.observed-topic=" + observedTopic,
                    "--snapshot.kafka.dlq-topic=" + dlqTopic, "--snapshot.kafka.classified-failures=true",
                    "--failure.release-catalog=" + catalog);
            db = app.getBean(JdbcClient.class);
            UUID run = run();
            var legacy = SnapshotIngestion.decode(event(run, Instant.now(), Outcome.FAILURE), SnapshotKafkaEvents.Observed.class);
            var context = new local.bankscriptrepair.hintsdk.FailureContext(BankOperation.LOGIN,
                    local.bankscriptrepair.bankscript.api.FailureReason.AUTHENTICATION_FAILED, "login.check-authentication",
                    local.bankscriptrepair.hintsdk.FailureContext.Category.AUTHENTICATION);
            var v2 = new SnapshotKafkaEvents.ClassifiedObservation(2, legacy, context);
            var encoded = SnapshotIngestion.JSON.writeValueAsBytes(v2);
            for (int i = 0; i < 2; i++) {
                producer.send(new ProducerRecord<>(SnapshotKafkaEvents.OBSERVED_V2, BANK, encoded)).get(6, TimeUnit.SECONDS);
            }
            await(() -> db.sql("SELECT count(*)=2 FROM snapshot_outbox WHERE run_id=:run AND sent_at IS NOT NULL")
                    .param("run", run).query(Boolean.class).single());
            String payload = db.sql("SELECT payload::text FROM snapshot_outbox WHERE run_id=:run AND topic=:topic")
                    .param("run", run).param("topic", SnapshotKafkaEvents.FAILURE_STORED_V3).query(String.class).single();
            var projection = SnapshotIngestion.JSON.readValue(payload, SnapshotKafkaEvents.ClassifiedFailure.class);
            assertEquals(context, projection.failureContext());
            assertEquals(publishedFailure(run), projection.stored());
            assertEquals(1, count("snapshot_observation", run));
            assertFalse(payload.contains("sanitizedHtml"));
        } finally {
            app.close();
            startConsumer();
        }
    }

    @Test void malformedInputIsCommittedOnlyAfterDlqAcknowledgment() throws Exception {
        var marker = "synthetic-secret-marker";
        byte[] raw = ("{\"unexpected\":\"" + marker + "\"}").getBytes(StandardCharsets.UTF_8);
        admin.deleteTopics(List.of(dlqTopic)).all().get(5, TimeUnit.SECONDS);
        await(() -> !dlqExists());
        long offset;
        try {
            offset = send(marker, raw);
            Thread.sleep(2500);
            assertTrue(committed() <= offset, "Source offset advanced while DLQ was missing");
        } finally {
            admin.createTopics(List.of(new NewTopic(dlqTopic, 3, (short) 1)))
                    .all().get(5, TimeUnit.SECONDS);
        }
        await(() -> committed() > offset);
        var rejected = rejected(offset);
        assertEquals("INVALID_SNAPSHOT_REQUEST", rejected.reason());
        assertEquals(SnapshotObjects.sha256(raw), rejected.payloadSha256());
        assertFalse(SnapshotIngestion.JSON.writeValueAsString(rejected).contains(marker));
    }

    @Test void storeFailureLeavesOffsetPendingAcrossConsumerRestartAndOutboxIsAtomic() throws Exception {
        UUID run = run();
        String constraint = "kafka_it_reject_" + run.toString().replace("-", "");
        db.sql("ALTER TABLE snapshot_outbox ADD CONSTRAINT " + constraint + " CHECK (run_id <> '" + run + "')")
                .update();
        long offset;
        try {
            offset = send(BANK, event(run, Instant.now(), Outcome.FAILURE));
            await(() -> storage.listObjectsV2(request -> request.bucket(bucket)
                            .prefix(SnapshotObjects.key(SnapshotObjects.sha256(html(run).getBytes(StandardCharsets.UTF_8)))))
                    .keyCount() == 1);
            assertTrue(committed() <= offset);
            assertEquals(0, count("snapshot_observation", run));
            assertEquals(0, count("snapshot_outbox", run));
            app.close();
            startConsumer();
            assertTrue(committed() <= offset);
        } finally {
            db.sql("ALTER TABLE snapshot_outbox DROP CONSTRAINT " + constraint).update();
        }
        await(() -> committed() > offset);
        assertEquals(1, count("snapshot_observation", run));
        assertEquals(SnapshotKafkaEvents.FAILURE_STORED, outboxTopic(run));
        app.close();
        admin.alterConsumerGroupOffsets(group, Map.of(input, new OffsetAndMetadata(offset)))
                .all().get(8, TimeUnit.SECONDS);
        startConsumer();
        await(() -> committed() > offset);
        assertEquals(1, count("snapshot_outbox", run));
    }

    @Test void missingObjectStoreBucketLeavesOffsetPendingUntilRecovery() throws Exception {
        UUID run = run();
        String lateBucket = bucket + "-late";
        app.close();
        startConsumer(lateBucket);
        long offset = send(BANK, event(run, Instant.now(), Outcome.FAILURE));
        Thread.sleep(2500);
        assertTrue(committed() <= offset);
        assertEquals(0, count("snapshot_observation", run));
        assertEquals(0, count("snapshot_outbox", run));
        createBucket(lateBucket);
        await(() -> committed() > offset);
        assertEquals(1, count("snapshot_observation", run));
        assertEquals(SnapshotKafkaEvents.FAILURE_STORED, outboxTopic(run));
        app.close();
        startConsumer();
    }

    @Test void expiredCommittedOffsetStopsConsumerWithoutSkippingToRetainedRecords() throws Exception {
        String topic = "it.retention." + UUID.randomUUID();
        String expiredGroup = "it.retention-group-" + UUID.randomUUID();
        var partition = new TopicPartition(topic, 0);
        admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1))).all().get(8, TimeUnit.SECONDS);
        try {
            UUID expired = run();
            UUID retained = run();
            long previous = producer.send(new ProducerRecord<>(topic, BANK, event(expired, Instant.now(), Outcome.SUCCESS)))
                    .get(8, TimeUnit.SECONDS).offset();
            long next = producer.send(new ProducerRecord<>(topic, BANK, event(retained, Instant.now(), Outcome.SUCCESS)))
                    .get(8, TimeUnit.SECONDS).offset();
            admin.alterConsumerGroupOffsets(expiredGroup, Map.of(partition, new OffsetAndMetadata(previous)))
                    .all().get(8, TimeUnit.SECONDS);
            admin.deleteRecords(Map.of(partition, RecordsToDelete.beforeOffset(next))).all().get(8, TimeUnit.SECONDS);

            try (var receiver = new SpringApplicationBuilder(SnapshotServiceApplication.class).run("--server.port=0",
                    "--snapshot.s3.bucket=" + bucket, "--snapshot.kafka.enabled=true",
                    "--snapshot.kafka.group-id=" + expiredGroup, "--spring.kafka.bootstrap-servers=" + bootstrap,
                    "--snapshot.kafka.observed-topic=" + topic, "--snapshot.kafka.dlq-topic=" + dlqTopic)) {
                var listener = receiver.getBean("snapshotKafkaListener", KafkaMessageListenerContainer.class);
                await(() -> !listener.isRunning());
                var offset = admin.listConsumerGroupOffsets(expiredGroup).partitionsToOffsetAndMetadata()
                        .get(8, TimeUnit.SECONDS).get(partition);
                assertEquals(previous, offset.offset());
                assertEquals(0, count("snapshot_observation", retained));
            }
        } finally {
            admin.deleteTopics(List.of(topic)).all().get(8, TimeUnit.SECONDS);
        }
    }

    private boolean dlqExists() {
        try {
            return admin.listTopics().names().get(4, TimeUnit.SECONDS).contains(dlqTopic);
        } catch (Exception error) {
            throw new AssertionError("Could not inspect DLQ topic", error);
        }
    }

    private UUID run() {
        UUID id = UUID.randomUUID();
        runs.add(id);
        return id;
    }

    private byte[] event(UUID run, Instant time, Outcome outcome) {
        return event(run, time, outcome, alias(run));
    }

    private byte[] event(UUID run, Instant time, Outcome outcome, String cssClass) {
        return SnapshotIngestion.JSON.writeValueAsBytes(new SnapshotKafkaEvents.Observed(1,
                SnapshotKafkaEvents.id("observed", run, 0),
                new SnapshotSubmission(new RunIdentity(run, BANK, "v1", "r1", "a".repeat(64)),
                        0, time.toString(), BankOperation.LOGIN, PageRole.LOGIN_FORM, outcome,
                        "0\tbody\t\t\t\n1\tform\t\t" + cssClass + "\t",
                        SnapshotObjects.sha256(("ngwi-html-structure-v1\n" + html(cssClass)).getBytes(StandardCharsets.UTF_8)))));
    }

    private static String alias(UUID run) {
        return "ngwi-alias-" + run.toString().replace("-", "");
    }

    private static String html(UUID run) {
        return html(alias(run));
    }

    private static String html(String cssClass) {
        return "<body><form class=\"" + cssClass + "\"></form></body>";
    }

    private long send(String key, byte[] payload) throws Exception {
        return producer.send(new ProducerRecord<>(input.topic(), input.partition(), key, payload))
                .get(8, TimeUnit.SECONDS).offset();
    }

    private long committed() {
        try {
            var result = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata()
                    .get(4, TimeUnit.SECONDS).get(input);
            return result == null ? -1 : result.offset();
        } catch (Exception error) {
            throw new AssertionError("Could not read source offsets", error);
        }
    }

    private int count(String table, UUID run) {
        return db.sql("SELECT count(*) FROM " + table + " WHERE run_id = :run")
                .param("run", run).query(Integer.class).single();
    }

    private String outboxTopic(UUID run) {
        return db.sql("SELECT topic FROM snapshot_outbox WHERE run_id = :run")
                .param("run", run).query(String.class).single();
    }

    private SnapshotKafkaEvents.Rejected rejected(long offset) {
        return decodeRejection(rejectedRecord(offset));
    }

    private static SnapshotKafkaEvents.Rejected decodeRejection(ConsumerRecord<String, byte[]> record) {
        return SnapshotIngestion.decode(record.value(), SnapshotKafkaEvents.Rejected.class);
    }

    private ConsumerRecord<String, byte[]> rejectedRecord(long offset) {
        return rejectedRecord(input, offset);
    }

    private ConsumerRecord<String, byte[]> rejectedRecord(TopicPartition source, long offset) {
        try (var consumer = new KafkaConsumer<>(Map.of("bootstrap.servers", bootstrap, "enable.auto.commit", false),
                new StringDeserializer(), new ByteArrayDeserializer())) {
            var partitions = consumer.partitionsFor(dlqTopic).stream()
                    .map(info -> new TopicPartition(info.topic(), info.partition())).toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            var end = Instant.now().plusSeconds(10);
            while (Instant.now().isBefore(end)) {
                for (var record : consumer.poll(Duration.ofMillis(250))) {
                    var event = decodeRejection(record);
                    if (event.sourceOffset() == offset && event.sourcePartition() == source.partition()
                            && event.sourceTopic().equals(source.topic())) {
                        assertEquals(event.eventId(), record.key());
                        assertEquals(0, record.headers().toArray().length);
                        return record;
                    }
                }
            }
        }
        throw new AssertionError("Missing DLQ record for source offset " + offset);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        var end = Instant.now().plusSeconds(25);
        while (Instant.now().isBefore(end)) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(100);
        }
        fail("Kafka integration condition did not become true");
    }
}
