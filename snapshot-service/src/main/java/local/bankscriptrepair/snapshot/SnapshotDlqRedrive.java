package local.bankscriptrepair.snapshot;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.OffsetOutOfRangeException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents.ObservationEvent;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents.Rejected;

/** One explicitly selected DLQ record. Uses direct assignment and never writes consumer offsets. */
final class SnapshotDlqRedrive {
    private static final Duration FETCH_TIMEOUT = Duration.ofSeconds(8);
    private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(1);
    private static final Set<String> REASONS = Set.of("INVALID_SNAPSHOT_REQUEST", "SNAPSHOT_REQUEST_TOO_LARGE",
            "OBSERVATION_ID_CONFLICT");

    private SnapshotDlqRedrive() {}

    static int run(String[] args, Map<String, String> environment, PrintStream out, PrintStream err) {
        int partition;
        long offset;
        try {
            if (args.length != 3) throw new IllegalArgumentException();
            partition = Integer.parseInt(args[1]);
            offset = Long.parseLong(args[2]);
            if (partition < 0 || offset < 0) throw new IllegalArgumentException();
        } catch (IllegalArgumentException error) {
            err.println("Usage: java -jar snapshot-service.jar redrive <dlq-partition> <dlq-offset>");
            return 2;
        }
        try {
            String sourceTopic = environment.getOrDefault("SNAPSHOT_KAFKA_OBSERVED_TOPIC", SnapshotKafkaEvents.OBSERVED);
            String dlqTopic = environment.getOrDefault("SNAPSHOT_KAFKA_DLQ_TOPIC", SnapshotKafkaEvents.DLQ);
            if (!SnapshotKafkaConfiguration.validIngressTopics(sourceTopic, dlqTopic)) {
                throw new RedriveFailure("Invalid snapshot Kafka topic configuration");
            }
            var config = new Properties();
            config.setProperty("bootstrap.servers", environment.getOrDefault("SNAPSHOT_KAFKA_BOOTSTRAP", "127.0.0.1:19092"));
            String configPath = environment.get("SNAPSHOT_REDRIVE_KAFKA_CONFIG");
            if (configPath != null) {
                try (var file = Files.newInputStream(Path.of(configPath))) {
                    config.load(file);
                }
            }
            var selectors = Arrays.stream(environment.getOrDefault("SNAPSHOT_TRUSTED_SELECTORS", "").split(","))
                    .map(String::strip).filter(token -> !token.isEmpty()).collect(Collectors.toUnmodifiableSet());
            if (selectors.size() > 512 || selectors.stream().anyMatch(selector ->
                    !selector.matches("[A-Za-z_][A-Za-z0-9_-]{0,63}") || selector.startsWith("ngwi-alias-"))) {
                throw new RedriveFailure("Invalid trusted selector configuration");
            }

            // Apply safety and acknowledgment options after loading the operator's client settings.
            config.remove("group.id");
            config.remove("group.instance.id");
            config.remove("transactional.id");
            config.setProperty("enable.auto.commit", "false");
            config.setProperty("auto.offset.reset", "none");
            config.setProperty("allow.auto.create.topics", "false");
            config.setProperty("isolation.level", "read_committed");
            config.setProperty("max.poll.records", "16");
            config.setProperty("fetch.max.bytes", "4194304");
            config.setProperty("max.partition.fetch.bytes", "1048576");
            config.setProperty("default.api.timeout.ms", "8000");
            config.setProperty("acks", "all");
            config.setProperty("enable.idempotence", "true");
            config.setProperty("max.block.ms", "2000");
            config.setProperty("request.timeout.ms", "5000");
            config.setProperty("delivery.timeout.ms", "10000");
            var reader = new KafkaConsumer<>(config, new StringDeserializer(), new ByteArrayDeserializer());
            try {
                var writer = new KafkaProducer<>(config, new StringSerializer(), new ByteArraySerializer());
                try {
                    var eventId = redrive(reader, writer, dlqTopic, sourceTopic, partition, offset, selectors);
                    out.println("Kafka acknowledged " + eventId);
                } finally {
                    writer.close(CLOSE_TIMEOUT);
                }
            } finally {
                reader.close(CLOSE_TIMEOUT);
            }
            return 0;
        } catch (RedriveFailure error) {
            err.println(error.getMessage());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            err.println("Snapshot redrive interrupted");
        } catch (IOException | ExecutionException | TimeoutException | RuntimeException error) {
            err.println("Snapshot redrive could not confirm publication. Check Kafka access and retry the same coordinates.");
        }
        return 1;
    }

    static String redrive(Consumer<String, byte[]> reader, Producer<String, byte[]> writer, String dlqTopic,
                          String sourceTopic, int dlqPartition, long dlqOffset, Set<String> selectors)
            throws ExecutionException, InterruptedException, TimeoutException {
        var rejectedRecord = readExact(reader, new TopicPartition(dlqTopic, dlqPartition), dlqOffset);
        var rejected = decodeRejection(rejectedRecord, sourceTopic);
        var source = readExact(reader, new TopicPartition(sourceTopic, rejected.sourcePartition()), rejected.sourceOffset());
        var event = validateSource(source, rejected, selectors);
        writer.send(new ProducerRecord<>(sourceTopic, event.observation().run().bankId(), source.value()))
                .get(11, TimeUnit.SECONDS);
        return event.eventId();
    }

    static Rejected decodeRejection(ConsumerRecord<String, byte[]> record, String sourceTopic) {
        try {
            if (record.value() == null || record.value().length > 4096) throw SnapshotFailure.invalid();
            var event = SnapshotIngestion.decode(record.value(), Rejected.class);
            if (event == null || event.schemaVersion() != SnapshotKafkaEvents.VERSION
                    || !sourceTopic.equals(event.sourceTopic()) || event.sourcePartition() == null
                    || event.sourcePartition() < 0 || event.sourceOffset() == null || event.sourceOffset() < 0
                    || event.reason() == null || !REASONS.contains(event.reason())
                    || event.payloadSha256() == null || !event.payloadSha256().matches("[a-f0-9]{64}")) {
                throw SnapshotFailure.invalid();
            }
            String expectedId = "rejected/" + sourceTopic + "/" + event.sourcePartition() + "/" + event.sourceOffset();
            if (!expectedId.equals(event.eventId()) || !expectedId.equals(record.key())) throw SnapshotFailure.invalid();
            return event;
        } catch (SnapshotFailure error) {
            throw new RedriveFailure("DLQ record has no valid redrive reference");
        }
    }

    static ObservationEvent validateSource(ConsumerRecord<String, byte[]> source, Rejected rejected, Set<String> selectors) {
        byte[] payload = source.value();
        if (!source.topic().equals(rejected.sourceTopic()) || source.partition() != rejected.sourcePartition()
                || source.offset() != rejected.sourceOffset() || payload == null
                || payload.length > SnapshotKafkaEvents.MAX_OBSERVED_BYTES
                || !SnapshotObjects.sha256(payload).equals(rejected.payloadSha256())) {
            throw new RedriveFailure("Retained source does not match the DLQ reference");
        }
        try {
            var event = SnapshotIngestion.decodeObservation(source.topic(), payload);
            if (event == null || !event.matchesIdentity(source.key())) throw SnapshotFailure.invalid();
            SnapshotIngestion.validate(event.observation(), selectors);
            return event;
        } catch (SnapshotFailure error) {
            throw new RedriveFailure("Retained source fails snapshot validation");
        }
    }

    private static ConsumerRecord<String, byte[]> readExact(Consumer<String, byte[]> reader, TopicPartition partition,
                                                             long offset) {
        long deadline = System.nanoTime() + FETCH_TIMEOUT.toNanos();
        var partitions = List.of(partition);
        reader.assign(partitions);
        long earliest = reader.beginningOffsets(partitions, remaining(deadline)).get(partition);
        long latest = reader.endOffsets(partitions, remaining(deadline)).get(partition);
        if (offset < earliest || offset >= latest) throw missing();
        reader.seek(partition, offset);
        try {
            while (System.nanoTime() - deadline < 0) {
                Duration wait = remaining(deadline);
                var records = reader.poll(wait.compareTo(Duration.ofMillis(250)) > 0 ? Duration.ofMillis(250) : wait);
                for (var record : records.records(partition)) {
                    if (record.offset() == offset) return record;
                    if (record.offset() > offset) throw missing();
                }
            }
        } catch (OffsetOutOfRangeException error) {
            throw missing();
        }
        throw missing();
    }

    private static Duration remaining(long deadline) {
        return Duration.ofNanos(Math.max(1, deadline - System.nanoTime()));
    }

    private static RedriveFailure missing() {
        return new RedriveFailure("Requested Kafka record is unavailable at the exact retained offset");
    }

    static final class RedriveFailure extends RuntimeException {
        RedriveFailure(String message) {
            super(message);
        }
    }
}
