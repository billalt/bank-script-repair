package local.bankscriptrepair.snapshot;

import local.bankscriptrepair.observability.RepairTelemetry;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents;
import local.bankscriptrepair.hintsdk.RunEvidence;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "snapshot.kafka.enabled", havingValue = "true")
final class SnapshotKafkaConsumer {
    private static final Logger LOG = LoggerFactory.getLogger(SnapshotKafkaConsumer.class);

    private final SnapshotIngestion ingestion;
    private final KafkaTemplate<String, byte[]> kafka;
    private final String dlqTopic;
    private final RunEvidenceStore runEvidence;

    SnapshotKafkaConsumer(SnapshotIngestion ingestion, KafkaTemplate<String, byte[]> kafka, RunEvidenceStore runEvidence,
                          @Value("${snapshot.kafka.observed-topic:" + SnapshotKafkaEvents.OBSERVED + "}") String inputTopic,
                          @Value("${snapshot.kafka.dlq-topic:" + SnapshotKafkaEvents.DLQ + "}") String dlqTopic) {
        if (!SnapshotKafkaConfiguration.validIngressTopics(inputTopic, dlqTopic)) {
            throw new IllegalArgumentException("Snapshot Kafka input, DLQ, and outbox topics must be distinct");
        }
        var factory = kafka.getProducerFactory();
        var options = factory.getConfigurationProperties();
        String acks = String.valueOf(options.get(ProducerConfig.ACKS_CONFIG));
        boolean idempotent = Boolean.parseBoolean(String.valueOf(options.get(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG)));
        if (factory.transactionCapable() || !idempotent || !("all".equals(acks) || "-1".equals(acks))) {
            throw new IllegalArgumentException("Snapshot Kafka requires an idempotent nontransactional producer with acks=all");
        }
        this.ingestion = ingestion;
        this.kafka = kafka;
        this.dlqTopic = dlqTopic;
        this.runEvidence = runEvidence;
    }

    void consume(ConsumerRecord<String, byte[]> record, Acknowledgment acknowledgment) {
        var header = record.headers().lastHeader("traceparent");
        byte[] context = header == null || !RepairTelemetry.enabled() ? null : header.value();
        var parent = context == null || context.length != 55 ? null
                : RepairTelemetry.parse(new String(context, java.nio.charset.StandardCharsets.US_ASCII));
        try (var span = RepairTelemetry.linked("kafka.evidence.consume", parent)) {
            try {
                if (RunEvidence.OBSERVED.equals(record.topic())) {
                    var manifest = SnapshotIngestion.decodeRunEvidence(record.value());
                    if (manifest == null || !manifest.run().bankId().equals(record.key())) throw SnapshotFailure.invalid();
                    span.identity(null, manifest.run().runId());
                    runEvidence.store(manifest);
                } else {
                    var event = SnapshotIngestion.decodeObservation(record.topic(), record.value());
                    if (event == null || !event.matchesIdentity(record.key())) throw SnapshotFailure.invalid();
                    span.identity(null, event.observation().run().runId());
                    ingestion.store(event.observation(), true, event.failureContext());
                }
            } catch (SnapshotFailure failure) {
                if (!failure.status.is4xxClientError()) {
                    span.outcome("retry");
                    throw failure;
                }
                span.outcome("rejected");
                reject(record, failure.code);
            }
        } catch (RuntimeException | ExecutionException | TimeoutException error) {
            LOG.warn("Snapshot Kafka delivery deferred partition={} offset={}", record.partition(), record.offset());
            acknowledgment.nack(Duration.ofSeconds(ThreadLocalRandom.current().nextLong(2, 5)));
            return;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            acknowledgment.nack(Duration.ofSeconds(ThreadLocalRandom.current().nextLong(2, 5)));
            return;
        }
        acknowledgment.acknowledge();
    }

    private void reject(ConsumerRecord<String, byte[]> record, String reason)
            throws ExecutionException, InterruptedException, TimeoutException {
        byte[] payload = record.value();
        var event = new SnapshotKafkaEvents.Rejected(SnapshotKafkaEvents.VERSION,
                "rejected/" + record.topic() + "/" + record.partition() + "/" + record.offset(),
                record.topic(), record.partition(), record.offset(),
                payload == null ? null : SnapshotObjects.sha256(payload), reason);
        // A rejected record's key is untrusted input too.
        kafka.send(dlqTopic, event.eventId(), SnapshotIngestion.JSON.writeValueAsBytes(event))
                .get(11, TimeUnit.SECONDS);
    }
}
