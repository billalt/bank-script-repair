package local.bankscriptrepair.ngwi.supervision;

import local.bankscriptrepair.observability.RepairTelemetry;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector.Capture;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents;
import local.bankscriptrepair.hintsdk.SnapshotSubmission;
import local.bankscriptrepair.hintsdk.FailureContext;
import local.bankscriptrepair.hintsdk.ReleaseEvidence;
import local.bankscriptrepair.hintsdk.RunEvidence;
import local.bankscriptrepair.hintsdk.HtmlSnapshot;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerRequest;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerResult;

public final class SnapshotKafkaDelivery implements SnapshotDispatch, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(SnapshotKafkaDelivery.class);
    private static final Duration COMMIT_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(1);
    private static final Set<String> SECURITY_OPTIONS = Set.of("security.protocol", "sasl.mechanism",
            "sasl.jaas.config", "ssl.truststore.location", "ssl.truststore.password", "ssl.truststore.type",
            "ssl.keystore.location", "ssl.keystore.password", "ssl.keystore.type", "ssl.key.password");

    public record Settings(String bootstrapServers, String receiptGroup, Integer queueCapacity, Integer senders,
                           Duration deliveryTimeout, Map<String, String> securityProperties, SpoolSettings spool) {
        public Settings(String bootstrapServers, String receiptGroup, Integer queueCapacity, Integer senders,
                        Duration deliveryTimeout, Map<String, String> securityProperties) {
            this(bootstrapServers, receiptGroup, queueCapacity, senders, deliveryTimeout, securityProperties, null);
        }

        @ConstructorBinding
        public Settings {
            bootstrapServers = bootstrapServers == null ? "127.0.0.1:19092" : bootstrapServers;
            queueCapacity = queueCapacity == null ? 64 : queueCapacity;
            senders = senders == null ? 2 : senders;
            deliveryTimeout = deliveryTimeout == null ? Duration.ofSeconds(10) : deliveryTimeout;
            securityProperties = securityProperties == null ? Map.of() : Map.copyOf(securityProperties);
            if (bootstrapServers.isBlank() || receiptGroup == null || !receiptGroup.matches("[A-Za-z0-9._-]{1,128}")
                    || queueCapacity < 4 || queueCapacity > 128 || senders < 1 || senders > 4
                    || deliveryTimeout.compareTo(Duration.ofSeconds(2)) < 0
                    || deliveryTimeout.compareTo(Duration.ofSeconds(30)) > 0
                    || !SECURITY_OPTIONS.containsAll(securityProperties.keySet())) {
                throw new IllegalArgumentException("Invalid Kafka snapshot delivery settings");
            }
        }

        @Override public String toString() { return "SnapshotKafkaDelivery.Settings"; }

        Map<String, Object> clientConfig() {
            Map<String, Object> config = new HashMap<>(securityProperties);
            config.put(CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
            return config;
        }
    }

    public record SpoolSettings(Path directory, Long maxBytes, Integer maxFiles, Duration retention) {
        public SpoolSettings {
            maxBytes = maxBytes == null ? 256L * 1024 * 1024 : maxBytes;
            maxFiles = maxFiles == null ? SnapshotSpool.MAX_FILES : maxFiles;
            retention = retention == null ? Duration.ofHours(24) : retention;
            if (directory == null || maxBytes < 1 || maxBytes > 1024L * 1024 * 1024
                    || maxFiles < 1 || maxFiles > SnapshotSpool.MAX_FILES
                    || retention.compareTo(Duration.ofMillis(100)) < 0
                    || retention.compareTo(Duration.ofDays(30)) > 0) {
                throw new IllegalArgumentException("Invalid Kafka snapshot spool settings");
            }
        }
    }

    private sealed interface Delivery permits Task, Timeline {}
    private record Task(Capture capture, int number, SnapshotSampler.Reservation reservation,
                        FailureContext failureContext) implements Delivery {}
    private record Timeline(RunEvidence evidence) implements Delivery {}

    private final Settings settings;
    private final Supplier<Producer<String, byte[]>> openProducer;
    private final Object producerStart = new Object();
    private final AtomicReference<Producer<String, byte[]>> producer = new AtomicReference<>();
    private final List<Thread> workers = new ArrayList<>();
    private final Object intake = new Object();
    private final ArrayDeque<Task> successes = new ArrayDeque<>();
    private final ArrayDeque<Task> failures = new ArrayDeque<>();
    private final ArrayDeque<Timeline> timelines = new ArrayDeque<>();
    private final LongAdder droppedTimelines = new LongAdder();
    private final LongAdder dropped = new LongAdder();
    private final LongAdder unconfirmed = new LongAdder();
    private final SnapshotKafkaSpool spool;
    private final ReleaseEvidence releases;
    private final boolean timelineEnabled;
    private volatile boolean running = true;
    private volatile KafkaConsumer<String, byte[]> receipts;

    public SnapshotKafkaDelivery(Settings settings, RedisSnapshotSampler sampler) {
        this(settings, sampler, Set.of());
    }

    public SnapshotKafkaDelivery(Settings settings, RedisSnapshotSampler sampler, Set<String> trustedSelectors) {
        this(settings, sampler, trustedSelectors, null);
    }

    public SnapshotKafkaDelivery(Settings settings, RedisSnapshotSampler sampler, Set<String> trustedSelectors,
                                 ReleaseEvidence releases) {
        this(settings, sampler, trustedSelectors, releases, false);
    }

    public SnapshotKafkaDelivery(Settings settings, RedisSnapshotSampler sampler, Set<String> trustedSelectors,
                                 ReleaseEvidence releases, boolean timelineEnabled) {
        this(settings, () -> new KafkaProducer<>(producerConfig(settings), new StringSerializer(), new ByteArraySerializer()),
                sampler, trustedSelectors, releases, timelineEnabled);
    }

    SnapshotKafkaDelivery(Settings settings, Supplier<Producer<String, byte[]>> openProducer, RedisSnapshotSampler sampler) {
        this(settings, openProducer, sampler, Set.of());
    }

    SnapshotKafkaDelivery(Settings settings, Supplier<Producer<String, byte[]>> openProducer, RedisSnapshotSampler sampler,
                          Set<String> trustedSelectors) {
        this(settings, openProducer, sampler, trustedSelectors, null, false);
    }

    private SnapshotKafkaDelivery(Settings settings, Supplier<Producer<String, byte[]>> openProducer,
                                  RedisSnapshotSampler sampler, Set<String> trustedSelectors, ReleaseEvidence releases,
                                  boolean timelineEnabled) {
        this.settings = settings;
        this.releases = releases;
        this.timelineEnabled = timelineEnabled;
        this.openProducer = openProducer;
        spool = settings.spool() == null ? null : new SnapshotKafkaSpool(settings.spool(), trustedSelectors, dropped::add);
        for (int i = 0; i < settings.senders(); i++) {
            workers.add(Thread.ofPlatform().daemon().name("ngwi-kafka-snapshot-" + i).start(this::publish));
        }
        if (sampler != null) {
            workers.add(Thread.ofPlatform().daemon().name("ngwi-kafka-receipts").start(() -> consumeReceipts(sampler)));
        }
    }

    static Map<String, Object> producerConfig(Settings settings) {
        var config = settings.clientConfig();
        config.put(ProducerConfig.ACKS_CONFIG, "all");
        config.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        config.put(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION, settings.senders());
        config.put(ProducerConfig.BUFFER_MEMORY_CONFIG, 4L * 1024 * 1024);
        config.put(ProducerConfig.MAX_REQUEST_SIZE_CONFIG, 1024 * 1024);
        config.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 1000L);
        config.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 1500);
        config.put(ProducerConfig.LINGER_MS_CONFIG, 0L);
        config.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, (int) settings.deliveryTimeout().toMillis());
        return config;
    }

    @Override public int protocolVersion() {
        if (timelineEnabled) return WorkerRequest.TIMELINE_PROTOCOL_VERSION;
        return releases == null ? WorkerRequest.PROTOCOL_VERSION : WorkerRequest.CLASSIFIED_PROTOCOL_VERSION;
    }

    @Override public Set<BankOperation> dispatch(List<Capture> captures,
                                                  Map<BankOperation, SnapshotSampler.Reservation> reservations) {
        return dispatch(captures, reservations, null);
    }

    @Override public Set<BankOperation> dispatch(List<Capture> captures,
                                                  Map<BankOperation, SnapshotSampler.Reservation> reservations,
                                                  WorkerResult result) {
        return dispatch(captures, reservations, result, null);
    }

    @Override public Set<BankOperation> dispatch(List<Capture> captures,
                                                Map<BankOperation, SnapshotSampler.Reservation> reservations,
                                                WorkerResult result, RunEvidence.Trace trace) {
        FailureContext context = classify(captures, result, releases);
        var timeline = timeline(captures, result, trace);
        var transferred = EnumSet.noneOf(BankOperation.class);
        synchronized (intake) {
            for (int i = 0; i < captures.size(); i++) {
                var capture = captures.get(i);
                var snapshot = capture.snapshot();
                if (!running) {
                    dropped.increment();
                } else if (snapshot.outcome() == Outcome.FAILURE) {
                    if (queued() == settings.queueCapacity()) {
                        if (successes.pollFirst() == null) {
                            dropped.increment();
                            continue;
                        }
                        // An evicted reservation expires naturally. Intake performs no Redis I/O.
                        dropped.increment();
                    }
                    failures.addLast(new Task(capture, i, null, context));
                } else if (queued() >= settings.queueCapacity()
                        || successes.size() >= settings.queueCapacity() - Math.ceilDiv(settings.queueCapacity(), 4)) {
                    dropped.increment();
                } else {
                    var reservation = reservations.get(snapshot.operation());
                    successes.addLast(new Task(capture, i, reservation, null));
                    if (reservation != null) transferred.add(snapshot.operation());
                }
            }
            if (timeline != null) {
                if (!running || timelines.size() >= Math.max(1, settings.queueCapacity() / 4)) droppedTimelines.increment();
                else timelines.addLast(timeline);
            }
            intake.notifyAll();
        }
        return transferred;
    }

    private Timeline timeline(List<Capture> captures, WorkerResult result, RunEvidence.Trace trace) {
        if (!timelineEnabled || result == null || trace == null) return null;
        try {
            var script = result.script();
            var run = new HtmlSnapshot.RunIdentity(result.runId(), script.bankId(), script.scriptVersion(),
                    script.artifactRevision(), script.artifactDigest());
            var observations = new ArrayList<RunEvidence.Observation>();
            for (int i = 0; i < captures.size(); i++)
                observations.add(RunEvidence.Observation.from(i, captures.get(i).snapshot()));
            if (trace.hasUnlinkedCaptures(observations))
                trace = trace.withoutSnapshots();
            return new Timeline(new RunEvidence(1, 1, run, RunEvidence.Terminal.valueOf(result.status().name()),
                    trace, observations));
        } catch (RuntimeException ignored) {
            droppedTimelines.increment();
            return null;
        }
    }

    static FailureContext classify(List<Capture> captures, WorkerResult result, ReleaseEvidence releases) {
        if (result == null || releases == null || result.protocolVersion() < WorkerRequest.CLASSIFIED_PROTOCOL_VERSION
                || result.scriptFailure() == null || !result.scriptFailure().cleanupFailures().isEmpty()) return null;
        var failure = result.scriptFailure();
        var matching = captures.stream().map(Capture::snapshot)
                .filter(s -> s.outcome() == Outcome.FAILURE && s.operation() == failure.operation()).toList();
        if (matching.size() != 1 || captures.stream().filter(c -> c.snapshot().outcome() == Outcome.FAILURE).count() != 1) {
            return null;
        }
        var run = matching.getFirst().run();
        var artifact = result.script();
        if (!result.runId().equals(run.runId()) || !artifact.bankId().equals(run.bankId())
                || !artifact.scriptVersion().equals(run.scriptVersion())
                || !artifact.artifactRevision().equals(run.artifactRevision())
                || !artifact.artifactDigest().equals(run.artifactDigest())) return null;
        return releases.classify(run.artifactDigest(), failure.operation(), failure.failureReason(), failure.stepId());
    }

    private int queued() {
        return successes.size() + failures.size();
    }

    private Delivery take() throws InterruptedException {
        synchronized (intake) {
            while (running && queued() == 0 && timelines.isEmpty() && spool == null) intake.wait();
            if (!running) return null;
            if (queued() == 0) return timelines.pollFirst();
            return failures.isEmpty() ? successes.removeFirst() : failures.removeFirst();
        }
    }

    private void publish() {
        try {
            while (running) {
                Delivery task = take();
                if (task instanceof Task snapshot) send(snapshot);
                if (task instanceof Timeline manifest) send(manifest);
                if (running && spool != null && !replay() && task == null) {
                    synchronized (intake) {
                        if (running && queued() == 0) intake.wait(250);
                    }
                }
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private void send(Timeline manifest) throws InterruptedException {
        try {
            var evidence = manifest.evidence();
            byte[] payload = SnapshotReceipts.JSON.writeValueAsBytes(evidence);
            if (payload.length > RunEvidence.MAX_BYTES
                    || !send(producer(), RunEvidence.OBSERVED, evidence.run().bankId(), payload, evidence.run().runId())) droppedTimelines.increment();
        } catch (RuntimeException ignored) {
            droppedTimelines.increment();
        }
    }

    private void send(Task task) throws InterruptedException {
        var observation = SnapshotSubmission.from(task.capture(), task.number());
        var legacy = new SnapshotKafkaEvents.Observed(SnapshotKafkaEvents.VERSION,
                SnapshotKafkaEvents.id("observed", observation.run().runId(), task.number()), observation);
        SnapshotKafkaEvents.ObservationEvent event = task.failureContext() == null ? legacy
                : new SnapshotKafkaEvents.ClassifiedObservation(2, legacy, task.failureContext());
        byte[] payload;
        try {
            payload = SnapshotReceipts.JSON.writeValueAsBytes(event);
            if (payload.length > SnapshotKafkaEvents.MAX_OBSERVED_BYTES) {
                dropBeforeSend(task);
                return;
            }
        } catch (RuntimeException error) {
            dropBeforeSend(task);
            return;
        }

        if (spool != null && spool.hasPending()) {
            // Bind only in memory. Replays use the existing Redis mapping if it still lives.
            if (task.reservation() != null) bind(task);
            spool.append(event, payload);
            return;
        }

        Producer<String, byte[]> client;
        try {
            client = producer();
        } catch (RuntimeException error) {
            if (spool == null) dropBeforeSend(task);
            else {
                bind(task);
                defer(event, payload);
            }
            return;
        }
        bind(task);
        if (!send(client, event.topic(), observation.run().bankId(), payload, observation.run().runId()) && spool != null) defer(event, payload);
    }

    private void bind(Task task) {
        if (task.reservation() == null) return;
        try {
            task.reservation().bindReceipt(SnapshotReceipts.expected(task.capture(), task.number()));
        } catch (RuntimeException error) {
            // An uncertain binding must not prevent delivery or release a live lease.
        }
    }

    private void defer(SnapshotKafkaEvents.ObservationEvent event, byte[] payload) {
        spool.defer();
        spool.append(event, payload);
    }

    private boolean replay() throws InterruptedException {
        var next = spool.take();
        if (next == null) return false;
        boolean acknowledged = false;
        try {
            acknowledged = send(producer(), next.topic(), next.key(), next.payload(), null);
        } catch (RuntimeException error) {
            unconfirmed.increment();
        } finally {
            spool.complete(next, acknowledged);
        }
        return true;
    }

    private boolean send(Producer<String, byte[]> client, String topic, String key, byte[] payload, UUID run) throws InterruptedException {
        try (var span = RepairTelemetry.linked("kafka.publish", RepairTelemetry.anchor("run", run))) {
            span.identity(null, run);
            var record = new ProducerRecord<>(topic, key, payload);
            String trace = RepairTelemetry.header();
            if (trace != null) record.headers().add("traceparent", trace.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            try {
                boolean sent = sendRecord(client, record);
                if (!sent) span.outcome("retry");
                return sent;
            } catch (RuntimeException error) {
                span.outcome("retry");
                throw error;
            }
        }
    }

    private boolean sendRecord(Producer<String, byte[]> client, ProducerRecord<String,byte[]> record) throws InterruptedException {
        try {
            var send = client.send(record);
            try {
                send.get(settings.deliveryTimeout().toMillis() + 1000, TimeUnit.MILLISECONDS);
            } catch (TimeoutException error) {
                // Keep the slot and the spool entry protected while the producer still owns the send.
                while (running && !send.isDone()) Thread.sleep(100);
                if (!send.isDone()) return false;
                send.get();
            }
            return true;
        } catch (ExecutionException | RuntimeException error) {
            unconfirmed.increment();
            return false;
        }
    }

    private Producer<String, byte[]> producer() {
        synchronized (producerStart) {
            if (!running) throw new IllegalStateException("Snapshot Kafka delivery is closed");
            var client = producer.get();
            if (client == null) {
                // Kafka client construction can resolve broker names and read TLS configuration.
                client = openProducer.get();
                producer.set(client);
                if (!running) {
                    closeProducer(Duration.ZERO);
                    throw new IllegalStateException("Snapshot Kafka delivery is closed");
                }
            }
            return client;
        }
    }

    private void closeProducer(Duration timeout) {
        var client = producer.getAndSet(null);
        if (client != null) client.close(timeout);
    }

    private void dropBeforeSend(Task task) {
        dropped.increment();
        if (task.reservation() != null) {
            try {
                task.reservation().releaseAfterStorage();
            } catch (RuntimeException ignored) {
                // The sampling lease remains bounded even when release fails.
            }
        }
    }

    private void consumeReceipts(RedisSnapshotSampler sampler) {
        var config = settings.clientConfig();
        config.put(ConsumerConfig.GROUP_ID_CONFIG, settings.receiptGroup());
        config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        config.put(ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG, false);
        config.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        config.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 1);
        config.put(ConsumerConfig.FETCH_MAX_BYTES_CONFIG, 1024 * 1024);
        config.put(ConsumerConfig.MAX_PARTITION_FETCH_BYTES_CONFIG, 64 * 1024);
        while (running) {
            try {
                var consumer = new KafkaConsumer<>(config, new StringDeserializer(), new ByteArrayDeserializer());
                receipts = consumer;
                try {
                    consumer.subscribe(List.of(SnapshotKafkaEvents.STORED));
                    while (running) {
                        for (var record : consumer.poll(Duration.ofMillis(500))) {
                            if (!running) return;
                            var partition = new TopicPartition(record.topic(), record.partition());
                            var receipt = SnapshotReceipts.decode(record.key(), record.value());
                            if (receipt == null || sampler.acceptReceipt(receipt)) {
                                consumer.commitSync(Map.of(partition, new OffsetAndMetadata(record.offset() + 1)),
                                        COMMIT_TIMEOUT);
                            } else {
                                consumer.seek(partition, record.offset());
                                Thread.sleep(500);
                            }
                        }
                    }
                } finally {
                    receipts = null;
                    consumer.close(CLOSE_TIMEOUT);
                }
            } catch (WakeupException error) {
                if (!running) return;
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException error) {
                if (running) LOG.warn("Snapshot Kafka receipt consumer will reconnect");
            }
            if (running) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    public int queuedSnapshots() {
        synchronized (intake) {
            return queued();
        }
    }

    public long droppedRunEvidence() { return droppedTimelines.sum(); }
    public long droppedSnapshots() { return dropped.sum(); }
    public long unconfirmedSnapshots() { return unconfirmed.sum(); }

    @Override public void close() {
        synchronized (intake) {
            if (!running) return;
            running = false;
            dropped.add(queued());
            successes.clear();
            failures.clear();
            droppedTimelines.add(timelines.size());
            timelines.clear();
            intake.notifyAll();
        }
        var consumer = receipts;
        if (consumer != null) consumer.wakeup();
        try {
            closeProducer(CLOSE_TIMEOUT);
        } catch (RuntimeException error) {
            LOG.warn("Snapshot Kafka producer could not close cleanly");
        }
        var deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        try {
            for (Thread worker : workers) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                worker.join(Duration.ofNanos(remaining));
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
        workers.stream().filter(Thread::isAlive).forEach(Thread::interrupt);
        if (spool != null) spool.close();
        if (dropped.sum() != 0 || unconfirmed.sum() != 0) {
            LOG.info("Snapshot Kafka delivery stopped dropped={} unconfirmed={}", dropped.sum(), unconfirmed.sum());
        }
    }
}
