package local.bankscriptrepair.incident;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.OffsetSpec;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.hintsdk.DomNormalization;
import local.bankscriptrepair.hintsdk.DomSanitizer;
import local.bankscriptrepair.hintsdk.DomNormalizationPolicies;
import local.bankscriptrepair.hintsdk.FailureContext;
import local.bankscriptrepair.hintsdk.ReleaseEvidence;
import local.bankscriptrepair.bankscript.api.FailureReason;
import local.bankscriptrepair.hintsdk.HtmlSnapshot.RunIdentity;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents.NormalizedFailure;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents.Stored;

import static local.bankscriptrepair.incident.FailureEventTest.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "INCIDENT_IT", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(70)
class IncidentIT {
    private static final String SOURCE = IncidentConsumer.SOURCE;
    private static final String NORMALIZED = SnapshotKafkaEvents.FAILURE_STORED_V2;
    private static final String DLQ = IncidentPublishing.DLQ;
    private static final String REQUESTS = IncidentPublishing.REQUESTS;
    private static final TopicPartition P0 = new TopicPartition(SOURCE, 0);
    private static final TopicPartition P1 = new TopicPartition(SOURCE, 1);
    private static final AtomicLong OFFSETS = new AtomicLong();
    private final String bootstrap = System.getenv("INCIDENT_KAFKA_BOOTSTRAP");
    private ConfigurableApplicationContext database;
    private Admin admin;
    private KafkaProducer<String, byte[]> producer;
    private JdbcClient db;
    private ActivationLedger ledger;
    private IncidentIntake intake;

    @BeforeAll void setup() throws Exception {
        assertTrue(System.getenv("INCIDENT_DB_URL").endsWith("/incident_gate2_it"),
                "Integration tests require a disposable incident_gate2_it database");
        database = app(false, "disabled");
        db = database.getBean(JdbcClient.class);
        ledger = database.getBean(ActivationLedger.class);
        intake = database.getBean(IncidentIntake.class);
        admin = Admin.create(Map.of("bootstrap.servers", bootstrap, "request.timeout.ms", 3000, "default.api.timeout.ms", 5000));
        for (String name : List.of(SOURCE, NORMALIZED, SnapshotKafkaEvents.FAILURE_STORED_V3, DLQ, REQUESTS)) createTopic(name, 2);
        producer = new KafkaProducer<>(Map.of("bootstrap.servers", bootstrap, "acks", "all", "max.block.ms", 4000),
                new StringSerializer(), new ByteArraySerializer());
    }

    @BeforeEach void clean() {
        db.sql("TRUNCATE script_registration, incident_inbox CASCADE").update();
        db.sql("TRUNCATE ai_reservation_quota, repair_quota, repair_bank_gate, investigation_quota").update();
    }

    @AfterAll void close() {
        if (producer != null) producer.close(Duration.ofSeconds(2));
        if (admin != null) admin.close(Duration.ofSeconds(2));
        if (database != null) database.close();
    }

    @Test void concurrentReplicasDeduplicateAndBoundEvidenceWhileCountingAllAcceptedEvents() throws Exception {
        activate("bank", 0, "r1", A);
        var time = now();
        var duplicate = decoded("bank", "r1", A, A, UUID.randomUUID(), time);
        try (var peer = app(false, "disabled"); var threads = Executors.newFixedThreadPool(8)) {
            var other = peer.getBean(IncidentIntake.class);
            var release = new CountDownLatch(1);
            var results = new ArrayList<java.util.concurrent.Future<IncidentIntake.Result>>();
            for (int i = 0; i < 20; i++) {
                var target = i % 2 == 0 ? intake : other;
                var event = i < 10 ? duplicate : decoded("bank", "r1", A, A, UUID.randomUUID(), time.plusNanos(i));
                results.add(threads.submit(() -> {
                    release.await();
                    return target.accept(event, new IncidentIntake.Source(SOURCE, 0, OFFSETS.incrementAndGet()));
                }));
            }
            release.countDown();
            int accepted = 0;
            for (var result : results) if (result.get(12, TimeUnit.SECONDS) == IncidentIntake.Result.ACCEPTED) accepted++;
            assertEquals(11, accepted);
        }
        assertEquals(11, count("incident_inbox"));
        assertEquals(1, count("incident"));
        assertEquals(1, count("diagnosis_job"));
        assertEquals(1, count("incident_outbox"));
        assertEquals(8, count("incident_evidence"));
        assertEquals(11L, db.sql("SELECT failure_count FROM incident").query(Long.class).single());
        assertEquals(time.getNano() + 19, db.sql("SELECT last_nano FROM incident").query(Integer.class).single());
        assertEquals(db.sql("SELECT anchor_run_id FROM incident").query(UUID.class).single(),
                db.sql("SELECT run_id FROM incident_evidence WHERE is_anchor").query(UUID.class).single());
        var conflict = decoded("bank", "r1", A, B, duplicate.runId(), time);
        assertEquals(FailureEvent.Rejection.IDENTITY_CONFLICT,
                assertThrows(FailureEvent.Rejected.class, () -> accept(conflict)).reason);
    }

    @Test void outboxFailureRollsBackIntakeAndCanBeRetried() {
        activate("bank", 0, "r1", A);
        var event = decoded("bank", "r1", A, A, UUID.randomUUID(), now());
        db.sql("ALTER TABLE incident_outbox ADD CONSTRAINT deny_fixture CHECK (artifact_digest <> '" + A + "')").update();
        try {
            assertThrows(org.springframework.dao.DataAccessException.class, () -> accept(event));
            for (String table : List.of("incident_inbox", "incident", "incident_evidence", "diagnosis_job", "incident_outbox")) {
                assertEquals(0, count(table), table);
            }
        } finally {
            db.sql("ALTER TABLE incident_outbox DROP CONSTRAINT deny_fixture").update();
        }
        assertEquals(IncidentIntake.Result.ACCEPTED, accept(event));
    }

    @Test void replacementAndRollbackNeverReactivateHistoricalV1AndVerifyTheAttestedTarget() {
        var slot = slot("bank");
        activate("bank", 0, "r1", A);
        assertEquals(IncidentIntake.Result.ACCEPTED, accept(decoded("bank", "r1", A, A, UUID.randomUUID(), now())));
        var change = UUID.randomUUID();
        assertThrows(IllegalStateException.class, () -> ledger.begin(slot, 0, change, new ActivationLedger.Artifact("r2", B)));
        ledger.begin(slot, 1, change, new ActivationLedger.Artifact("r2", B));
        assertThrows(IncidentIntake.TransitionPending.class,
                () -> accept(decoded("bank", "r1", A, A, UUID.randomUUID(), now())));
        assertThrows(IllegalStateException.class, () -> ledger.confirm(slot, change, new ActivationLedger.Artifact("r1", A)));
        assertEquals(2, ledger.confirm(slot, change, new ActivationLedger.Artifact("r2", B)));
        assertEquals(2, ledger.confirm(slot, change, new ActivationLedger.Artifact("r2", B)));
        assertEquals(IncidentIntake.Result.HISTORICAL, accept(decoded("bank", "r1", A, A, UUID.randomUUID(), now())));
        assertEquals("SUPERSEDED", db.sql("SELECT state FROM incident").query(String.class).single());
        assertEquals("CANCELLED", db.sql("SELECT state FROM diagnosis_job").query(String.class).single());
        activate("bank", 2, "r1", A);
        assertEquals(IncidentIntake.Result.HISTORICAL, accept(decoded("bank", "r1", A, A, UUID.randomUUID(), now())));
        assertEquals(1, count("incident"));
        assertEquals(1, count("diagnosis_job"));
        var abandoned = UUID.randomUUID();
        ledger.begin(slot, 3, abandoned, new ActivationLedger.Artifact(null, null));
        ledger.abort(slot, abandoned, new ActivationLedger.Artifact("r1", A));
        assertEquals(3L, db.sql("SELECT epoch FROM script_registration").query(Long.class).single());
    }

    @Test void capsFingerprintStormWithoutCountingAnOverflowReplayTwice() {
        activate("bank", 0, "r1", A);
        Instant time = now();
        for (int i = 0; i < 64; i++) {
            assertEquals(IncidentIntake.Result.ACCEPTED, accept(decoded("bank", "r1", A, "%064x".formatted(i),
                    UUID.randomUUID(), time)));
        }
        var overflow = decoded("bank", "r1", A, A, UUID.randomUUID(), time);
        assertEquals(IncidentIntake.Result.OVERFLOW, accept(overflow));
        assertEquals(IncidentIntake.Result.DUPLICATE, accept(overflow));
        assertEquals(64, count("incident"));
        assertEquals(64, count("diagnosis_job"));
        assertEquals(1L, db.sql("SELECT overflow_count FROM script_activation").query(Long.class).single());
    }

    @Test void crossBankAndCrossFingerprintJobsShareOneFencedArtifactSlot() throws Exception {
        activate("bank", 0, "r1", A);
        activate("other", 0, "r1", A);
        accept(decoded("bank", "r1", A, A, UUID.randomUUID(), now()));
        accept(decoded("bank", "r1", A, B, UUID.randomUUID(), now()));
        accept(decoded("other", "r1", A, A, UUID.randomUUID(), now()));
        var jobs = db.sql("""
                SELECT job_id FROM diagnosis_job JOIN incident USING (incident_id)
                ORDER BY bank_id, fingerprint
                """).query(UUID.class).list();
        var workers = database.getBean(WorkflowOwnership.class);
        try (var peer = app(false, "disabled"); var threads = Executors.newFixedThreadPool(2)) {
            var second = peer.getBean(WorkflowOwnership.class);
            var release = new CountDownLatch(1);
            var one = threads.submit(() -> { release.await(); return workers.claim(jobs.get(0)); });
            var two = threads.submit(() -> { release.await(); return second.claim(jobs.getLast()); });
            release.countDown();
            var firstClaim = one.get(8, TimeUnit.SECONDS);
            var secondClaim = two.get(8, TimeUnit.SECONDS);
            assertNotEquals(firstClaim.isPresent(), secondClaim.isPresent());
            var owner = firstClaim.or(() -> secondClaim).orElseThrow();
            assertTrue(workers.reconcile(owner));
            assertTrue(second.claim(jobs.get(1)).isEmpty());
            assertFalse(workers.complete(owner));
            assertTrue(workers.releaseStopped(owner));
            var next = second.claim(jobs.get(1)).orElseThrow();
            assertTrue(next.fence() > owner.fence());
            assertFalse(workers.releaseStopped(owner));
            assertFalse(workers.reconcile(owner));
            assertFalse(workers.complete(owner));
            assertTrue(second.complete(next));
        }
    }

    @Test void intakeRoleCanLockButCannotChangeAuthoritativeRegistration() throws Exception {
        activate("bank", 0, "r1", A);
        String runtime = "fixture_runtime_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = DriverManager.getConnection(System.getenv("INCIDENT_DB_URL"),
                System.getenv("INCIDENT_DB_USER"), System.getenv("INCIDENT_DB_PASSWORD"));
             var sql = connection.createStatement()) {
            sql.execute("CREATE ROLE " + runtime);
            try {
                sql.execute("GRANT USAGE ON SCHEMA public TO " + runtime);
                sql.execute("GRANT SELECT, UPDATE(lock_guard) ON script_registration TO " + runtime);
                sql.execute("SET ROLE " + runtime);
                assertTrue(sql.executeQuery("SELECT epoch FROM script_registration FOR UPDATE").next());
                var denied = assertThrows(java.sql.SQLException.class,
                        () -> sql.execute("UPDATE script_registration SET state='RETIRED'"));
                assertEquals("42501", denied.getSQLState());
            } finally {
                sql.execute("RESET ROLE");
                sql.execute("REVOKE ALL ON script_registration FROM " + runtime);
                sql.execute("REVOKE ALL ON SCHEMA public FROM " + runtime);
                sql.execute("DROP ROLE " + runtime);
            }
        }
    }

    @Test void aClosedIncidentOnlyRecordsLateCountAndExpiredEventsCannotCreateNewWork() {
        activate("bank", 0, "r1", A);
        var time = now();
        accept(decoded("bank", "r1", A, A, UUID.randomUUID(), time));
        var incident = db.sql("SELECT incident_id FROM incident").query(UUID.class).single();
        var job = db.sql("SELECT job_id FROM diagnosis_job").query(UUID.class).single();
        var ownership = database.getBean(WorkflowOwnership.class);
        var owner = ownership.claim(job).orElseThrow();
        assertTrue(ledger.resolve(incident));
        assertFalse(ledger.resolve(incident));
        assertEquals(System.getenv("INCIDENT_DB_USER"),
                db.sql("SELECT resolved_by::text FROM incident").query(String.class).single());
        assertFalse(ownership.complete(owner));
        assertEquals("RECONCILING", db.sql("SELECT state FROM diagnosis_job").query(String.class).single());
        assertEquals(job, db.sql("SELECT job_id FROM artifact_work_slot").query(UUID.class).single());
        assertTrue(ownership.releaseStopped(owner));
        assertEquals(IncidentIntake.Result.HISTORICAL, accept(decoded("bank", "r1", A, A, UUID.randomUUID(), time)));
        var expired = decoded("bank", "r1", A, A, UUID.randomUUID(), time.minus(Duration.ofDays(31)));
        assertEquals(FailureEvent.Rejection.EXPIRED_EVENT,
                assertThrows(FailureEvent.Rejected.class, () -> accept(expired)).reason);
        assertEquals(1L, db.sql("SELECT late_count FROM incident").query(Long.class).single());
        assertEquals(1L, db.sql("SELECT failure_count FROM incident").query(Long.class).single());
        assertEquals(1, count("diagnosis_job"));
    }

    @Test void ambiguousPublicationReplaysTheSameOutboxIdAndFencesThePreviousPublisher() throws Exception {
        activate("bank", 0, "r1", A);
        accept(decoded("bank", "r1", A, A, UUID.randomUUID(), now()));
        var outbox = database.getBean(IncidentOutbox.class);
        var first = outbox.claim().orElseThrow();
        var original = producer.send(new ProducerRecord<>(REQUESTS, first.key(), first.payload())).get(6, TimeUnit.SECONDS);
        assertFalse(outbox.claim().isPresent());
        db.sql("UPDATE incident_outbox SET available_at=clock_timestamp()").update();
        var second = outbox.claim().orElseThrow();
        var replay = producer.send(new ProducerRecord<>(REQUESTS, second.key(), second.payload())).get(6, TimeUnit.SECONDS);
        assertFalse(outbox.sent(first));
        outbox.retry(first);
        assertTrue(outbox.sent(second));
        assertEquals(first.id(), second.id());
        try (var reader = reader()) {
            var partition = new TopicPartition(REQUESTS, original.partition());
            reader.assign(List.of(partition));
            reader.seek(partition, original.offset());
            var received = new ArrayList<ConsumerRecord<String, byte[]>>();
            await(() -> {
                reader.poll(Duration.ofMillis(250)).forEach(received::add);
                return received.size() >= 2;
            });
            assertArrayEquals(received.get(0).value(), received.get(1).value());
            assertEquals(replay.offset(), received.get(1).offset());
        }
    }

    @Test void replayAfterACommitWithoutOffsetAndRebalanceDoesNotCountAgain() throws Exception {
        activate("bank", 0, "r1", A);
        String group = groupAtEnd();
        var event = decoded("bank", "r1", A, A, UUID.randomUUID(), now());
        long offset = send(P0, "bank", encoded("bank", "r1", A, A, event.runId(), event.observed()));
        assertEquals(IncidentIntake.Result.ACCEPTED, intake.accept(event, new IncidentIntake.Source(SOURCE, 0, offset)));
        try (var one = app(true, group)) {
            await(() -> committed(group, P0) > offset);
            try (var two = app(true, group)) {
                await(() -> members(group) == 2);
                long after = send(P1, "bank", encoded("bank", "r1", A, A, UUID.randomUUID(), now()));
                await(() -> committed(group, P1) > after);
            }
        }
        try (var restarted = app(true, group)) {
            long again = send(P0, "bank", encoded("bank", "r1", A, A, event.runId(), event.observed()));
            await(() -> committed(group, P0) > again);
            assertEquals(2L, db.sql("SELECT failure_count FROM incident").query(Long.class).single());
            assertEquals(1, count("diagnosis_job"));
        }
    }

    @Test void normalStopLeavesTheKafkaGroupPromptly() throws Exception {
        String group = groupAtEnd();
        try (var deployment = app(true, group)) {
            await(() -> members(group) == 1);
            deployment.getBean(IncidentConsumer.class).stop();
            await(() -> members(group) == 0);
        }
    }

    @Test void realDatabaseOutageHoldsOffsetAndThenRecovers() throws Exception {
        activate("bank", 0, "r1", A);
        String group = groupAtEnd();
        var observed = now();
        try (var deployment = app(true, group);
             var connection = DriverManager.getConnection(System.getenv("INCIDENT_IT_ADMIN_URL"),
                     System.getenv("INCIDENT_DB_USER"), System.getenv("INCIDENT_DB_PASSWORD"));
             var statement = connection.createStatement()) {
            await(() -> members(group) == 1);
            statement.execute("ALTER DATABASE incident_gate2_it ALLOW_CONNECTIONS false");
            long offset;
            try {
                statement.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname='incident_gate2_it'");
                offset = send(P0, "bank", encoded("bank", "r1", A, A, UUID.randomUUID(), observed));
                Thread.sleep(1600);
                assertTrue(committed(group, P0) <= offset);
            } finally {
                statement.execute("ALTER DATABASE incident_gate2_it ALLOW_CONNECTIONS true");
            }
            await(() -> committed(group, P0) > offset);
            assertEquals(1, count("incident"));
        }
    }

    @Test void aTransitionPausesOnlyItsPartitionAndTheRetiredRecordRemainsHistorical() throws Exception {
        activate("bank", 0, "r1", A);
        activate("other", 0, "r1", A);
        var change = UUID.randomUUID();
        var replacement = new ActivationLedger.Artifact("r2", B);
        ledger.begin(slot("bank"), 1, change, replacement);
        String group = groupAtEnd();
        try (var deployment = app(true, group)) {
            long delayed = send(P0, "bank", encoded("bank", "r1", A, A, UUID.randomUUID(), now()));
            long healthy = send(P1, "other", encoded("other", "r1", A, A, UUID.randomUUID(), now()));
            await(() -> committed(group, P1) > healthy);
            assertTrue(committed(group, P0) <= delayed);
            ledger.confirm(slot("bank"), change, replacement);
            await(() -> committed(group, P0) > delayed);
            assertEquals(1, count("incident"));
            assertEquals(1, db.sql("SELECT count(*) FROM incident_inbox WHERE disposition='HISTORICAL'")
                    .query(Integer.class).single());
        }
    }

    @Test void originalOffsetWaitsForDlqAndValidatedRedrivePreservesIdentity() throws Exception {
        String group = groupAtEnd();
        var run = UUID.randomUUID();
        var original = encoded("bank", "r1", A, A, run, now().plusSeconds(45));
        try (var deployment = app(true, group)) {
            await(() -> members(group) == 1);
            admin.deleteTopics(List.of(DLQ)).all().get(6, TimeUnit.SECONDS);
            long offset;
            try {
                offset = send(P0, "bank", original);
                Thread.sleep(1700);
                assertTrue(committed(group, P0) <= offset);
            } finally {
                createTopic(DLQ, 2);
            }
            await(() -> committed(group, P0) > offset);
            assertEquals(0, count("incident_inbox"));
            var rejection = readRejection(offset);
            String metadata = new String(rejection.value(), StandardCharsets.UTF_8);
            assertTrue(metadata.contains("UNKNOWN_REGISTRATION"));
            assertFalse(metadata.contains(run.toString()));
            activate("bank", 0, "r1", A);
            try (var consumer = reader()) {
                assertEquals("failure-stored/" + run + "/0",
                        IncidentRedrive.redrive(consumer, producer, rejection.partition(), rejection.offset()));
            }
            await(() -> count("incident_outbox") == 1
                    && db.sql("SELECT sent_at IS NOT NULL FROM incident_outbox").query(Boolean.class).single());
            assertEquals(run, db.sql("SELECT anchor_run_id FROM incident").query(UUID.class).single());
            admin.deleteRecords(Map.of(P0, RecordsToDelete.beforeOffset(offset + 1))).all().get(6, TimeUnit.SECONDS);
            try (var consumer = reader()) {
                assertThrows(RuntimeException.class, () -> IncidentRedrive.redrive(consumer, producer,
                        rejection.partition(), rejection.offset()));
            }
        }
    }

    @Test void invalidCommittedOffsetStopsInsteadOfJumpingToRetainedData() throws Exception {
        activate("bank", 0, "r1", A);
        String group = groupAtEnd();
        long expired = send(P0, "bank", encoded("bank", "r1", A, A, UUID.randomUUID(), now()));
        long live = send(P0, "bank", encoded("bank", "r1", A, A, UUID.randomUUID(), now()));
        admin.alterConsumerGroupOffsets(group, Map.of(P0, new OffsetAndMetadata(expired))).all().get(6, TimeUnit.SECONDS);
        admin.deleteRecords(Map.of(P0, RecordsToDelete.beforeOffset(live))).all().get(6, TimeUnit.SECONDS);
        try (var deployment = app(true, group)) {
            await(() -> !deployment.getBean(IncidentConsumer.class).isRunning());
            assertEquals(expired, committed(group, P0));
            assertEquals(0, count("incident"));
        }
    }

    @Test void normalizedKafkaReplaySeparatesUnclassifiedShapesAndKeepsLegacyEpochsExact() throws Exception {
        activate("legacy", 0, "r1", A);
        try (var operator = new SpringApplicationBuilder(IncidentManagerApplication.class).web(WebApplicationType.NONE)
                .run("--incident.activation.fingerprint-policy=2")) {
            var control = operator.getBean(ActivationLedger.class);
            var target = new ActivationLedger.Artifact("r1", A);
            var change = UUID.randomUUID();
            control.begin(slot("bank"), 0, change, target);
            control.confirm(slot("bank"), change, target);
        }
        String group = "normalized-it-" + UUID.randomUUID();
        var partition = new TopicPartition(NORMALIZED, 0);
        var end = admin.listOffsets(Map.of(partition, OffsetSpec.latest())).all().get(6, TimeUnit.SECONDS);
        admin.alterConsumerGroupOffsets(group, Map.of(partition, new OffsetAndMetadata(end.get(partition).offset())))
                .all().get(6, TimeUnit.SECONDS);
        String row = "<tr class=\"transaction-row\"><td class=\"quantity\"></td></tr>";
        var first = normalizedEvent("bank", row, now());
        assertThrows(IncidentIntake.TransitionPending.class, () -> accept(FailureEvent.decode("bank",
                FailureEvent.JSON.writeValueAsBytes(first.stored()))));
        assertEquals(0, count("incident_inbox"));
        var repeated = normalizedEvent("bank", row.repeat(4), now());
        assertEquals(first.normalization(), repeated.normalization());
        var sameExactShape = normalizedEvent("bank", row, now());
        var columnChange = normalizedEvent("bank", row.replace("quantity", "type"), now());
        var ambiguous = normalizedEvent("bank", row + row.replace("quantity", "other"), now());

        try (var one = normalizedApp(group); var two = normalizedApp(group)) {
            await(() -> members(group) == 2);
            long latest = 0;
            for (var event : List.of(first, repeated, first, sameExactShape, columnChange, ambiguous)) {
                latest = producer.send(new ProducerRecord<>(NORMALIZED, 0, "bank",
                        FailureEvent.JSON.writeValueAsBytes(event))).get(6, TimeUnit.SECONDS).offset();
            }
            long expected = latest + 1;
            await(() -> committed(group, partition) == expected);
            assertEquals(5, count("incident_inbox"));
            assertEquals(4, count("incident"));
            assertEquals(4, count("diagnosis_job"));
            assertEquals(List.of(2L, 1L, 1L, 1L), db.sql("SELECT failure_count FROM incident ORDER BY failure_count DESC")
                    .query(Long.class).list());
            assertEquals(3L, db.sql("SELECT count(*) FROM incident WHERE normalized_sha256 IS NOT NULL")
                    .query(Long.class).single());
        }
        try (var restarted = normalizedApp(group)) {
            long replay = producer.send(new ProducerRecord<>(NORMALIZED, 0, "bank",
                    FailureEvent.JSON.writeValueAsBytes(first))).get(6, TimeUnit.SECONDS).offset();
            await(() -> committed(group, partition) == replay + 1);
        }
        assertEquals(5, count("incident_inbox"));
        assertEquals(IncidentIntake.Result.DUPLICATE, accept(FailureEvent.decode("bank",
                FailureEvent.JSON.writeValueAsBytes(first.stored()))));
        var conflict = new NormalizedFailure(2, first.stored(), columnChange.normalization());
        assertEquals(FailureEvent.Rejection.IDENTITY_CONFLICT, assertThrows(FailureEvent.Rejected.class,
                () -> accept(FailureEvent.decode(NORMALIZED, "bank", FailureEvent.JSON.writeValueAsBytes(conflict)))).reason);

        UUID original = db.sql("SELECT incident_id FROM incident WHERE anchor_run_id=:run")
                .param("run", first.stored().run().runId()).query(UUID.class).single();
        // Simulate a historical normalized key from the earlier implementation.
        db.sql("UPDATE incident SET fingerprint=:prior WHERE incident_id=:id")
                .param("prior", "f".repeat(64)).param("id", original).update();
        assertTrue(ledger.resolve(original));
        var late = normalizedEvent("bank", row, now());
        assertEquals(IncidentIntake.Result.HISTORICAL, accept(FailureEvent.decode(NORMALIZED, "bank",
                FailureEvent.JSON.writeValueAsBytes(late))));
        assertEquals(4, count("incident"));
        assertEquals(1L, db.sql("SELECT late_count FROM incident WHERE incident_id=:id")
                .param("id", original).query(Long.class).single());

        activate("bank", 1, "r2", B);
        var retired = normalizedEvent("bank", row.repeat(3), now());
        assertEquals(IncidentIntake.Result.HISTORICAL, accept(FailureEvent.decode(NORMALIZED, "bank",
                FailureEvent.JSON.writeValueAsBytes(retired))));
        assertEquals(4, count("incident"));
        assertEquals(4, count("diagnosis_job"));

        var legacy = normalizedEvent("legacy", row, now());
        assertEquals(IncidentIntake.Result.ACCEPTED, accept(FailureEvent.decode("legacy",
                FailureEvent.JSON.writeValueAsBytes(legacy.stored()))));
        assertEquals(IncidentIntake.Result.DUPLICATE, accept(FailureEvent.decode(NORMALIZED, "legacy",
                FailureEvent.JSON.writeValueAsBytes(legacy))));
        var legacyConflict = new NormalizedFailure(2, legacy.stored(), columnChange.normalization());
        assertEquals(FailureEvent.Rejection.IDENTITY_CONFLICT, assertThrows(FailureEvent.Rejected.class,
                () -> accept(FailureEvent.decode(NORMALIZED, "legacy", FailureEvent.JSON.writeValueAsBytes(legacyConflict)))).reason);
        var legacyDifferent = normalizedEvent("legacy", row.repeat(2), now());
        assertEquals(IncidentIntake.Result.ACCEPTED, accept(FailureEvent.decode(NORMALIZED, "legacy",
                FailureEvent.JSON.writeValueAsBytes(legacyDifferent))));
        assertEquals(2L, db.sql("SELECT count(*) FROM incident WHERE bank_id='legacy' AND fingerprint_version=1")
                .query(Long.class).single());
    }

    private ConfigurableApplicationContext normalizedApp(String group) {
        return new SpringApplicationBuilder(IncidentManagerApplication.class).web(WebApplicationType.NONE)
                .run("--incident.kafka.enabled=true", "--incident.kafka.normalized-failures=true",
                        "--incident.kafka.group=" + group, "--logging.level.org.apache.kafka=WARN");
    }

    private static NormalizedFailure normalizedEvent(String bank, String rows, Instant time) {
        var id = UUID.randomUUID();
        String html = "<body><table id=\"transactionsTable\"><tbody>" + rows + "</tbody></table></body>";
        var stored = new Stored(1, "failure-stored/" + id + "/0", new RunIdentity(id, bank, "v1", "r1", A), 0,
                time.toString(), BankOperation.GET_TRANSACTIONS, PageRole.TRANSACTIONS, Outcome.FAILURE,
                FailureEvent.digest(("ngwi-html-structure-v1\n" + html).getBytes(StandardCharsets.US_ASCII)),
                FailureEvent.digest(html.getBytes(StandardCharsets.US_ASCII)), html.length());
        return new NormalizedFailure(2, stored, DomNormalization.normalize(html, PageRole.TRANSACTIONS,
                new DomNormalization.Policy("table", "transactionsTable", "tbody", "tr", "transaction-row", "td")));
    }

    @Test void v3GroupsOnlyVerifiedStepAndProfileAcrossExactHashes(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root)
            throws Exception {
        var catalog = java.nio.file.Files.writeString(root.resolve("release.tsv"),
                stepLine("transactions.first", BankOperation.GET_TRANSACTIONS)
                + stepLine("transactions.second", BankOperation.GET_TRANSACTIONS));
        var policy = java.nio.file.Files.writeString(root.resolve("policies.tsv"), "bank\tv1\t" + A
                + "\tTRANSACTIONS\ttable\ttransactionsTable\ttbody\ttr\ttransaction-row\ttd\n");
        String group = "classified-it-" + UUID.randomUUID();
        var partition = new TopicPartition(SnapshotKafkaEvents.FAILURE_STORED_V3, 0);
        var end = admin.listOffsets(Map.of(partition, OffsetSpec.latest())).all().get(6, TimeUnit.SECONDS);
        admin.alterConsumerGroupOffsets(group, Map.of(partition, new OffsetAndMetadata(end.get(partition).offset())))
                .all().get(6, TimeUnit.SECONDS);
        try (var first = classifiedApp(group, catalog, policy); var second = classifiedApp(group, catalog, policy)) {
            activateWith(first.getBean(ActivationLedger.class));
            await(() -> members(group) == 2);
            String row = "<tr class=\"transaction-row\"><td></td></tr>";
            var anchor = normalizedEvent("bank", row, now());
            String profile = DomNormalizationPolicies.load(policy.toString()).profileId(anchor.stored().run(), PageRole.TRANSACTIONS);
            var one = classified(anchor, "transactions.first", profile);
            var two = classified(normalizedEvent("bank", row.repeat(2), now()), "transactions.first", profile);
            var different = classified(normalizedEvent("bank", row.repeat(3), now()), "transactions.second", profile);
            var unreviewed = classified(normalizedEvent("bank", row.repeat(4), now()), "transactions.undeclared", profile);
            var ambiguous = normalizedEvent("bank", row + row.replace("<td>", "<td class=\"other\">"), now());
            var fallback = classified(ambiguous, "transactions.first", null);
            long offset = 0;
            for (var event : List.of(one, two, different, unreviewed, fallback, one)) {
                offset = producer.send(new ProducerRecord<>(partition.topic(), 0, "bank",
                        FailureEvent.JSON.writeValueAsBytes(event))).get(6, TimeUnit.SECONDS).offset();
            }
            long committed = offset + 1;
            await(() -> committed(group, partition) == committed);
            assertEquals(5, count("incident_inbox"));
            assertEquals(List.of(2L, 1L, 1L, 1L), db.sql("SELECT failure_count FROM incident ORDER BY failure_count DESC")
                    .query(Long.class).list());
            assertEquals(IncidentIntake.Result.DUPLICATE, accept(FailureEvent.decode("bank",
                    FailureEvent.JSON.writeValueAsBytes(anchor.stored()))));
            var conflict = classified(anchor, "transactions.second", profile);
            assertEquals(FailureEvent.Rejection.IDENTITY_CONFLICT, assertThrows(FailureEvent.Rejected.class,
                    () -> accept(FailureEvent.decode(partition.topic(), "bank",
                            FailureEvent.JSON.writeValueAsBytes(conflict)))).reason);
        }
    }

    @Test void persistsVerifiedInputAndRejectsWritesFromAnExpiredOwner(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root)
            throws Exception {
        String commit = "c".repeat(40);
        String manifest = "source-v1\t" + A + "\tbank-source\t" + commit + "\nBank.java\t" + B + "\t123\n";
        String hash = ReleaseEvidence.sha256(manifest.getBytes(StandardCharsets.US_ASCII));
        java.nio.file.Files.writeString(root.resolve(hash + ".tsv"), manifest);
        var catalog = java.nio.file.Files.writeString(root.resolve("release.tsv"),
                "source\t" + A + "\tbank-source\t" + commit + "\t" + hash + "\n" + stepLine("login.form", BankOperation.LOGIN));
        try (var operator = new SpringApplicationBuilder(IncidentManagerApplication.class).web(WebApplicationType.NONE)
                .run("--incident.activation.fingerprint-policy=3", "--failure.release-catalog=" + catalog)) {
            activateWith(operator.getBean(ActivationLedger.class));
            var observed = now();
            // A fresh fixture follows the authoritative activation cutoff.
            try (var captured = new EvidenceFixture(observed)) {
                var failure = captured.failureEvent(EvidenceFixture.FAILURE_HTML);
                var stored = new SnapshotKafkaEvents.ClassifiedFailure(3, failure.value(),
                        new DomNormalization.Result(1, DomNormalization.Status.UNSUPPORTED, null), null,
                        new FailureContext(BankOperation.LOGIN, FailureReason.SELECTOR_MISMATCH, "login.form",
                                FailureContext.Category.LAYOUT_CANDIDATE));
                assertEquals(IncidentIntake.Result.ACCEPTED, operator.getBean(IncidentIntake.class).accept(
                        FailureEvent.decode(SnapshotKafkaEvents.FAILURE_STORED_V3, "bank", FailureEvent.JSON.writeValueAsBytes(stored)),
                        new IncidentIntake.Source(SnapshotKafkaEvents.FAILURE_STORED_V3, 0, OFFSETS.incrementAndGet())));
                UUID job = db.sql("SELECT job_id FROM diagnosis_job").query(UUID.class).single();
                var ownership = database.getBean(WorkflowOwnership.class);
                var stale = ownership.claimReadOnly(job).orElseThrow();
                db.sql("UPDATE diagnosis_job SET lease_until=clock_timestamp()-interval '1 second'").update();
                ownership.finishReadOnly(stale, DiagnosisFinding.STRUCTURE_CHANGED,
                        new DiagnosisInput.Preparation(DiagnosisInput.Status.READY, "{}"));
                assertEquals("", diagnosisValue(job, "diagnosis_input"));
                try (var restarted = new SpringApplicationBuilder(IncidentManagerApplication.class)
                        .web(WebApplicationType.NONE).run("--incident.diagnosis.enabled=true",
                                "--incident.diagnosis.snapshot-url=http://127.0.0.1:" + captured.server.getAddress().getPort()
                                        + EvidenceFixture.API, "--incident.diagnosis.read-token=" + EvidenceFixture.TOKEN,
                                "--failure.release-catalog=" + catalog, "--failure.source-manifests=" + root)) {
                    await(() -> "READY".equals(diagnosisValue(job, "preparation_status")));
                    assertEquals(commit, diagnosisValue(job, "diagnosis_input->'source'->>'commit'"));
                    assertEquals("2", diagnosisValue(job, "fence"));
                }
            }
        }
    }

    private static String stepLine(String step, BankOperation operation) {
        return "step\t" + A + "\t" + operation + "\tSELECTOR_MISMATCH\t" + step + "\tLAYOUT_CANDIDATE\n";
    }

    @Test void repairApiFencesConcurrentClaimsAndKeepsCrashReservationsCharged(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        try (var snapshots = repairSnapshots(); var app = repairApp(root, snapshots, 15000)) {
            UUID job = enqueueRepair(app, snapshots);
            app.getBean(DiagnosisRunner.class).stop();
            var repairQueue = app.getBean(RepairQueue.class);
            assertEquals(List.of(job), repairQueue.candidates());
            db.sql("""
                    INSERT INTO diagnosis_job(job_id,incident_id,generation,state,available_at,
                        anchor_run_id,anchor_observation_no)
                    SELECT gen_random_uuid(),incident_id,2,'WAITING',clock_timestamp()-interval '20 seconds',
                        anchor_run_id,anchor_observation_no FROM diagnosis_job WHERE generation=1
                    """).update();
            assertTrue(repairQueue.candidates().isEmpty());
            db.sql("UPDATE diagnosis_job SET available_at=clock_timestamp()+interval '1 hour' WHERE generation=2").update();
            String base = repairUrl(app);
            assertEquals(401, repairRequest(base, "claim", null, null, false).statusCode());
            try (var threads = Executors.newFixedThreadPool(2)) {
                var one = threads.submit(() -> repairRequest(base, "claim", null, null, true));
                var two = threads.submit(() -> repairRequest(base, "claim", null, null, true));
                var responses = List.of(one.get(8, TimeUnit.SECONDS), two.get(8, TimeUnit.SECONDS));
                assertEquals(List.of(200, 204), responses.stream().map(java.net.http.HttpResponse::statusCode).sorted().toList());
                var claim = FailureEvent.JSON.readValue(responses.stream().filter(r -> r.statusCode() == 200)
                        .findFirst().orElseThrow().body(), RepairQueue.Claim.class);
                assertEquals(job, claim.job());
                String path = job + "/";
                snapshots.corruptFailure = true;
                assertEquals(422, repairRequest(base, path + "evidence", claim.lease(), null, true).statusCode());
                snapshots.corruptFailure = false;
                var payload = repairRequest(base, path + "evidence", claim.lease(), null, true);
                assertEquals(200, payload.statusCode(), payload.body());
                String view = FailureEvent.JSON.readTree(payload.body()).get("viewDigest").asText();
                var reservation = new RepairController.Reservation(RepairQueue.Stage.ROOT, view);
                assertEquals(200, repairRequest(base, path + "reserve", claim.lease(), reservation, true).statusCode());
                assertEquals(409, repairRequest(base, UUID.randomUUID() + "/evidence", claim.lease(), null, true).statusCode());
                db.sql("UPDATE repair_job SET lease_until=clock_timestamp()-interval '1 second'").update();
                assertEquals(409, repairRequest(base, path + "renew", claim.lease(), null, true).statusCode());
                var recovered = repairRequest(base, "claim", null, null, true);
                assertEquals(200, recovered.statusCode(), recovered.body());
                var current = FailureEvent.JSON.readValue(recovered.body(), RepairQueue.Claim.class);
                assertTrue(current.lease().fence() > claim.lease().fence());
                assertEquals(409, repairRequest(base, path + "publish", claim.lease(), null, true).statusCode());
                assertEquals(409, repairRequest(base, path + "reserve", current.lease(), reservation, true).statusCode());
                assertEquals(200, repairRequest(base, path + "evidence", current.lease(), null, true).statusCode());
                db.sql("UPDATE repair_send SET created_at=clock_timestamp()-interval '66 seconds'").update();
                var denied = repairRequest(base, path + "reserve", current.lease(), reservation, true);
                assertEquals(429, denied.statusCode());
                assertEquals(1, db.sql("SELECT count(*) FROM repair_send").query(Integer.class).single());
                assertEquals(13192L, db.sql("SELECT cost_micro FROM repair_send").query(Long.class).single());
                assertEquals(0, db.sql("SELECT count(*) FROM repair_proposal").query(Integer.class).single());
                assertEquals(204, repairRequest(base, path + "stop", current.lease(),
                        new RepairController.Stop("GLOBAL_MODEL_BUDGET"), true).statusCode());
                assertEquals(1, db.sql("SELECT claims FROM repair_job").query(Integer.class).single());
                assertEquals("RETRY_WAIT", db.sql("SELECT state FROM repair_job").query(String.class).single());
            }
        }
    }

    @Test void sharedBudgetSerializesConcurrentReservationsAcrossBothLedgers(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        long combinedLimit = 100_000;
        long attemptedReservation = 70_000;
        activate("bank", 0, "r1", A);
        UUID incident = UUID.randomUUID();
        UUID diagnosis = UUID.randomUUID();
        UUID repairJob = UUID.randomUUID();
        UUID investigationJob = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        var detected = now();
        db.sql("""
                INSERT INTO incident(incident_id,bank_id,script_version,epoch,fingerprint_version,fingerprint,
                    operation,page_role,structural_sha256,state,failure_count,first_second,first_nano,last_second,
                    last_nano,anchor_run_id,anchor_observation_no)
                VALUES (:incident,'bank','v1',1,1,:fingerprint,'LOGIN','LOGIN_FORM',:hash,'OPEN',1,
                    :second,:nano,:second,:nano,:run,0)
                """).param("incident", incident).param("fingerprint", "b".repeat(64)).param("hash", A)
                .param("second", detected.getEpochSecond()).param("nano", detected.getNano()).param("run", run).update();
        db.sql("""
                INSERT INTO diagnosis_job(job_id,incident_id,generation,state,anchor_run_id,anchor_observation_no,
                    preparation_status,diagnosis_input)
                VALUES (:job,:incident,1,'COMPLETED',:run,0,'READY',CAST('{}' AS jsonb))
                """).param("job", diagnosis).param("incident", incident).param("run", run).update();
        db.sql("""
                INSERT INTO repair_job(job_id,diagnosis_id,bank_id,input_digest,policy_digest,model)
                VALUES (:job,:diagnosis,'bank',:digest,:digest,'gpt-6.2-sol')
                """).param("job", repairJob).param("diagnosis", diagnosis).param("digest", A).update();
        db.sql("""
                INSERT INTO investigation_job(job_id,incident_id,diagnosis_id,pin,model)
                VALUES (:job,:incident,:diagnosis,CAST('{}' AS jsonb),'gpt-6.2-sol')
                """).param("job", investigationJob).param("incident", incident).param("diagnosis", diagnosis).update();

        try (var app = new SpringApplicationBuilder(IncidentManagerApplication.class).web(WebApplicationType.NONE)
                .run("--incident.kafka.enabled=false", "--incident.diagnosis.enabled=true",
                        "--incident.workflow.automatic=false",
                        "--incident.investigation.enabled=true", "--incident.java-repair.enabled=false",
                        "--incident.repair.enabled=false",
                        "--incident.ai.global-daily-micro=" + combinedLimit)) {
            var budgetDb = app.getBean(JdbcClient.class);
            var budget = app.getBean(SharedAiBudget.class);
            var transactions = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            var reserved = new CountDownLatch(1);
            var secondStarted = new CountDownLatch(1);
            var releaseFirst = new CountDownLatch(1);
            try (var callers = Executors.newFixedThreadPool(2)) {
                var coding = callers.submit(() -> transactions.execute(status -> {
                    assertTrue(budget.allows(attemptedReservation));
                    budgetDb.sql("""
                            INSERT INTO repair_send(job_id,fence,stage,input_cap,output_cap,cost_micro)
                            VALUES (:job,1,'ROOT',8192,1000,:cost)
                            """).param("job", repairJob).param("cost", attemptedReservation).update();
                    reserved.countDown();
                    try {
                        if (!releaseFirst.await(8, TimeUnit.SECONDS)) throw new AssertionError("reservation lock was not released");
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(error);
                    }
                    return true;
                }));
                assertTrue(reserved.await(5, TimeUnit.SECONDS));
                var investigation = callers.submit(() -> {
                    secondStarted.countDown();
                    return transactions.execute(status -> {
                        if (!budget.allows(attemptedReservation)) return false;
                        budgetDb.sql("""
                                INSERT INTO investigation_turn(job_id,fence,step,cost_micro)
                                VALUES (:job,1,1,:cost)
                                """).param("job", investigationJob).param("cost", attemptedReservation).update();
                        return true;
                    });
                });
                assertTrue(secondStarted.await(5, TimeUnit.SECONDS));
                try {
                    await(() -> db.sql("""
                            SELECT EXISTS(SELECT 1 FROM pg_stat_activity WHERE pid<>pg_backend_pid()
                                AND wait_event_type='Lock' AND query LIKE '%ai_reservation_quota%')
                            """).query(Boolean.class).single());
                } finally {
                    releaseFirst.countDown();
                }
                assertTrue(coding.get(8, TimeUnit.SECONDS));
                assertFalse(investigation.get(8, TimeUnit.SECONDS));
            }
            assertEquals(attemptedReservation, budgetDb.sql("SELECT sum(cost_micro) FROM repair_send").query(Long.class).single());
            assertEquals(0, budgetDb.sql("SELECT count(*) FROM investigation_turn").query(Integer.class).single());
        }
    }

    @Test @EnabledIfEnvironmentVariable(named = "COMPONENT11_PYTHON", matches = ".+")
    void pythonGraphPublishesOneReviewedDiffThroughTheFencedApi(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        try (var snapshots = repairSnapshots(); var app = repairApp(root, snapshots, 500000)) {
            UUID job = enqueueRepair(app, snapshots);
            var process = new ProcessBuilder(System.getenv("COMPONENT11_PYTHON"), System.getenv("COMPONENT11_WORKFLOW_TEST"));
            process.environment().put("INCIDENT_REPAIR_URL", repairUrl(app).replace("/internal/v1/repair/", ""));
            process.environment().put("INCIDENT_REPAIR_TOKEN", EvidenceFixture.TOKEN);
            process.environment().remove("OPENAI_API_KEY");
            process.redirectErrorStream(true);
            process.environment().put("COMPONENT11_TEST_PHASE", "prepare");
            runOfflineWorkflow(process);
            var stale = db.sql("SELECT claim_key,fence FROM repair_job").query((row, i) ->
                    new RepairQueue.Lease(row.getObject(1, UUID.class), row.getLong(2))).single();
            assertEquals(0, db.sql("SELECT count(*) FROM repair_proposal").query(Integer.class).single());
            db.sql("UPDATE repair_job SET lease_until=clock_timestamp()-interval '1 second'").update();
            assertEquals(409, repairRequest(repairUrl(app), job + "/publish", stale, null, true).statusCode());
            process.environment().put("COMPONENT11_TEST_PHASE", "recover");
            runOfflineWorkflow(process);
            assertEquals("PROPOSED", db.sql("SELECT state FROM repair_job WHERE job_id=:job")
                    .param("job", job).query(String.class).single());
            String diff = db.sql("SELECT diff FROM repair_proposal").query(String.class).single();
            assertEquals("""
                    --- a/src/main/java/Bank.java
                    +++ b/src/main/java/Bank.java
                    @@ -2 +2 @@
                    -    static final String FORM = "#previous-form";
                    +    static final String FORM = "#replacement-form";
                    """, diff);
            assertEquals(2, db.sql("SELECT count(*) FROM repair_send WHERE outcome='SUCCESS'").query(Integer.class).single());
        }
    }

    private static final String INVESTIGATOR = "test-investigation-worker-" + "w".repeat(16);
    private static final String INVESTIGATION_OPERATOR = "test-investigation-operator-" + "o".repeat(16);

    @Test @EnabledIfEnvironmentVariable(named = "COMPONENT11_PYTHON", matches = ".+")
    void investigationResumesVerifiedFailureAndPersistsGroundedFindings(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        try (var snapshot = repairSnapshots(); var app = investigationApp(root, snapshot, 280000)) {
            activate("bank", 0, "r1", A);
            db.sql("UPDATE script_activation SET activated_at=clock_timestamp()-interval '1 minute'").update();
            acceptInvestigationCapture(app, snapshot);
            var diagnosis = db.sql("SELECT job_id FROM diagnosis_job").query(UUID.class).single();
            await(() -> "COMPLETED".equals(diagnosisValue(diagnosis, "state")));
            assertEquals("READY", diagnosisValue(diagnosis, "preparation_status"));
            String base = repairUrl(app).replace("/repair/", "/investigation/");
            assertEquals(401, investigationRequest(base, "admit/" + diagnosis, INVESTIGATOR, null, null).statusCode());
            var admission = investigationRequest(base,"admit/" + diagnosis, INVESTIGATION_OPERATOR, null, null);
            assertEquals(200, admission.statusCode(), admission.body());
            UUID id = FailureEvent.JSON.readValue(admission.body(), InvestigationQueue.Admission.class).job();
            assertEquals(admission.body(), investigationRequest(base, "admit/" + diagnosis, INVESTIGATION_OPERATOR, null, null).body());
            assertEquals(401, investigationRequest(base, "claim", INVESTIGATION_OPERATOR, null, null).statusCode());

            var first = claimInvestigation(base);
            assertEquals(id, first.job());
            assertEquals(204, investigationRequest(base, "claim", INVESTIGATOR, null, null).statusCode());
            String path = id + "/";
            var uncertain = investigationRequest(base, path + "reserve", INVESTIGATOR, first.lease(), null);
            assertEquals(200, uncertain.statusCode(), uncertain.body());
            db.sql("UPDATE investigation_job SET lease_until=clock_timestamp()-interval '1 second'").update();
            var second = claimInvestigation(base);
            assertEquals(first.lease().fence() + 1, second.lease().fence());
            assertEquals(409, investigationRequest(base, path + "reserve", INVESTIGATOR, first.lease(), null).statusCode());
            assertEquals(409, investigationRequest(base, UUID.randomUUID() + "/advance", INVESTIGATOR,
                    second.lease(), new InvestigationContract.Advance(UUID.randomUUID())).statusCode());
            assertEquals(409, investigationRequest(base, path + "reserve", INVESTIGATOR, second.lease(), null).statusCode());

            db.sql("UPDATE investigation_turn SET sent_at=clock_timestamp()-interval '66 seconds'").update();
            var reserved = investigationRequest(base, path + "reserve", INVESTIGATOR, second.lease(), null);
            assertEquals(200, reserved.statusCode(), reserved.body());
            var ticket = FailureEvent.JSON.readValue(reserved.body(), InvestigationContract.Ticket.class);
            var decision = new InvestigationContract.Decision(ticket.ticket(), InvestigationContract.ModelOutcome.SUCCESS,
                    new InvestigationContract.Action(InvestigationContract.Tool.INCIDENT, FailureEvent.JSON.readTree("{}")), 100, 20, null);
            assertEquals(204, investigationRequest(base, path + "record", INVESTIGATOR, second.lease(), decision).statusCode());
            assertEquals(204, investigationRequest(base, path + "record", INVESTIGATOR, second.lease(), decision).statusCode());
            db.sql("UPDATE investigation_job SET lease_until=clock_timestamp()-interval '1 second'").update();
            var python = java.nio.file.Path.of(System.getenv("COMPONENT11_WORKFLOW_TEST")).resolveSibling("investigation_managed_fake.py");
            var process = new ProcessBuilder(System.getenv("COMPONENT11_PYTHON"), python.toString()).redirectErrorStream(true);
            process.environment().put("INCIDENT_INVESTIGATION_URL", base.replace("/internal/v1/investigation/", ""));
            process.environment().put("INCIDENT_INVESTIGATION_WORKER_TOKEN", INVESTIGATOR);
            process.environment().remove("OPENAI_API_KEY");
            runOfflineWorkflow(process);
            assertEquals("COMPLETED", db.sql("SELECT state FROM investigation_job").query(String.class).single());
            assertEquals(1, db.sql("SELECT count(*) FROM investigation_evidence_request").query(Integer.class).single());
            assertEquals(1, db.sql("SELECT count(*) FROM investigation_turn WHERE settled_at IS NULL").query(Integer.class).single());
            assertEquals(1, db.sql("SELECT count(*) FROM investigation_turn WHERE action->>'tool'='INCIDENT'").query(Integer.class).single());
            assertEquals(0, db.sql("SELECT count(*) FROM repair_job").query(Integer.class).single());
            assertEquals(401, investigationRequest(base, path + "status", INVESTIGATOR, null, null).statusCode());
            var status = investigationRequest(base, path + "status", INVESTIGATION_OPERATOR, null, null);
            assertEquals(200, status.statusCode());
            assertTrue(status.body().contains("expected form locator"));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"EXPIRED,RECOVERY_LIMIT", "ABSTAINED,",
            "BLOCKED,CONTEXT_LIMIT", "BLOCKED,WORKER_LIMIT", "BLOCKED,PROVIDER_FAILED",
            "BLOCKED,PROVIDER_FAILED_UNKNOWN"})
    void terminalInvestigationRetryCreatesIdempotentAttemptWithSameEvidenceAndZeroOfflineReservation(
            String terminalState, String terminalReason, @org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        boolean providerFailure = "PROVIDER_FAILED".equals(terminalReason)
                || "PROVIDER_FAILED_UNKNOWN".equals(terminalReason);
        try (var snapshot=repairSnapshots(); var app=investigationApp(root,snapshot,280000,false,true)) {
            activate("bank",0,"r1",A);
            db.sql("UPDATE script_activation SET activated_at=clock_timestamp()-interval '1 minute'").update();
            acceptInvestigationCapture(app, snapshot);
            UUID diagnosis=db.sql("SELECT job_id FROM diagnosis_job").query(UUID.class).single();
            await(()->"COMPLETED".equals(diagnosisValue(diagnosis,"state")));
            String base=repairUrl(app).replace("/repair/","/investigation/");
            var originalResponse=investigationRequest(base,"admit/"+diagnosis,INVESTIGATION_OPERATOR,null,null);
            assertEquals(200,originalResponse.statusCode(),originalResponse.body());
            UUID original=FailureEvent.JSON.readValue(originalResponse.body(),InvestigationQueue.Admission.class).job();
            String priorResult = providerFailure ? "{\"providerFailureFixture\":\"preserved original result\"}"
                    : terminalState.equals("ABSTAINED")
                    ? "{\"disposition\":\"ABSTAIN\",\"facts\":[],\"hypotheses\":[],"
                        + "\"unresolved\":[\"Persisted abstention before retry\"],\"plan\":[]}"
                    : "{\"terminalFixture\":\"expired result remains immutable\"}";
            if (!providerFailure)
                db.sql("UPDATE investigation_job SET state=:state,reason=:reason,fence=5,result=CAST(:result AS jsonb) WHERE job_id=:id")
                        .param("state",terminalState).param("reason",terminalReason==null||terminalReason.isBlank()?null:terminalReason)
                        .param("result",priorResult).param("id",original).update();
            if ("WORKER_LIMIT".equals(terminalReason)) {
                for (int step=1; step<=7; step++) {
                    var action=FailureEvent.JSON.readTree("{\"tool\":\"INCIDENT\",\"arguments\":{}}");
                    var receipt=FailureEvent.JSON.readTree("{\"id\":\""+UUID.randomUUID()+"\",\"status\":\"OK\",\"data\":{}}");
                    db.sql("""
                            INSERT INTO investigation_turn(job_id,fence,step,cost_micro,settled_at,outcome,
                                input_used,output_used,action,receipt)
                            VALUES (:job,5,:step,0,clock_timestamp(),'SUCCESS',100,20,CAST(:action AS jsonb),CAST(:receipt AS jsonb))
                            """).param("job",original).param("step",step)
                            .param("action",action.toString()).param("receipt",receipt.toString()).update();
                }
            }
            if (providerFailure) {
                var claim = claimInvestigation(base);
                var reserved = investigationRequest(base, original + "/reserve", INVESTIGATOR, claim.lease(), null);
                assertEquals(200, reserved.statusCode(), reserved.body());
                var ticket = FailureEvent.JSON.readValue(reserved.body(), InvestigationContract.Ticket.class);
                var decision = new InvestigationContract.Decision(ticket.ticket(), InvestigationContract.ModelOutcome.PROVIDER_FAILED,
                        null, null, null, "PROVIDER_FAILED".equals(terminalReason)
                                ? InvestigationContract.Diagnostic.PROVIDER_PERMISSION
                                : InvestigationContract.Diagnostic.PROVIDER_HTTP_TERMINAL,
                        "PROVIDER_FAILED".equals(terminalReason) ? 403 : null);
                assertEquals(204, investigationRequest(base, original + "/record", INVESTIGATOR,
                        claim.lease(), decision).statusCode());
                assertEquals("PROVIDER_FAILED", db.sql("SELECT reason FROM investigation_job WHERE job_id=:id")
                        .param("id",original).query(String.class).single());
                assertEquals("PROVIDER_FAILED".equals(terminalReason) ? "PROVIDER_PERMISSION" : "PROVIDER_HTTP_TERMINAL",
                        db.sql("SELECT diagnostic FROM investigation_turn WHERE job_id=:id")
                        .param("id",original).query(String.class).single());
                assertEquals("PROVIDER_FAILED".equals(terminalReason) ? 403 : null,
                        db.sql("SELECT provider_status FROM investigation_turn WHERE job_id=:id")
                                .param("id",original).query(Integer.class).optional().orElse(null));
            }
            String storedResult = db.sql("SELECT result::text FROM investigation_job WHERE job_id=:id")
                    .param("id",original).query(String.class).optional().orElse(null);

            UUID requestA=UUID.randomUUID(), requestB=UUID.randomUUID();
            assertEquals(401,investigationRequest(base,"retry/"+original,INVESTIGATOR,null,
                    new InvestigationController.Retry(requestA, true)).statusCode());
            if (providerFailure)
                assertEquals(409,investigationRequest(base,"retry/"+original,INVESTIGATION_OPERATOR,null,
                        new InvestigationController.Retry(UUID.randomUUID(), false)).statusCode(),
                        "A settled provider failure still needs an explicit operator readiness assertion");
            java.net.http.HttpResponse<String> retriedA, retriedB;
            var ready = new CountDownLatch(1);
            try (var callers = Executors.newFixedThreadPool(2)) {
                var first = callers.submit(() -> {
                    ready.await();
                    return investigationRequest(base,"retry/"+original,INVESTIGATION_OPERATOR,null,
                            new InvestigationController.Retry(requestA, providerFailure));
                });
                var second = callers.submit(() -> {
                    ready.await();
                    return investigationRequest(base,"retry/"+original,INVESTIGATION_OPERATOR,null,
                            new InvestigationController.Retry(requestB, providerFailure));
                });
                ready.countDown();
                retriedA = first.get(8, TimeUnit.SECONDS);
                retriedB = second.get(8, TimeUnit.SECONDS);
            }
            assertTrue((retriedA.statusCode()==200 && retriedB.statusCode()==409)
                    || (retriedA.statusCode()==409 && retriedB.statusCode()==200),
                    retriedA.statusCode()+" / "+retriedB.statusCode());
            var retried = retriedA.statusCode()==200 ? retriedA : retriedB;
            UUID request = retriedA.statusCode()==200 ? requestA : requestB;
            var repeated=investigationRequest(base,"retry/"+original,INVESTIGATION_OPERATOR,null,
                    new InvestigationController.Retry(request, providerFailure));
            assertEquals(200,repeated.statusCode(),repeated.body());
            assertEquals(retried.body(),repeated.body());
            var admitted = FailureEvent.JSON.readValue(retried.body(),InvestigationQueue.Admission.class);
            UUID attempt = admitted.job();
            assertNotEquals(original,attempt);
            assertTrue(admitted.operationalId().matches("INV[0-9]{9,19}"));
            assertNotEquals(admitted.operationalId(),db.sql("SELECT operational_id FROM investigation_job WHERE job_id=:job")
                    .param("job",original).query(String.class).single());
            UUID otherRequest = request.equals(requestA) ? requestB : requestA;
            assertEquals(409,investigationRequest(base,"retry/"+original,INVESTIGATION_OPERATOR,null,
                    new InvestigationController.Retry(otherRequest, providerFailure)).statusCode());
            assertEquals(terminalState,db.sql("SELECT state FROM investigation_job WHERE job_id=:id").param("id",original).query(String.class).single());
            assertEquals(storedResult,db.sql("SELECT result::text FROM investigation_job WHERE job_id=:id")
                    .param("id",original).query(String.class).optional().orElse(null));
            assertEquals("QUEUED",db.sql("SELECT state FROM investigation_job WHERE job_id=:id").param("id",attempt).query(String.class).single());
            assertTrue(db.sql("SELECT old.pin=new.pin FROM investigation_job old JOIN investigation_job new ON new.retry_of=old.job_id WHERE old.job_id=:id")
                    .param("id",original).query(Boolean.class).single());

            // Retry the latest successor to prove a linear, multi-generation lineage.
            db.sql("UPDATE investigation_job SET state='BLOCKED',reason='CONTEXT_LIMIT',result=NULL WHERE job_id=:id")
                    .param("id",attempt).update();
            UUID requestC=UUID.randomUUID();
            var thirdResponse=investigationRequest(base,"retry/"+attempt,INVESTIGATION_OPERATOR,null,
                    new InvestigationController.Retry(requestC));
            assertEquals(200,thirdResponse.statusCode(),thirdResponse.body());
            var successor = FailureEvent.JSON.readValue(thirdResponse.body(),InvestigationQueue.Admission.class);
            UUID third = successor.job();
            assertNotEquals(attempt,third);
            assertNotEquals(admitted.operationalId(),successor.operationalId());
            assertEquals(200,investigationRequest(base,"retry/"+attempt,INVESTIGATION_OPERATOR,null,
                    new InvestigationController.Retry(requestC)).statusCode());
            assertEquals(409,investigationRequest(base,"retry/"+attempt,INVESTIGATION_OPERATOR,null,
                    new InvestigationController.Retry(UUID.randomUUID())).statusCode());
            assertEquals(409,investigationRequest(base,"retry/"+original,INVESTIGATION_OPERATOR,null,
                    new InvestigationController.Retry(UUID.randomUUID())).statusCode());
            assertEquals(terminalState,db.sql("SELECT state FROM investigation_job WHERE job_id=:id").param("id",original).query(String.class).single());
            assertEquals(storedResult,db.sql("SELECT result::text FROM investigation_job WHERE job_id=:id")
                    .param("id",original).query(String.class).optional().orElse(null));
            assertEquals("BLOCKED",db.sql("SELECT state FROM investigation_job WHERE job_id=:id").param("id",attempt).query(String.class).single());
            assertEquals("CONTEXT_LIMIT",db.sql("SELECT reason FROM investigation_job WHERE job_id=:id").param("id",attempt).query(String.class).single());
            assertEquals("QUEUED",db.sql("SELECT state FROM investigation_job WHERE job_id=:id").param("id",third).query(String.class).single());
            assertEquals(2,db.sql("WITH RECURSIVE lineage(job_id,retry_of,depth) AS (SELECT job_id,retry_of,0 FROM investigation_job WHERE job_id=:root UNION ALL SELECT child.job_id,child.retry_of,lineage.depth+1 FROM investigation_job child JOIN lineage ON child.retry_of=lineage.job_id) SELECT max(depth) FROM lineage")
                    .param("root",original).query(Integer.class).single());
            assertTrue(db.sql("SELECT old.pin=new.pin FROM investigation_job old JOIN investigation_job new ON new.retry_of=old.job_id WHERE old.job_id=:id")
                    .param("id",attempt).query(Boolean.class).single());

            var claim=claimInvestigation(base);
            assertEquals(third,claim.job());
            var reserve=investigationRequest(base,third+"/reserve",INVESTIGATOR,claim.lease(),null);
            assertEquals(200,reserve.statusCode(),reserve.body());
            assertEquals(0,db.sql("SELECT cost_micro FROM investigation_turn WHERE job_id=:id").param("id",third).query(Integer.class).single());
        }
    }

    @Test void investigationCannotSpendPastBudgetOrReuseEvidenceAfterIncidentCloses(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        try (var snapshot = repairSnapshots(); var app = investigationApp(root, snapshot, 24000)) {
            activate("bank", 0, "r1", A);
            db.sql("UPDATE script_activation SET activated_at=clock_timestamp()-interval '1 minute'").update();
            acceptInvestigationCapture(app, snapshot);
            UUID diagnosis = db.sql("SELECT job_id FROM diagnosis_job").query(UUID.class).single();
            await(() -> "COMPLETED".equals(diagnosisValue(diagnosis, "state")));
            String base = repairUrl(app).replace("/repair/", "/investigation/");
            assertEquals(200, investigationRequest(base, "admit/" + diagnosis, INVESTIGATION_OPERATOR, null, null).statusCode());
            var claim = claimInvestigation(base);
            String path = claim.job() + "/";
            var reserved = investigationRequest(base, path + "reserve", INVESTIGATOR, claim.lease(), null);
            assertEquals(200, reserved.statusCode(), reserved.body());
            var ticket = FailureEvent.JSON.readValue(reserved.body(), InvestigationContract.Ticket.class);
            var decision = new InvestigationContract.Decision(ticket.ticket(), InvestigationContract.ModelOutcome.SUCCESS,
                    new InvestigationContract.Action(InvestigationContract.Tool.SNAPSHOT,
                            FailureEvent.JSON.readTree("{\"id\":\"anchor\",\"offset\":0}")), 100, 20, null);
            assertEquals(204, investigationRequest(base, path + "record", INVESTIGATOR, claim.lease(), decision).statusCode());
            snapshot.corruptFailure = true;
            var advance = new InvestigationContract.Advance(ticket.ticket());
            var corrupt = investigationRequest(base, path + "advance", INVESTIGATOR, claim.lease(), advance);
            assertEquals(200, corrupt.statusCode(), corrupt.body());
            assertEquals("CORRUPT", FailureEvent.JSON.readTree(corrupt.body()).path("status").asText());
            snapshot.corruptFailure = false;
            assertEquals(corrupt.body(), investigationRequest(base, path + "advance", INVESTIGATOR, claim.lease(), advance).body());
            assertEquals(429, investigationRequest(base, path + "reserve", INVESTIGATOR, claim.lease(), null).statusCode());
            assertEquals(24000, db.sql("SELECT sum(cost_micro) FROM investigation_turn").query(Integer.class).single());

            UUID incident = db.sql("SELECT incident_id FROM incident").query(UUID.class).single();
            assertTrue(ledger.resolve(incident));
            assertEquals(409, investigationRequest(base, path + "advance", INVESTIGATOR, claim.lease(), advance).statusCode());
        }
    }

    @Test void investigationPersistsCorrectionsAcrossFencesAndStopsAfterTwoAttempts(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        try (var snapshot = repairSnapshots(); var app = investigationApp(root, snapshot, 120000)) {
            activate("bank", 0, "r1", A);
            db.sql("UPDATE script_activation SET activated_at=clock_timestamp()-interval '1 minute'").update();
            acceptInvestigationCapture(app, snapshot);
            UUID diagnosis = db.sql("SELECT job_id FROM diagnosis_job").query(UUID.class).single();
            await(() -> "COMPLETED".equals(diagnosisValue(diagnosis, "state")));
            String base = repairUrl(app).replace("/repair/", "/investigation/");
            assertEquals(200, investigationRequest(base, "admit/" + diagnosis, INVESTIGATION_OPERATOR, null, null).statusCode());
            var first = claimInvestigation(base);
            String path = first.job() + "/";
            var accepted = reserveInvestigation(base, first);
            var initial = new InvestigationContract.Decision(accepted.ticket(), InvestigationContract.ModelOutcome.SUCCESS,
                    new InvestigationContract.Action(InvestigationContract.Tool.INCIDENT,
                            FailureEvent.JSON.readTree("{}")), 300, 50, null);
            assertEquals(204, investigationRequest(base, path + "record", INVESTIGATOR, first.lease(), initial).statusCode());
            var advance = new InvestigationContract.Advance(accepted.ticket());
            var originalReceipt = investigationRequest(base, path + "advance", INVESTIGATOR, first.lease(), advance);
            assertEquals(200, originalReceipt.statusCode());

            var ticket = reserveInvestigation(base, first);
            var bad = invalidInvestigationFindings(ticket);
            var rejected = investigationRequest(base, path + "record", INVESTIGATOR, first.lease(), bad);
            assertEquals(200, rejected.statusCode(), rejected.body());
            var correction = FailureEvent.JSON.readValue(rejected.body(), InvestigationContract.Rejection.class);
            assertEquals(InvestigationContract.Diagnostic.FINDINGS_REFERENCE_INVALID, correction.diagnostic());
            assertEquals(2, correction.correction().remainingAttempts());
            assertEquals(rejected.body(), investigationRequest(base, path + "record", INVESTIGATOR, first.lease(), bad).body());
            assertEquals(409, investigationRequest(base, path + "advance", INVESTIGATOR, first.lease(),
                    new InvestigationContract.Advance(ticket.ticket())).statusCode());

            db.sql("UPDATE investigation_job SET lease_until=clock_timestamp()-interval '1 second'").update();
            var recovered = claimInvestigation(base);
            assertEquals(correction.correction(), recovered.correction());
            assertEquals(2, recovered.lastStep());
            assertEquals(List.of("e1"), recovered.turns().stream().map(t -> t.receipt().id()).toList());
            assertEquals(409, investigationRequest(base, path + "reserve", INVESTIGATOR, first.lease(), null).statusCode());
            assertEquals(409, investigationRequest(base, path + "record", INVESTIGATOR, first.lease(), bad).statusCode());
            var replay = investigationRequest(base, path + "advance", INVESTIGATOR, recovered.lease(), advance);
            assertEquals(200, replay.statusCode());
            assertEquals(FailureEvent.JSON.readTree(originalReceipt.body()), FailureEvent.JSON.readTree(replay.body()));

            for (int remaining : List.of(1, 0)) {
                var attempt = reserveInvestigation(base, recovered);
                var response = investigationRequest(base, path + "record", INVESTIGATOR, recovered.lease(),
                        invalidInvestigationFindings(attempt));
                assertEquals(200, response.statusCode(), response.body());
                var result = FailureEvent.JSON.readValue(response.body(), InvestigationContract.Rejection.class);
                if (remaining == 0) assertNull(result.correction());
                else assertEquals(remaining, result.correction().remainingAttempts());
            }
            assertEquals(409, investigationRequest(base, path + "reserve", INVESTIGATOR, recovered.lease(), null).statusCode());
            var status = FailureEvent.JSON.readTree(
                    investigationRequest(base, path + "status", INVESTIGATION_OPERATOR, null, null).body());
            assertEquals("CORRECTION_EXHAUSTED", status.path("reason").asText());
            assertEquals("FINDINGS_REFERENCE_INVALID", status.path("diagnostic").asText());
            assertEquals(3, db.sql("""
                    SELECT count(*) FROM investigation_turn WHERE settled_at IS NOT NULL AND action IS NULL AND receipt IS NULL
                        AND input_used=300 AND output_used=50 AND cost_micro=24000 AND outcome='CORRECTABLE_OUTPUT'
                    """).query(Integer.class).single());
            assertEquals(96000, db.sql("SELECT sum(cost_micro) FROM investigation_turn").query(Integer.class).single());
        }
    }

    private static InvestigationContract.Ticket reserveInvestigation(String base, InvestigationContract.Claim claim)
            throws Exception {
        var reply = investigationRequest(base, claim.job() + "/reserve", INVESTIGATOR, claim.lease(), null);
        assertEquals(200, reply.statusCode(), reply.body());
        return FailureEvent.JSON.readValue(reply.body(), InvestigationContract.Ticket.class);
    }

    private static InvestigationContract.Decision invalidInvestigationFindings(InvestigationContract.Ticket ticket) {
        return new InvestigationContract.Decision(ticket.ticket(), InvestigationContract.ModelOutcome.SUCCESS,
                new InvestigationContract.Action(InvestigationContract.Tool.SUBMIT_FINDINGS,
                        FailureEvent.JSON.readTree("""
                                {"disposition":"ABSTAIN","facts":[{"statement":"Synthetic finding","evidence":["e9"]}],
                                 "hypotheses":[],"unresolved":["What happened?"],"plan":[]}
                                """)), 300, 50, null);
    }

    @Test void investigationChargesALostCorrectionAndCanAcceptAGroundedAbstention(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        try (var snapshot = repairSnapshots(); var app = investigationApp(root, snapshot, 120000)) {
            activate("bank", 0, "r1", A);
            db.sql("UPDATE script_activation SET activated_at=clock_timestamp()-interval '1 minute'").update();
            acceptInvestigationCapture(app, snapshot);
            UUID diagnosis = db.sql("SELECT job_id FROM diagnosis_job").query(UUID.class).single();
            await(() -> "COMPLETED".equals(diagnosisValue(diagnosis, "state")));
            String base = repairUrl(app).replace("/repair/", "/investigation/");
            assertEquals(200, investigationRequest(base, "admit/" + diagnosis, INVESTIGATION_OPERATOR, null, null).statusCode());
            var original = claimInvestigation(base);
            String path = original.job() + "/";
            var early = reserveInvestigation(base, original);
            var premature = new InvestigationContract.Decision(early.ticket(), InvestigationContract.ModelOutcome.SUCCESS,
                    new InvestigationContract.Action(InvestigationContract.Tool.SUBMIT_FINDINGS,
                            FailureEvent.JSON.readTree("""
                                    {"disposition":"ABSTAIN","facts":[],"hypotheses":[],
                                     "unresolved":["Did navigation finish?"],"plan":[]}
                                    """)), 300, 50, null);
            var rejection = investigationRequest(base, path + "record", INVESTIGATOR, original.lease(), premature);
            assertEquals(200, rejection.statusCode());
            assertEquals("INVESTIGATION_RUNTIME_PENDING",
                    FailureEvent.JSON.readTree(rejection.body()).path("diagnostic").asText());
            var context = reserveInvestigation(base, original);
            var originalDecision = new InvestigationContract.Decision(context.ticket(), InvestigationContract.ModelOutcome.SUCCESS,
                    new InvestigationContract.Action(InvestigationContract.Tool.OBSERVATIONS,
                            FailureEvent.JSON.readTree("{}")), 300, 50, null);
            assertEquals(204, investigationRequest(base, path + "record", INVESTIGATOR, original.lease(),
                    originalDecision).statusCode());
            assertEquals(200, investigationRequest(base, path + "advance", INVESTIGATOR, original.lease(),
                    new InvestigationContract.Advance(context.ticket())).statusCode());
            var bad = invalidInvestigationFindings(reserveInvestigation(base, original));
            assertEquals(200, investigationRequest(base, path + "record", INVESTIGATOR, original.lease(), bad).statusCode());
            var lost = reserveInvestigation(base, original);

            db.sql("UPDATE investigation_job SET lease_until=clock_timestamp()-interval '1 second'").update();
            var recovered = claimInvestigation(base);
            assertEquals(4, recovered.lastStep());
            assertEquals(1, recovered.correction().remainingAttempts());
            assertEquals(409, investigationRequest(base, path + "reserve", INVESTIGATOR, recovered.lease(), null).statusCode());
            db.sql("UPDATE investigation_turn SET sent_at=clock_timestamp()-interval '66 seconds' WHERE ticket=:ticket")
                    .param("ticket", lost.ticket()).update();
            var remaining = reserveInvestigation(base, recovered);
            var abstain = new InvestigationContract.Decision(remaining.ticket(), InvestigationContract.ModelOutcome.SUCCESS,
                    new InvestigationContract.Action(InvestigationContract.Tool.SUBMIT_FINDINGS,
                            FailureEvent.JSON.readTree("""
                                    {"disposition":"ABSTAIN","facts":[{"statement":"Observation availability was checked.",
                                     "evidence":["e2"]}],"hypotheses":[],"unresolved":["Did the post-submit transition occur?"],"plan":[]}
                                    """)), 300, 50, null);
            assertEquals(204, investigationRequest(base, path + "record", INVESTIGATOR, recovered.lease(), abstain).statusCode());
            assertEquals(200, investigationRequest(base, path + "advance", INVESTIGATOR, recovered.lease(),
                    new InvestigationContract.Advance(remaining.ticket())).statusCode());
            var status = FailureEvent.JSON.readTree(
                    investigationRequest(base, path + "status", INVESTIGATION_OPERATOR, null, null).body());
            assertEquals("ABSTAINED", status.path("state").asText());
            assertTrue(status.path("result").path("plan").isEmpty());
            assertEquals(1, db.sql("SELECT count(*) FROM investigation_turn WHERE settled_at IS NULL").query(Integer.class).single());
            assertEquals(120000, db.sql("SELECT sum(cost_micro) FROM investigation_turn").query(Integer.class).single());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"selector", "transport", "codingretry", "removed-tool", "truncated", "provider-retryable", "multi", "behavior", "abstain", "sdk", "foreign", "forged", "api-tool", "outside-range", "test-edit"})
    @EnabledIfEnvironmentVariable(named = "COMPONENT11_PYTHON", matches = ".+")
    void javaRepairProducesOnlyFencedAndApplicableCandidates(String scenario,
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        String selectedScenario = System.getenv("C113_TEST_CASE_FILTER");
        org.junit.jupiter.api.Assumptions.assumeTrue(selectedScenario == null || selectedScenario.equals(scenario),
                "Skipped by focused coding scenario filter");
        String bank = "src/main/java/Bank.java";
        var sources = new java.util.LinkedHashMap<String, String>();
        sources.put("bank-script-api/src/main/java/BankScript.java", "interface BankScript { int[] nextPage(); }\n");
        String html = "<body><form id=\"replacement-form\"></form></body>";
        String oracle = "if (!Bank.form().equals(\"#replacement-form\")) throw new AssertionError();";
        sources.put(bank, "class Bank {\n    static String form() { return \"#previous-form\"; }\n}");
        switch (scenario) {
            case "multi" -> {
                sources.put(bank, "class Bank {\n    static String input() { return \"#account-old\"; }\n}\n");
                sources.put("src/main/java/Names.java",
                        "class Names {\n    static String confirm() { return \"#confirm-old\"; }\n}\n");
                sources.put("src/test/java/BankCheck.java",
                        "class BankCheck {\n    static String expected() { return \"#confirm-current\"; }\n}\n");
                html = "<body><input id=\"account-current\"><button id=\"confirm-current\">OK</button></body>";
                oracle = """
                        if (!Bank.input().equals("#account-current") || !Names.confirm().equals("#confirm-current")
                                || !BankCheck.expected().equals(Names.confirm())) throw new AssertionError();
                        """;
            }
            case "behavior" -> {
                sources.put(bank, """
                        class Bank {
                            static int total(BankScript pages) {
                                int[] page = pages.nextPage();
                                return page == null ? 0 : page[0];
                            }
                        }
                        """);
                html = "<body><table><tr><td>1</td></tr></table><button id=\"next-page\">Next</button></body>";
                oracle = """
                        var pages = java.util.Arrays.asList(new int[] {2, 5}, new int[] {8}, new int[0], new int[] {1, 3}).iterator();
                        if (Bank.total(() -> pages.hasNext() ? pages.next() : null) != 19
                                || Bank.total(() -> null) != 0) throw new AssertionError();
                        """;
            }
            case "abstain" -> html = "<body><div></div></body>";
            case "test-edit" -> sources.put("src/test/java/BankCheck.java",
                    "class BankCheck {\n    static String expected() { return \"#replacement-form\"; }\n}\n");
            case "foreign" -> sources.put("incident-manager/src/main/java/Foreign.java", "class Foreign {}\n");
        }
        if (scenario.equals("selector")) html = html.replace("</form>",
                "<input name=\"ngwi-alias-" + "a".repeat(32) + "\"></form>");
        boolean pagination = scenario.equals("behavior");
        try (var snapshot = new EvidenceFixture(now(), "<body><div></div></body>", html,
                     pagination ? BankOperation.GET_TRANSACTIONS : BankOperation.LOGIN,
                     pagination ? PageRole.TRANSACTIONS : PageRole.LOGIN_FORM);
             var app = investigationApp(root, snapshot, 900000, sources, true)) {
            var trustedSelectors = new java.util.HashSet<>(List.of("replacement-form", "account-current", "confirm-current"));
            if (List.of("selector", "transport", "codingretry", "multi").contains(scenario)) {
                assertTrue(DomSanitizer.verifiesSelectorPolicy(snapshot.failureHtml, trustedSelectors));
                snapshot.selectorPolicy = DomSanitizer.SELECTOR_POLICY_V1;
            }
            activate("bank", 0, "r1", A);
            db.sql("UPDATE script_activation SET activated_at=CAST(:observed AS timestamptz)-interval '1 minute'")
                    .param("observed", snapshot.failure.observedAt().toString()).update();
            acceptInvestigationCapture(app, snapshot);
            UUID diagnosis = db.sql("SELECT job_id FROM diagnosis_job").query(UUID.class).single();
            await(() -> "COMPLETED".equals(diagnosisValue(diagnosis, "state")));
            String base = repairUrl(app).replace("/repair/", "/investigation/");
            var admitted = investigationRequest(base, "admit/" + diagnosis, INVESTIGATION_OPERATOR, null, null);
            if (pagination) {
                assertEquals(409, admitted.statusCode(), "Unverified pagination must not enter the repair workflow");
                assertEquals(0, db.sql("SELECT count(*) FROM investigation_turn").query(Integer.class).single());
                return;
            }
            assertEquals("READY", diagnosisValue(diagnosis, "preparation_status"),
                    () -> diagnosisValue(diagnosis, "result->>'finding'"));
            assertEquals(200, admitted.statusCode(), admitted.body());
            UUID parent = FailureEvent.JSON.readValue(admitted.body(), InvestigationQueue.Admission.class).job();
            var claim = claimInvestigation(base);
            assertEquals(409, investigationRequest(base, "java-repair/admit/" + parent,
                    INVESTIGATION_OPERATOR, null, null).statusCode());
            var context = investigationAction(base, claim, "INCIDENT", "{}");
            String script = "";
            for (var file : context.path("data").path("sourceFiles")) {
                if (file.path("path").asText().equals(bank)) script = file.path("id").asText();
            }
            var runtime = investigationAction(base, claim, "RUN_EVIDENCE", "{\"offset\":0}");
            assertEquals("OK", runtime.path("status").asText());
            investigationAction(base, claim, "READ_SOURCE", "{\"file\":\"" + script + "\",\"first\":2,\"last\":2}");
            String ref = "{\"file\":\"" + script + "\",\"first\":2,\"last\":2,\"evidence\":\"e3\"}";
            var references = new java.util.ArrayList<>(List.of(ref));
            if (scenario.equals("multi")) {
                for (var file : context.path("data").path("sourceFiles")) {
                    String path = file.path("path").asText();
                    if (!(path.endsWith("/Names.java") || path.endsWith("/BankCheck.java"))) continue;
                    String handle = file.path("id").asText();
                    var read = investigationAction(base, claim, "READ_SOURCE", "{\"file\":\"" + handle
                            + "\",\"first\":2,\"last\":2}");
                    references.add("{\"file\":\"" + handle + "\",\"first\":2,\"last\":2,\"evidence\":\""
                            + read.path("id").asText() + "\"}");
                }
            }
            investigationAction(base, claim, "SNAPSHOT", "{\"id\":\"anchor\",\"offset\":0}");
            investigationAction(base, claim, "SNAPSHOT", "{\"id\":\"baseline\",\"offset\":0}");
            String citations = String.join(",", references);
            investigationAction(base, claim, "SUBMIT_FINDINGS", """
                    {"disposition":"FINDINGS","facts":[{"statement":"The recorded operation failed.","evidence":["e2"]}],
                    "hypotheses":[{"cause":"The prior Java behavior does not match the failing operation.",
                    "impact":"The operation stops or returns incomplete results.","evidence":["e2"],"counterEvidence":[],
                    "source":[%s]}],"unresolved":[],
                    "plan":[{"change":"Adjust the affected Java to match the verified operation.",
                    "test":"Verify the operation against an independent synthetic fixture.","source":[%s]}]}
                    """.formatted(citations, citations));

            String admitRepair = "java-repair/admit/" + parent;
            assertEquals(401, investigationRequest(base, admitRepair, INVESTIGATOR, null, null).statusCode());
            var repair = investigationRequest(base, admitRepair, INVESTIGATION_OPERATOR, null, null);
            assertEquals(200, repair.statusCode(), repair.body());
            UUID job = FailureEvent.JSON.readValue(repair.body(), InvestigationQueue.Admission.class).job();
            assertEquals(repair.body(), investigationRequest(base, admitRepair, INVESTIGATION_OPERATOR, null, null).body());
            assertEquals(204, investigationRequest(base, "claim", INVESTIGATOR, null, null).statusCode());

            var python = java.nio.file.Path.of(System.getenv("COMPONENT11_WORKFLOW_TEST"))
                    .resolveSibling("java_repair_managed_fake.py");
            var process = new ProcessBuilder(System.getenv("COMPONENT11_PYTHON"), python.toString()).redirectErrorStream(true);
            process.environment().put("INCIDENT_INVESTIGATION_URL", base.replace("/internal/v1/investigation/", ""));
            process.environment().put("INCIDENT_INVESTIGATION_WORKER_TOKEN", INVESTIGATOR);
            process.environment().put("C113_TEST_CASE", scenario);
            process.environment().remove("OPENAI_API_KEY");
            process.environment().remove("C113_TEST_PHASE");
            if (scenario.equals("selector")) {
                process.environment().put("C113_TEST_PHASE", "interrupt");
                runOfflineWorkflow(process);
                var lease = db.sql("SELECT claim_key,fence FROM investigation_job WHERE job_id=:id").param("id", job)
                        .query((r, n) -> new InvestigationContract.Lease(r.getObject(1, UUID.class), r.getLong(2))).single();
                var ticket = db.sql("SELECT ticket FROM investigation_turn WHERE job_id=:id AND receipt IS NULL")
                        .param("id", job).query(UUID.class).single();
                db.sql("UPDATE investigation_job SET lease_until=clock_timestamp()-interval '1 second' WHERE job_id=:id")
                        .param("id", job).update();
                assertEquals(409, investigationRequest(base, job + "/advance", INVESTIGATOR, lease,
                        new InvestigationContract.Advance(ticket)).statusCode());
                process.environment().put("C113_TEST_PHASE", "recover");
            }
            String historicalReceipt = null;
            if (scenario.equals("transport") || scenario.equals("api-tool")) {
                var claimed = investigationRequest(base, "java-repair/claim", INVESTIGATOR, null, null);
                assertEquals(200, claimed.statusCode(), claimed.body());
                var wireClaim = FailureEvent.JSON.readTree(claimed.body());
                var coding = FailureEvent.JSON.treeToValue(wireClaim.path("claim"), InvestigationContract.Claim.class);
                var task = CodingTaskPackage.decode(wireClaim.path("repair").path("taskPackage").toString());
                var binding = new InvestigationQueue.RequestBinding(task.packageDigest(),
                        "b".repeat(64), 4000);
                assertEquals(400, investigationRequest(base, job + "/reserve", INVESTIGATOR, coding.lease(), null).statusCode());
                var reserved = investigationRequest(base, job + "/reserve", INVESTIGATOR, coding.lease(), binding);
                assertEquals(200, reserved.statusCode(), reserved.body());
                var ticket = FailureEvent.JSON.readValue(reserved.body(), InvestigationContract.Ticket.class).ticket();
                var second = investigationRequest(base, job + "/reserve", INVESTIGATOR, coding.lease(), null);
                assertEquals(429, second.statusCode(), second.body());
                if (scenario.equals("api-tool")) {
                    var action = new InvestigationContract.Action(InvestigationContract.Tool.READ_SOURCE,
                            FailureEvent.JSON.readTree("{\"file\":\"" + script + "\",\"first\":2,\"last\":2}"));
                    var record = investigationRequest(base, job + "/record", INVESTIGATOR, coding.lease(),
                            new InvestigationContract.Decision(ticket, InvestigationContract.ModelOutcome.SUCCESS,
                                    action, 200, 30, null));
                    assertEquals(200, record.statusCode());
                    assertTrue(FailureEvent.JSON.readTree(record.body()).path("correction").isNull());
                } else {
                    // Represent a previously committed legacy batch whose HTTP response was lost.
                    // The new worker can read it on reclaim but cannot execute it or reserve another turn.
                    var children = java.util.stream.IntStream.range(0, 3)
                            .mapToObj(i -> Map.of("tool", "SNAPSHOT", "status", "OK", "arguments", Map.of("offset", i),
                                    "sourceRanges", List.of(), "data", Map.of("sanitizedHtml", "x".repeat(3000))))
                            .toList();
                    historicalReceipt = FailureEvent.JSON.writeValueAsString(Map.of("id", "e1", "status", "OK",
                            "sourceRanges", List.of(), "data", Map.of("results", children)));
                    assertTrue(historicalReceipt.getBytes(StandardCharsets.UTF_8).length > 8192);
                    db.sql("""
                            UPDATE investigation_turn SET settled_at=clock_timestamp(),outcome='SUCCESS',
                                action='{"tool":"REQUEST_REPAIR_EVIDENCE","arguments":{}}',
                                receipt=CAST(:receipt AS jsonb) WHERE ticket=:ticket
                            """).param("receipt", historicalReceipt).param("ticket", ticket).update();
                    db.sql("UPDATE investigation_job SET lease_until=clock_timestamp()-interval '1 second' WHERE job_id=:id")
                            .param("id", job).update();
                    process.environment().put("C113_TEST_PHASE", "legacy-recover");
                    runOfflineWorkflow(process);
                }
            } else runOfflineWorkflow(process);
            var status = FailureEvent.JSON.readTree(investigationRequest(base, job + "/status",
                    INVESTIGATION_OPERATOR, null, null).body());
            if (scenario.equals("codingretry")) {
                String priorState = "ABSTAINED";
                var parentStatus = FailureEvent.JSON.readTree(investigationRequest(base, parent + "/status",
                        INVESTIGATION_OPERATOR, null, null).body());
                var requirement = parentStatus.path("codingEvidenceRequirements").get(0);
                assertEquals(job.toString(), requirement.path("codingJob").asText());
                assertEquals(status.path("result").path("summary").asText(), requirement.path("question").asText());
                assertEquals(priorState, status.path("state").asText());
                int parentTurns = db.sql("SELECT count(*) FROM investigation_turn WHERE job_id=:id")
                        .param("id", parent).query(Integer.class).single();
                UUID requestId = UUID.randomUUID();
                String retryPath = "java-repair/retry/" + job;
                var retryBody = Map.of("requestId", requestId, "providerReady", false);
                assertEquals(401, investigationRequest(base, retryPath, INVESTIGATOR, null, retryBody).statusCode());
                String priorPin = db.sql("SELECT pin::text FROM investigation_job WHERE job_id=:id")
                        .param("id", job).query(String.class).single();
                var retry = investigationRequest(base, retryPath, INVESTIGATION_OPERATOR, null, retryBody);
                assertEquals(200, retry.statusCode(), retry.body());
                var successor = FailureEvent.JSON.readValue(retry.body(), InvestigationQueue.Admission.class).job();
                assertEquals(retry.body(), investigationRequest(base, retryPath, INVESTIGATION_OPERATOR, null, retryBody).body());
                assertEquals(1, db.sql("SELECT count(*) FROM investigation_job WHERE parent_investigation=:parent AND retry_of IS NOT NULL")
                        .param("parent", parent).query(Integer.class).single());
                assertEquals(priorPin, db.sql("SELECT pin::text FROM investigation_job WHERE job_id=:id")
                        .param("id", successor).query(String.class).single());
                assertEquals(job, db.sql("SELECT retry_of FROM investigation_job WHERE job_id=:id")
                        .param("id", successor).query(UUID.class).single());
                assertEquals(409, investigationRequest(base, retryPath, INVESTIGATION_OPERATOR, null,
                        Map.of("requestId", UUID.randomUUID(), "providerReady", false)).statusCode());
                assertEquals(priorState, FailureEvent.JSON.readTree(investigationRequest(base, job + "/status",
                        INVESTIGATION_OPERATOR, null, null).body()).path("state").asText());
                job = successor;
                process.environment().put("C113_TEST_PHASE", "retry");
                runOfflineWorkflow(process);
                status = FailureEvent.JSON.readTree(investigationRequest(base, job + "/status",
                        INVESTIGATION_OPERATOR, null, null).body());
                assertEquals(parentTurns, db.sql("SELECT count(*) FROM investigation_turn WHERE job_id=:id")
                        .param("id", parent).query(Integer.class).single());
            }
            if (scenario.equals("transport")) {
                assertEquals(FailureEvent.JSON.readTree(historicalReceipt), FailureEvent.JSON.readTree(
                        db.sql("SELECT receipt::text FROM investigation_turn WHERE job_id=:job AND step=1")
                                .param("job", job).query(String.class).single()));
            }
            assertEquals(1, db.sql("SELECT count(*) FROM investigation_turn WHERE job_id=:job")
                    .param("job", job).query(Integer.class).single());
            String candidatePath = "java-repair/" + job + "/candidate";
            assertEquals(401, investigationRequest(base, candidatePath, INVESTIGATOR, null, null).statusCode());
            var reply = investigationRequest(base, candidatePath, INVESTIGATION_OPERATOR, null, null);
            if (List.of("abstain", "sdk", "foreign", "forged", "removed-tool", "truncated",
                    "provider-retryable", "api-tool", "transport", "outside-range", "test-edit").contains(scenario)) {
                assertEquals(scenario.equals("abstain") ? "ABSTAINED" : "BLOCKED", status.path("state").asText());
                switch (scenario) {
                    case "sdk", "foreign", "api-tool", "outside-range", "test-edit" -> {
                        assertEquals("REPAIR_AUTHORIZATION_DENIED", status.path("diagnostic").asText());
                        assertEquals(409, investigationRequest(base, "java-repair/retry/" + job, INVESTIGATION_OPERATOR,
                                null, Map.of("requestId", UUID.randomUUID(), "providerReady", true)).statusCode());
                    }
                    case "forged" -> assertEquals("REPAIR_EDIT_INVALID", status.path("diagnostic").asText());
                    case "removed-tool" -> assertEquals("OUTPUT_SCHEMA_INVALID", status.path("diagnostic").asText());
                    case "truncated" -> assertEquals("OUTPUT_TOKEN_LIMIT", status.path("diagnostic").asText());
                    case "provider-retryable" -> assertEquals("RETRYABLE", status.path("reason").asText());
                    case "transport" -> assertEquals("TURN_LIMIT", status.path("reason").asText());
                }
                assertEquals(409, reply.statusCode());
                assertEquals(0, db.sql("SELECT count(*) FROM java_repair_candidate").query(Integer.class).single());
                assertEquals(0, db.sql("SELECT count(*) FROM investigation_turn WHERE action->>'tool'='EDIT_SOURCE'")
                        .query(Integer.class).single());
            } else {
                assertEquals("COMPLETED", status.path("state").asText(), status.toString());
                assertEquals(200, reply.statusCode(), reply.body());
                var candidate = FailureEvent.JSON.readValue(reply.body(), JavaRepairWorkspace.Candidate.class);
                assertEquals(1, candidate.version());
                assertEquals(job, candidate.job());
                assertEquals(parent, candidate.investigation());
                assertEquals(db.sql("SELECT package_digest FROM coding_task_package WHERE coding_job=:job")
                        .param("job", job).query(String.class).single(), candidate.codingPackageDigest());
                assertEquals("c".repeat(40), candidate.source().commit());
                assertEquals(ReleaseEvidence.sha256(candidate.diff().getBytes(StandardCharsets.UTF_8)), candidate.diffSha256());
                assertEquals(scenario.equals("multi") ? 2 : 1, candidate.files().size());
                assertTrue(candidate.evidence().stream().anyMatch(id -> id.startsWith("c") || id.equals("r-e1")));
                for (var entry : candidate.files()) {
                    String original = sources.get(entry.path());
                    assertEquals(ReleaseEvidence.sha256(original.getBytes(StandardCharsets.UTF_8)), entry.originalSha256());
                    var blob = root.resolve("blobs").resolve(entry.originalSha256() + ".java");
                    assertEquals(original, java.nio.file.Files.readString(blob));
                }
                verifyCandidate(root, sources, candidate, oracle);
            }
            assertEquals(0, db.sql("SELECT count(*) FROM repair_job").query(Integer.class).single());
            assertEquals(0, db.sql("SELECT count(*) FROM investigation_turn WHERE settled_at IS NULL").query(Integer.class).single());
            if (scenario.equals("selector"))
                assertEquals(56000, db.sql("SELECT sum(cost_micro) FROM investigation_turn WHERE job_id=:id")
                        .param("id", job).query(Integer.class).single());
        }
    }

    private static tools.jackson.databind.JsonNode investigationAction(String base, InvestigationContract.Claim claim,
                                                                         String tool, String json) throws Exception {
        String path = claim.job() + "/";
        var response = investigationRequest(base, path + "reserve", INVESTIGATOR, claim.lease(), null);
        assertEquals(200, response.statusCode(), response.body());
        var ticket = FailureEvent.JSON.readValue(response.body(), InvestigationContract.Ticket.class).ticket();
        var action = new InvestigationContract.Action(InvestigationContract.Tool.valueOf(tool), FailureEvent.JSON.readTree(json));
        var record = investigationRequest(base, path + "record", INVESTIGATOR, claim.lease(),
                new InvestigationContract.Decision(ticket, InvestigationContract.ModelOutcome.SUCCESS, action, 100, 20, null));
        assertEquals(204, record.statusCode(), record.body());
        var result = investigationRequest(base, path + "advance", INVESTIGATOR, claim.lease(),
                new InvestigationContract.Advance(ticket));
        assertEquals(200, result.statusCode(), result.body());
        return FailureEvent.JSON.readTree(result.body());
    }

    private static void verifyCandidate(java.nio.file.Path root, Map<String, String> originals,
                                        JavaRepairWorkspace.Candidate candidate, String assertion) throws Exception {
        var workspace = java.nio.file.Files.createDirectory(root.resolve("verification"));
        for (var source : originals.entrySet()) {
            var file = workspace.resolve(source.getKey());
            java.nio.file.Files.createDirectories(file.getParent());
            java.nio.file.Files.writeString(file, source.getValue());
        }
        var javaFiles = new ArrayList<>(originals.keySet());
        javaFiles.add("Oracle.java");
        java.nio.file.Files.writeString(workspace.resolve("Oracle.java"),
                "class Oracle { public static void main(String[] args) { " + assertion + " } }");
        assertEquals(1, compileAndRun(workspace, javaFiles), "The oracle must fail on the original fixture");
        var patch = java.nio.file.Files.writeString(root.resolve("candidate.diff"), candidate.diff());
        assertEquals(0, runIn(workspace, "git", "apply", "--check", patch.toString()));
        assertEquals(0, runIn(workspace, "git", "apply", patch.toString()));
        for (var file : candidate.files())
            assertEquals(file.candidateSha256(), ReleaseEvidence.sha256(java.nio.file.Files.readAllBytes(workspace.resolve(file.path()))));
        assertEquals(0, compileAndRun(workspace, javaFiles), "The patched fixture must satisfy the independent oracle");
    }

    private static int compileAndRun(java.nio.file.Path workspace, List<String> files) throws Exception {
        var bin = java.nio.file.Path.of(System.getProperty("java.home"), "bin");
        var javac = new ArrayList<>(List.of(bin.resolve("javac").toString(), "-d", "classes"));
        java.nio.file.Files.createDirectories(workspace.resolve("classes"));
        javac.addAll(files);
        assertEquals(0, runIn(workspace, javac.toArray(String[]::new)));
        return runIn(workspace, bin.resolve("java").toString(), "-cp", "classes", "Oracle");
    }

    private static int runIn(java.nio.file.Path workspace, String... command) throws Exception {
        var process = new ProcessBuilder(command).directory(workspace.toFile()).redirectErrorStream(true).start();
        try {
            assertTrue(process.waitFor(8, TimeUnit.SECONDS));
            if (process.exitValue() != 0)
                System.out.print(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            return process.exitValue();
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private static InvestigationContract.Claim claimInvestigation(String base) throws Exception {
        var reply = investigationRequest(base, "claim", INVESTIGATOR, null, null);
        assertEquals(200, reply.statusCode(), reply.body());
        return FailureEvent.JSON.readValue(reply.body(), InvestigationContract.Claim.class);
    }

    private static java.net.http.HttpResponse<String> investigationRequest(String base, String path, String token,
                                                                          InvestigationContract.Lease lease, Object payload)
            throws Exception {
        var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + path)).timeout(Duration.ofSeconds(8))
                .header("Authorization", "Bearer " + token);
        if (lease != null) request.header("Investigation-Lease", lease.key().toString())
                .header("Investigation-Fence", Long.toString(lease.fence()));
        if (path.endsWith("/status") || path.endsWith("/candidate")) request.GET();
        else request.POST(payload == null ? java.net.http.HttpRequest.BodyPublishers.noBody()
                : java.net.http.HttpRequest.BodyPublishers.ofString(FailureEvent.JSON.writeValueAsString(payload)));
        try (var http = java.net.http.HttpClient.newHttpClient()) {
            return http.send(request.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
        }
    }

    private ConfigurableApplicationContext investigationApp(java.nio.file.Path root, EvidenceFixture snapshot, int budget)
            throws Exception {
        return investigationApp(root, snapshot, budget,
                Map.of("src/main/java/Bank.java", "class Bank {\n    String form = \"#previous-form\";\n}\n",
                        "bank-script-api/src/main/java/BankScript.java", "interface BankScript { void run(); }\n"), false);
    }

    private ConfigurableApplicationContext investigationApp(java.nio.file.Path root, EvidenceFixture snapshot, int budget,
                                                             Map<String, String> sources, boolean javaRepair) throws Exception {
        return investigationApp(root,snapshot,budget,sources,javaRepair,false);
    }

    private ConfigurableApplicationContext investigationApp(java.nio.file.Path root, EvidenceFixture snapshot, int budget,
                                                             boolean javaRepair, boolean offline) throws Exception {
        return investigationApp(root,snapshot,budget,
                Map.of("src/main/java/Bank.java", "class Bank {\n    String form = \"#previous-form\";\n}\n",
                        "bank-script-api/src/main/java/BankScript.java", "interface BankScript { void run(); }\n"),
                javaRepair,offline);
    }

    private ConfigurableApplicationContext investigationApp(java.nio.file.Path root, EvidenceFixture snapshot, int budget,
                                                             Map<String, String> sources, boolean javaRepair, boolean offline) throws Exception {
        var blobs = java.nio.file.Files.createDirectory(root.resolve("blobs"));
        String commit = "c".repeat(40);
        String rows = "source-v1\t" + A + "\tbank-source\t" + commit + "\n";
        for (var file : sources.entrySet().stream().sorted((x,y) -> y.getKey().compareTo(x.getKey())).toList()) {
            byte[] bytes = file.getValue().getBytes(StandardCharsets.UTF_8);
            String hash = ReleaseEvidence.sha256(bytes);
            java.nio.file.Files.write(blobs.resolve(hash + ".java"), bytes);
            rows += file.getKey() + "\t" + hash + "\t" + bytes.length + "\n";
        }
        String manifest = ReleaseEvidence.sha256(rows.getBytes(StandardCharsets.US_ASCII));
        java.nio.file.Files.writeString(root.resolve(manifest + ".tsv"), rows);
        var catalog = java.nio.file.Files.writeString(root.resolve("release.tsv"),
                "source\t" + A + "\tbank-source\t" + commit + "\t" + manifest + "\n"
                        + stepLine("fixture.selector", snapshot.failure.operation()));
        return new SpringApplicationBuilder(IncidentManagerApplication.class).web(WebApplicationType.SERVLET)
                .run("--server.port=0", "--incident.diagnosis.enabled=true",
                        "--incident.workflow.automatic=false",
                        "--incident.diagnosis.snapshot-url=http://127.0.0.1:" + snapshot.server.getAddress().getPort()
                                + EvidenceFixture.API, "--incident.diagnosis.read-token=" + EvidenceFixture.TOKEN,
                        "--incident.investigation.enabled=true", "--incident.investigation.worker-token=" + INVESTIGATOR,
                        "--incident.investigation.model=gpt-5.4-mini", "--incident.java-repair.enabled=" + javaRepair,
                        "--incident.investigation.operator-token=" + INVESTIGATION_OPERATOR,
                        "--incident.investigation.behavioral-profile=",
                        "--incident.investigation.synthetic-scope=bank:" + A, "--incident.investigation.blobs=" + blobs,
                        "--incident.investigation.daily-micro=" + budget, "--incident.investigation.requests-per-minute=20",
                        "--incident.ai.global-daily-micro=" + budget,
                        "--incident.investigation.offline=" + offline,
                        "--failure.release-catalog=" + catalog, "--failure.source-manifests=" + root);
    }

    private static void runOfflineWorkflow(ProcessBuilder process) throws Exception {
        var running = process.start();
        try {
            if (!running.waitFor(25, TimeUnit.SECONDS)) {
                running.destroyForcibly();
                running.waitFor(2, TimeUnit.SECONDS);
                assertTrue(false, "offline fixture exceeded its bounded workflow timeout: "
                        + new String(running.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            }
            assertEquals(0, running.exitValue(), new String(running.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        } finally {
            if (running.isAlive()) running.destroyForcibly();
        }
    }

    private EvidenceFixture repairSnapshots() throws IOException {
        return new EvidenceFixture(now(), "<body><form id=\"previous-form\"></form></body>",
                "<body><form id=\"replacement-form\"></form></body>");
    }

    private static void acceptInvestigationCapture(ConfigurableApplicationContext app, EvidenceFixture snapshot) {
        var event = new SnapshotKafkaEvents.ClassifiedFailure(3, snapshot.failureEvent(snapshot.failureHtml).value(),
                new DomNormalization.Result(1, DomNormalization.Status.UNSUPPORTED, null), null,
                new FailureContext(snapshot.failure.operation(), FailureReason.SELECTOR_MISMATCH, "fixture.selector",
                        FailureContext.Category.LAYOUT_CANDIDATE));
        var topic = SnapshotKafkaEvents.FAILURE_STORED_V3;
        assertEquals(IncidentIntake.Result.ACCEPTED, app.getBean(IncidentIntake.class).accept(
                FailureEvent.decode(topic, "bank", FailureEvent.JSON.writeValueAsBytes(event)),
                new IncidentIntake.Source(topic, 0, OFFSETS.incrementAndGet())));
    }

    private ConfigurableApplicationContext repairApp(java.nio.file.Path root, EvidenceFixture snapshots, int budget)
            throws Exception {
        var source = "class Bank {\n    static final String FORM = \"#previous-form\";\n}\n"
                .getBytes(StandardCharsets.UTF_8);
        var files = java.nio.file.Files.createDirectory(root.resolve("blobs"));
        String sourceHash = ReleaseEvidence.sha256(source);
        java.nio.file.Files.write(files.resolve(sourceHash + ".java"), source);
        String commit = "c".repeat(40);
        byte[] manifest = ("source-v1\t" + A + "\tbank-source\t" + commit + "\nsrc/main/java/Bank.java\t"
                + sourceHash + "\t" + source.length + "\n").getBytes(StandardCharsets.US_ASCII);
        String hash = ReleaseEvidence.sha256(manifest);
        java.nio.file.Files.write(root.resolve(hash + ".tsv"), manifest);
        var catalog = java.nio.file.Files.writeString(root.resolve("release.tsv"),
                "source\t" + A + "\tbank-source\t" + commit + "\t" + hash + "\n" + stepLine("login.form", BankOperation.LOGIN));
        byte[] policy = ("bank\t" + A + "\t" + hash + "\tLOGIN\tLOGIN_FORM\tlogin.form\tsrc/main/java/Bank.java"
                + "\t2\tprevious-form\treplacement-form\tform\n").getBytes(StandardCharsets.US_ASCII);
        var policyFile = java.nio.file.Files.write(root.resolve("policy.tsv"), policy);
        var keys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var signature = java.security.Signature.getInstance("Ed25519");
        signature.initSign(keys.getPrivate());
        signature.update(policy);
        var signatureFile = java.nio.file.Files.write(root.resolve("policy.sig"), signature.sign());
        return new SpringApplicationBuilder(IncidentManagerApplication.class).web(WebApplicationType.SERVLET)
                .run("--server.port=0", "--incident.activation.fingerprint-policy=3", "--incident.diagnosis.enabled=true",
                        "--incident.diagnosis.snapshot-url=http://127.0.0.1:" + snapshots.server.getAddress().getPort()
                                + EvidenceFixture.API, "--incident.diagnosis.read-token=" + EvidenceFixture.TOKEN,
                        "--incident.repair.enabled=true", "--incident.repair.token=" + EvidenceFixture.TOKEN,
                        "--incident.repair.policy=" + policyFile, "--incident.repair.signature=" + signatureFile,
                        "--incident.repair.public-key=" + java.util.Base64.getEncoder().encodeToString(keys.getPublic().getEncoded()),
                        "--incident.repair.daily-micro=" + budget, "--incident.repair.blobs=" + files,
                        "--incident.ai.global-daily-micro=" + budget,
                        "--failure.release-catalog=" + catalog, "--failure.source-manifests=" + root);
    }

    private UUID enqueueRepair(ConfigurableApplicationContext app, EvidenceFixture snapshots) throws Exception {
        activateWith(app.getBean(ActivationLedger.class));
        // The fixture capture was created before simulated activation. Move only the test cutoff.
        db.sql("UPDATE script_activation SET activated_at=clock_timestamp()-interval '1 minute'").update();
        var stored = new SnapshotKafkaEvents.ClassifiedFailure(3, snapshots.failureEvent(snapshots.failureHtml).value(),
                new DomNormalization.Result(1, DomNormalization.Status.UNSUPPORTED, null), null,
                new FailureContext(BankOperation.LOGIN, FailureReason.SELECTOR_MISMATCH, "login.form",
                        FailureContext.Category.LAYOUT_CANDIDATE));
        var input = FailureEvent.decode(SnapshotKafkaEvents.FAILURE_STORED_V3, "bank",
                FailureEvent.JSON.writeValueAsBytes(stored));
        var service = app.getBean(IncidentIntake.class);
        assertEquals(IncidentIntake.Result.ACCEPTED, service.accept(input,
                new IncidentIntake.Source(SnapshotKafkaEvents.FAILURE_STORED_V3, 0, OFFSETS.incrementAndGet())));
        assertEquals(IncidentIntake.Result.DUPLICATE, service.accept(input,
                new IncidentIntake.Source(SnapshotKafkaEvents.FAILURE_STORED_V3, 0, OFFSETS.incrementAndGet())));
        await(() -> db.sql("SELECT count(*) FROM repair_job").query(Integer.class).single() == 1);
        return db.sql("SELECT job_id FROM repair_job").query(UUID.class).single();
    }

    private static String repairUrl(ConfigurableApplicationContext app) {
        var servlet = (org.springframework.boot.web.server.context.WebServerApplicationContext) app;
        return "http://127.0.0.1:" + servlet.getWebServer().getPort() + "/internal/v1/repair/";
    }

    private static java.net.http.HttpResponse<String> repairRequest(String base, String path, RepairQueue.Lease lease,
                                                                    Object payload, boolean authenticated) throws Exception {
        var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + path)).timeout(Duration.ofSeconds(6));
        if (authenticated) request.header("Authorization", "Bearer " + EvidenceFixture.TOKEN);
        if (lease != null) request.header("Repair-Lease", lease.key().toString())
                .header("Repair-Fence", Long.toString(lease.fence()));
        if (path.endsWith("/evidence")) request.GET();
        else request.POST(payload == null ? java.net.http.HttpRequest.BodyPublishers.noBody()
                : java.net.http.HttpRequest.BodyPublishers.ofString(FailureEvent.JSON.writeValueAsString(payload)));
        try (var http = java.net.http.HttpClient.newHttpClient()) {
            return http.send(request.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
        }
    }

    private static SnapshotKafkaEvents.ClassifiedFailure classified(NormalizedFailure event, String step, String profile) {
        return new SnapshotKafkaEvents.ClassifiedFailure(3, event.stored(), event.normalization(), profile,
                new FailureContext(event.stored().operation(), FailureReason.SELECTOR_MISMATCH, step,
                        FailureContext.Category.LAYOUT_CANDIDATE));
    }

    private ConfigurableApplicationContext classifiedApp(String group, java.nio.file.Path catalog, java.nio.file.Path policies) {
        return new SpringApplicationBuilder(IncidentManagerApplication.class).web(WebApplicationType.NONE).run(
                "--incident.kafka.enabled=true", "--incident.kafka.group=" + group, "--incident.kafka.classified-failures=true",
                "--incident.activation.fingerprint-policy=3", "--failure.release-catalog=" + catalog,
                "--dom.normalization.policy-file=" + policies, "--logging.level.org.apache.kafka=WARN");
    }

    private static void activateWith(ActivationLedger ledger) {
        var artifact = new ActivationLedger.Artifact("r1", A);
        UUID change = UUID.randomUUID();
        ledger.begin(slot("bank"), 0, change, artifact);
        ledger.confirm(slot("bank"), change, artifact);
    }

    @Test void duplicateKafkaRequestsAndConcurrentWorkersProduceOneFencedResult() throws Exception {
        try (var snapshots = activatedEvidence()) {
            groupAtEnd(snapshots.group);
            try (var one = diagnosisApp(snapshots, true); var two = diagnosisApp(snapshots, true)) {
                var job = submit(snapshots);
                var request = db.sql("SELECT payload::text FROM incident_outbox WHERE job_id=:job")
                        .param("job", job).query(String.class).single().getBytes(StandardCharsets.UTF_8);
                for (int i = 0; i < 2; i++) {
                    producer.send(new ProducerRecord<>(REQUESTS, A, request)).get(6, TimeUnit.SECONDS);
                }
                await(() -> "STRUCTURE_CHANGED".equals(finding(job)) && diagnosisValue(job, "notified_at IS NOT NULL").equals("true"));
                assertEquals("1", diagnosisValue(job, "fence"));
                assertEquals("3", diagnosisValue(job, "result->>'ruleVersion'"));
                assertEquals(1, snapshots.lookups.get());
                assertEquals(1, snapshots.baselineReads.get());
                assertEquals(1, count("diagnosis_job"));
                assertEquals("NEEDS_REVIEW", db.sql("SELECT state FROM incident").query(String.class).single());
            }
        }
    }

    @Test void baselineWaitIsBoundedAndMissingOrCorruptEvidenceHasAnExplicitResult() throws Exception {
        try (var snapshots = activatedEvidence()) {
            snapshots.baselineAvailable = false;
            try (var worker = diagnosisApp(snapshots, false)) {
                var job = submit(snapshots);
                await(() -> diagnosisValue(job, "state").equals("WAITING") && snapshots.lookups.get() == 1
                        && diagnosisValue(job, "available_at>clock_timestamp()").equals("true"));
                assertEquals("0", diagnosisValue(job, "retry_count"));
                db.sql("UPDATE diagnosis_job SET created_at=clock_timestamp()-interval '11 minutes', available_at=clock_timestamp()")
                        .update();
                await(() -> "NO_BASELINE".equals(finding(job)));
                assertEquals("ABSENT", diagnosisValue(job, "baseline_state"));
            }
        }

        for (int status : List.of(404, 200)) {
            clean();
            try (var snapshots = activatedEvidence()) {
                snapshots.failureStatus = status;
                snapshots.corruptFailure = status == 200;
                try (var worker = diagnosisApp(snapshots, false)) {
                    var job = submit(snapshots);
                    await(() -> (status == 404 ? "EVIDENCE_MISSING" : "EVIDENCE_CORRUPT").equals(finding(job)));
                    assertEquals(0, snapshots.lookups.get());
                    assertEquals("0", diagnosisValue(job, "retry_count"));
                }
            }
        }
    }

    @Test void temporarySnapshotOutageRetriesTheAlreadyPinnedBaseline() throws Exception {
        try (var snapshots = activatedEvidence()) {
            snapshots.baselineStatus = 503;
            snapshots.largeErrorBody = true;
            var job = submit(snapshots);
            try (var worker = diagnosisApp(snapshots, false)) {
                await(() -> diagnosisValue(job, "retry_count").equals("1"));
                assertEquals("FOUND", diagnosisValue(job, "baseline_state"));
                snapshots.baselineAvailable = false;
                snapshots.baselineStatus = 200;
                await(() -> "STRUCTURE_CHANGED".equals(finding(job)));
                assertEquals(1, snapshots.lookups.get());
                assertTrue(snapshots.baselineReads.get() >= 2);
            }
        }
    }

    @Test void missingOrCorruptPinnedBaselineRequiresReviewWithoutSelectingAnother() throws Exception {
        for (int status : List.of(404, 422)) {
            clean();
            try (var snapshots = activatedEvidence()) {
                snapshots.baselineStatus = status;
                var job = submit(snapshots);
                try (var worker = diagnosisApp(snapshots, false)) {
                    String expected = status == 404 ? "EVIDENCE_MISSING" : "EVIDENCE_CORRUPT";
                    await(() -> expected.equals(finding(job)));
                    assertEquals("FOUND", diagnosisValue(job, "baseline_state"));
                    assertEquals(1, snapshots.lookups.get());
                    assertEquals(1, snapshots.baselineReads.get());
                    assertEquals("0", diagnosisValue(job, "retry_count"));
                }
            }
        }
    }

    @Test void restartRecoversAnExpiredClaimAndRejectsTheStaleOwnerAndRetiredWork() throws Exception {
        try (var snapshots = activatedEvidence()) {
            var job = submit(snapshots);
            var ownership = database.getBean(WorkflowOwnership.class);
            var abandoned = ownership.claimReadOnly(job).orElseThrow();
            assertTrue(ownership.pinBaseline(abandoned, snapshots.baseline));
            db.sql("UPDATE diagnosis_job SET lease_until=clock_timestamp()-interval '1 second'").update();
            try (var restarted = diagnosisApp(snapshots, false)) {
                await(() -> "STRUCTURE_CHANGED".equals(finding(job)));
            }
            assertEquals("2", diagnosisValue(job, "fence"));
            assertEquals("1", diagnosisValue(job, "retry_count"));
            assertEquals(0, snapshots.lookups.get());
            assertFalse(ownership.pinBaseline(abandoned, null));
            ownership.finishReadOnly(abandoned, DiagnosisFinding.EVIDENCE_CORRUPT, false);
            assertEquals("STRUCTURE_CHANGED", finding(job));

            try (var another = new EvidenceFixture(now())) {
                assertEquals(IncidentIntake.Result.ACCEPTED, accept(another.failureEvent("<body><main></main></body>")));
                var waiting = db.sql("SELECT job_id FROM diagnosis_job WHERE state='WAITING'").query(UUID.class).single();
                activate("bank", 1, "r2", B);
                assertTrue(ownership.claimReadOnly(waiting).isEmpty());
                assertEquals("CANCELLED", diagnosisValue(waiting, "state"));
            }
        }
    }

    private EvidenceFixture activatedEvidence() throws IOException {
        activate("bank", 0, "r1", A);
        return new EvidenceFixture(now());
    }

    private UUID submit(EvidenceFixture snapshots) {
        assertEquals(IncidentIntake.Result.ACCEPTED, accept(snapshots.failureEvent(EvidenceFixture.FAILURE_HTML)));
        return db.sql("SELECT job_id FROM diagnosis_job").query(UUID.class).single();
    }

    private String finding(UUID job) {
        return diagnosisValue(job, "result->>'finding'");
    }

    private String diagnosisValue(UUID job, String expression) {
        return db.sql("SELECT (" + expression + ")::text FROM diagnosis_job WHERE job_id=:job").param("job", job)
                .query(String.class).optional().orElse("");
    }

    private ConfigurableApplicationContext diagnosisApp(EvidenceFixture snapshots, boolean kafka) {
        return new SpringApplicationBuilder(IncidentManagerApplication.class).web(WebApplicationType.NONE)
                .run("--incident.kafka.enabled=" + kafka, "--incident.kafka.group=" + snapshots.group,
                        "--incident.diagnosis.enabled=true", "--incident.diagnosis.group=" + snapshots.group + "-diagnosis",
                        "--incident.diagnosis.snapshot-url=http://127.0.0.1:" + snapshots.server.getAddress().getPort()
                                + EvidenceFixture.API, "--incident.diagnosis.read-token=" + EvidenceFixture.TOKEN,
                        "--logging.level.org.apache.kafka=WARN");
    }

    private static final class EvidenceFixture implements AutoCloseable {
        static final String API = "/internal/v1/snapshots";
        static final String TOKEN = "test-evidence-credential-" + "r".repeat(16);
        static final String FAILURE_HTML = "<body><form></form></body>";
        static final String BASELINE_HTML = "<body></body>";
        final HttpServer server;
        final String group = "incident-evidence-it-" + UUID.randomUUID();
        final EvidenceReference failure;
        final EvidenceReference baseline;
        final String baselineHtml;
        final String failureHtml;
        final AtomicInteger lookups = new AtomicInteger();
        final AtomicInteger baselineReads = new AtomicInteger();
        volatile int baselineStatus = 200;
        volatile boolean largeErrorBody;
        volatile int failureStatus = 200;
        volatile boolean baselineAvailable = true;
        volatile boolean corruptFailure;
        volatile String selectorPolicy;

        EvidenceFixture(Instant observed) throws IOException {
            this(observed, BASELINE_HTML, FAILURE_HTML);
        }

        EvidenceFixture(Instant observed, String baselineHtml, String failureHtml) throws IOException {
            this(observed, baselineHtml, failureHtml, BankOperation.LOGIN, PageRole.LOGIN_FORM);
        }

        EvidenceFixture(Instant observed, String baselineHtml, String failureHtml, BankOperation operation, PageRole role)
                throws IOException {
            this.baselineHtml = baselineHtml;
            this.failureHtml = failureHtml;
            failure = reference(failureHtml, observed, Outcome.FAILURE, operation, role);
            baseline = reference(baselineHtml, observed.minusNanos(1), Outcome.SUCCESS, operation, role);
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(API, this::respond);
            server.start();
        }

        FailureEvent failureEvent(String html) {
            var ref = html.equals(failureHtml) ? failure : reference(html, failure.observedAt(), Outcome.FAILURE);
            var event = new Stored(1, "failure-stored/" + ref.run().runId() + "/0", ref.run(), 0,
                    ref.observedAt().toString(), ref.operation(), ref.pageRole(), ref.outcome(),
                    ref.structuralSha256(), ref.contentSha256(), ref.byteLength());
            return FailureEvent.decode("bank", FailureEvent.JSON.writeValueAsBytes(event));
        }

        static EvidenceReference reference(String html, Instant observed, Outcome outcome) {
            return reference(html, observed, outcome, BankOperation.LOGIN, PageRole.LOGIN_FORM);
        }

        private static EvidenceReference reference(String html, Instant observed, Outcome outcome,
                                                    BankOperation operation, PageRole role) {
            return new EvidenceReference(new RunIdentity(UUID.randomUUID(), "bank", "v1", "r1", A), 0,
                    observed.getEpochSecond(), observed.getNano(), operation, role,
                    outcome, digest("ngwi-html-structure-v1\n" + html), digest(html), html.length());
        }

        private static String digest(String value) {
            return FailureEvent.digest(value.getBytes(StandardCharsets.US_ASCII));
        }

        private void respond(HttpExchange exchange) throws IOException {
            try (exchange) {
                if (!("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))
                        || !"GET".equals(exchange.getRequestMethod())) {
                    reply(exchange, 403, new byte[0]);
                    return;
                }
                var path = exchange.getRequestURI().getPath().substring(API.length());
                if (path.equals("/baseline")) {
                    lookups.incrementAndGet();
                    String scope = "bankId=bank&scriptVersion=v1&artifactDigest=" + A + "&operation=" + failure.operation()
                            + "&pageRole=" + failure.pageRole() + "&before=" + failure.observedAt();
                    if (!scope.equals(exchange.getRequestURI().getRawQuery())) reply(exchange, 400, new byte[0]);
                    else if (baselineAvailable) reply(exchange, 200, metadata(baseline));
                    else reply(exchange, 404, new byte[0]);
                } else if (path.equals("/runs/" + failure.run().runId() + "/evidence")) {
                    var observation = new local.bankscriptrepair.hintsdk.RunEvidence.Observation(
                            0, failure.observedAt(), failure.operation(), failure.pageRole(), failure.outcome(),
                            failure.structuralSha256());
                    var manifest = new local.bankscriptrepair.hintsdk.RunEvidence(1, 1, failure.run(),
                            local.bankscriptrepair.hintsdk.RunEvidence.Terminal.SCRIPT_FAILURE,
                            new local.bankscriptrepair.hintsdk.RunEvidence.Trace(List.of(), true, false,
                                    local.bankscriptrepair.hintsdk.RunEvidence.FailureKind.BANK_SCRIPT,
                                    List.of(new local.bankscriptrepair.hintsdk.RunEvidence.Frame(
                                            local.bankscriptrepair.hintsdk.RunEvidence.CodeSite.SCRIPT_ENTRY, 2))),
                            List.of(observation));
                    reply(exchange, 200, FailureEvent.JSON.writeValueAsBytes(Map.of("manifest", manifest,
                            "references", List.of(Map.of("observation", observation, "availability", "METADATA_MATCHED",
                                    "contentSha256", failure.contentSha256())))));
                } else if (path.equals("/" + failure.run().runId() + "/0")) {
                    reply(exchange, 200, metadata(failure));
                } else if (path.equals("/" + baseline.run().runId() + "/0")) {
                    reply(exchange, 200, metadata(baseline));
                } else if (path.equals("/" + failure.run().runId() + "/0/html")) {
                    String html = corruptFailure ? failureHtml.replace("form", "main") : failureHtml;
                    if (selectorPolicy != null)
                        exchange.getResponseHeaders().add(DomSanitizer.SELECTOR_POLICY_HEADER, selectorPolicy);
                    reply(exchange, failureStatus, html.getBytes(StandardCharsets.US_ASCII));
                } else if (path.equals("/" + baseline.run().runId() + "/0/html")) {
                    baselineReads.incrementAndGet();
                    int status = baselineStatus;
                    byte[] body = status >= 500 && largeErrorBody ? new byte[4096]
                            : baselineHtml.getBytes(StandardCharsets.US_ASCII);
                    reply(exchange, status, body);
                } else {
                    reply(exchange, 404, new byte[0]);
                }
            }
        }

        private static byte[] metadata(EvidenceReference ref) {
            return FailureEvent.JSON.writeValueAsBytes(new SnapshotEvidenceClient.Metadata(ref.run(), ref.observationNo(),
                    ref.observedAt().toString(), ref.operation(), ref.pageRole(), ref.outcome(), ref.structuralSha256(),
                    ref.contentSha256(), ref.byteLength()));
        }

        private static void reply(HttpExchange exchange, int status, byte[] body) throws IOException {
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            if (body.length > 0) exchange.getResponseBody().write(body);
        }

        @Override public void close() {
            server.stop(0);
        }
    }

    private void createTopic(String topic, int count) throws Exception {
        try {
            admin.createTopics(List.of(new NewTopic(topic, count, (short) 1))).all().get(6, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException error) {
            if (!(error.getCause() instanceof org.apache.kafka.common.errors.TopicExistsException)) throw error;
        }
    }

    private ConsumerRecord<String, byte[]> readRejection(long offset) {
        try (var consumer = reader()) {
            var partitions = List.of(new TopicPartition(DLQ, 0), new TopicPartition(DLQ, 1));
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
            while (System.nanoTime() - deadline < 0) {
                for (var record : consumer.poll(Duration.ofMillis(250))) {
                    var value = FailureEvent.JSON.readValue(record.value(), IncidentConsumer.RejectionRecord.class);
                    if (value.sourcePartition() == 0 && value.sourceOffset() == offset) return record;
                }
            }
            throw new AssertionError("Expected rejection was not published");
        }
    }

    private ConfigurableApplicationContext app(boolean kafka, String group) {
        return new SpringApplicationBuilder(IncidentManagerApplication.class).web(WebApplicationType.NONE)
                .run("--incident.kafka.enabled=" + kafka, "--incident.kafka.group=" + group,
                        "--incident.diagnosis.enabled=false", "--incident.workflow.automatic=false",
                        "--incident.investigation.enabled=false", "--incident.repair.enabled=false",
                        "--incident.validation.enabled=false", "--incident.review.enabled=false",
                        "--incident.knowledge.enabled=false",
                        "--logging.level.org.apache.kafka=WARN");
    }

    private KafkaConsumer<String, byte[]> reader() {
        return new KafkaConsumer<>(Map.of("bootstrap.servers", bootstrap, "enable.auto.commit", false,
                "auto.offset.reset", "none", "isolation.level", "read_committed"),
                new StringDeserializer(), new ByteArrayDeserializer());
    }

    private String groupAtEnd() throws Exception {
        String group = "incident-it-" + UUID.randomUUID();
        groupAtEnd(group);
        return group;
    }

    private void groupAtEnd(String group) throws Exception {
        var end = admin.listOffsets(Map.of(P0, OffsetSpec.latest(), P1, OffsetSpec.latest())).all().get(6, TimeUnit.SECONDS);
        admin.alterConsumerGroupOffsets(group, Map.of(P0, new OffsetAndMetadata(end.get(P0).offset()),
                P1, new OffsetAndMetadata(end.get(P1).offset()))).all().get(6, TimeUnit.SECONDS);
    }

    private long send(TopicPartition partition, String bank, byte[] value) throws Exception {
        return producer.send(new ProducerRecord<>(SOURCE, partition.partition(), bank, value))
                .get(6, TimeUnit.SECONDS).offset();
    }

    private long committed(String group, TopicPartition partition) {
        try {
            var offsets = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get(5, TimeUnit.SECONDS);
            return offsets.containsKey(partition) ? offsets.get(partition).offset() : -1;
        } catch (Exception error) {
            throw new AssertionError("Could not inspect offsets", error);
        }
    }

    private int members(String group) {
        try {
            return admin.describeConsumerGroups(List.of(group)).describedGroups().get(group).get(5, TimeUnit.SECONDS)
                    .members().size();
        } catch (Exception error) {
            return 0;
        }
    }

    private IncidentIntake.Result accept(FailureEvent event) {
        return intake.accept(event, new IncidentIntake.Source(SOURCE, 0, OFFSETS.incrementAndGet()));
    }

    private void activate(String bank, long epoch, String revision, String digest) {
        var artifact = new ActivationLedger.Artifact(revision, digest);
        var change = UUID.randomUUID();
        ledger.begin(slot(bank), epoch, change, artifact);
        ledger.confirm(slot(bank), change, artifact);
    }

    private static ActivationLedger.Slot slot(String bank) {
        return new ActivationLedger.Slot(bank, "v1");
    }

    private Instant now() {
        return db.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single().toInstant();
    }

    private int count(String table) {
        return db.sql("SELECT count(*) FROM " + table).query(Integer.class).single();
    }

    private static void await(BooleanSupplier done) {
        long deadline = System.nanoTime() + Duration.ofSeconds(35).toNanos();
        while (System.nanoTime() - deadline < 0) {
            if (done.getAsBoolean()) return;
            try {
                Thread.sleep(80);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new AssertionError(error);
            }
        }
        fail("Incident integration condition did not converge");
    }
}
