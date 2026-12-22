package local.bankscriptrepair.incident;

import local.bankscriptrepair.observability.RepairTelemetry;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.InvalidOffsetException;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.SmartLifecycle;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.stereotype.Component;

import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents;
import local.bankscriptrepair.incident.FailureEvent.Rejected;
import local.bankscriptrepair.incident.FailureEvent.Rejection;

@Component
@ConditionalOnProperty(name = "incident.kafka.enabled", havingValue = "true")
final class IncidentConsumer implements SmartLifecycle, HealthIndicator {
    private static final Logger LOG = LoggerFactory.getLogger(IncidentConsumer.class);
    static final String SOURCE = SnapshotKafkaEvents.FAILURE_STORED;
    private static final Duration OFFSET_TIMEOUT = Duration.ofSeconds(5);
    private final ConsumerFactory<String, byte[]> factory;
    private final IncidentIntake intake;
    private final IncidentPublishing publishing;
    private final String group;
    private final String source;
    private volatile Consumer<String, byte[]> consumer;
    private volatile boolean running;
    private volatile boolean joined;
    private Thread worker;

    IncidentConsumer(ConsumerFactory<String, byte[]> factory, IncidentIntake intake, IncidentPublishing publishing,
                     @Value("${incident.kafka.group:ngwi-incident-manager-v1}") String group,
                     @Value("${incident.kafka.normalized-failures:false}") boolean normalized,
                     @Value("${incident.kafka.classified-failures:false}") boolean classified) {
        this.factory = factory;
        this.intake = intake;
        this.publishing = publishing;
        this.group = group;
        this.source = classified ? SnapshotKafkaEvents.FAILURE_STORED_V3
                : normalized ? SnapshotKafkaEvents.FAILURE_STORED_V2 : SOURCE;
    }

    @Override public synchronized void start() {
        if (worker != null && worker.isAlive()) return;
        running = true;
        worker = Thread.ofPlatform().daemon().name("incident-kafka-intake").start(this::work);
    }

    @Override public synchronized void stop() {
        running = false;
        var current = consumer;
        if (current != null) current.wakeup();
        if (worker == null) return;
        try {
            if (!worker.join(Duration.ofSeconds(4))) {
                worker.interrupt();
                worker.join(Duration.ofSeconds(3));
            }
        } catch (InterruptedException error) {
            worker.interrupt();
            Thread.currentThread().interrupt();
        }
    }

    @Override public boolean isRunning() { return running; }
    @Override public Health health() { return running && joined ? Health.up().build() : Health.down().build(); }

    private void work() {
        var options = new Properties();
        options.setProperty(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        options.setProperty(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "none");
        options.setProperty(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        options.setProperty(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, "1");
        options.setProperty(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, "60000");
        options.setProperty(ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG, "false");
        while (running) {
            try {
                var client = factory.createConsumer(group, "", "", options);
                consumer = client;
                try {
                    consume(client);
                } finally {
                    joined = false;
                    consumer = null;
                    // Kafka needs an un-interrupted close to leave the consumer group.
                    boolean interrupted = Thread.interrupted();
                    try {
                        client.close(Duration.ofSeconds(2));
                    } finally {
                        if (interrupted) Thread.currentThread().interrupt();
                    }
                }
            } catch (InvalidOffsetException error) {
                LOG.error("Incident Kafka consumption stopped at an invalid committed offset");
                running = false;
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                running = false;
            } catch (RuntimeException error) {
                if (!running || Thread.currentThread().isInterrupted()) break;
                LOG.warn("Incident Kafka connection will retry");
                try {
                    Thread.sleep(Duration.ofSeconds(2));
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        running = false;
    }

    private void consume(Consumer<String, byte[]> client) throws InterruptedException {
        var retries = new HashMap<TopicPartition, Long>();
        client.subscribe(List.of(source), new ConsumerRebalanceListener() {
            @Override public void onPartitionsAssigned(Collection<TopicPartition> assigned) {
                if (!assigned.isEmpty()) {
                    var committed = client.committed(new HashSet<>(assigned), OFFSET_TIMEOUT);
                    var newPartitions = assigned.stream().filter(tp -> committed.get(tp) == null).toList();
                    if (!newPartitions.isEmpty()) client.seekToBeginning(newPartitions);
                }
                joined = true;
            }

            @Override public void onPartitionsRevoked(Collection<TopicPartition> revoked) {
                revoked.forEach(retries::remove);
            }

            @Override public void onPartitionsLost(Collection<TopicPartition> lost) {
                lost.forEach(retries::remove);
            }
        });
        while (running) {
            long now = System.nanoTime();
            var ready = retries.entrySet().stream().filter(item -> now - item.getValue() >= 0)
                    .map(Map.Entry::getKey).toList();
            if (!ready.isEmpty()) {
                client.resume(ready);
                ready.forEach(retries::remove);
            }
            observeLag(client);
            for (var record : client.poll(Duration.ofMillis(250))) {
                if (!running) return;
                var partition = new TopicPartition(record.topic(), record.partition());
                if (handled(record)) {
                    client.commitSync(Map.of(partition, new OffsetAndMetadata(record.offset() + 1)), OFFSET_TIMEOUT);
                } else {
                    client.seek(partition, record.offset());
                    client.pause(List.of(partition));
                    long seconds = ThreadLocalRandom.current().nextLong(2, 5);
                    retries.put(partition, System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds));
                    LOG.warn("Incident intake deferred partition={} offset={}", partition.partition(), record.offset());
                }
            }
        }
    }

    private volatile long observedLag = -1;
    private long lastLagSample;

    long observedLag() { return observedLag; }

    private void observeLag(org.apache.kafka.clients.consumer.Consumer<String, byte[]> client) {
        if (!RepairTelemetry.enabled() || System.nanoTime() - lastLagSample < TimeUnit.SECONDS.toNanos(5)) return;
        lastLagSample = System.nanoTime();
        try {
            observedLag = client.metrics().entrySet().stream()
                    .filter(entry -> entry.getKey().name().equals("records-lag-max"))
                    .map(entry -> entry.getValue().metricValue())
                    .filter(Number.class::isInstance).map(Number.class::cast)
                    .mapToLong(Number::longValue).max().orElse(-1);
        } catch (RuntimeException unavailable) {
            observedLag = -1;
        }
    }

    private boolean handled(ConsumerRecord<String, byte[]> record) throws InterruptedException {
        var header = record.headers().lastHeader("traceparent");
        byte[] context = header == null || !RepairTelemetry.enabled() ? null : header.value();
        var parent = context == null || context.length != 55 ? null
                : RepairTelemetry.parse(new String(context, java.nio.charset.StandardCharsets.US_ASCII));
        try (var span = RepairTelemetry.linked("kafka.failure.consume", parent)) {
            try {
                var event = FailureEvent.decode(record.topic(), record.key(), record.value());
                span.identity(null, event.runId());
                try {
                    intake.accept(event, new IncidentIntake.Source(record.topic(), record.partition(), record.offset()));
                } catch (RuntimeException error) {
                    span.outcome("retry");
                    throw error;
                }
            } catch (Rejected rejected) {
                span.outcome("rejected");
                var rejection = RejectionRecord.from(record, rejected.reason);
                publishing.send(IncidentPublishing.DLQ, rejection.eventId(), FailureEvent.JSON.writeValueAsBytes(rejection));
            }
            return true;
        } catch (WakeupException error) {
            throw error;
        } catch (RuntimeException | ExecutionException | TimeoutException error) {
            return false;
        }
    }

    record RejectionRecord(int schemaVersion, String eventId, String sourceTopic, Integer sourcePartition,
                           Long sourceOffset, String payloadSha256, Rejection reason) {
        static RejectionRecord from(ConsumerRecord<String, byte[]> record, Rejection reason) {
            return new RejectionRecord(1, id(record.topic(), record.partition(), record.offset()), record.topic(),
                    record.partition(), record.offset(), record.value() == null ? null : FailureEvent.digest(record.value()), reason);
        }

        static String id(String topic, int partition, long offset) {
            return "rejected/" + topic + "/" + partition + "/" + offset;
        }
    }
}
