package local.bankscriptrepair.snapshot;

import java.util.UUID;
import java.util.concurrent.ExecutionException;
import local.bankscriptrepair.observability.RepairTelemetry;
import org.apache.kafka.clients.producer.ProducerRecord;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "snapshot.kafka.enabled", havingValue = "true")
final class SnapshotOutboxPublisher {
    private static final Logger LOG = LoggerFactory.getLogger(SnapshotOutboxPublisher.class);
    private final SnapshotOutbox outbox;
    private final KafkaTemplate<String, byte[]> kafka;
    private long nextBacklogWarning = System.nanoTime();
    private long nextDatabaseWarning = System.nanoTime();

    SnapshotOutboxPublisher(SnapshotOutbox outbox, KafkaTemplate<String, byte[]> kafka) {
        this.outbox = outbox;
        this.kafka = kafka;
    }

    @Scheduled(fixedDelay = 250)
    void publish() {
        try {
            for (int i = 0; i < 32 && !Thread.currentThread().isInterrupted(); i++) {
                var next = outbox.claim();
                if (next.isEmpty() || !publish(next.get())) break;
            }
            if (System.nanoTime() - nextBacklogWarning >= 0) {
                nextBacklogWarning = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
                if (outbox.hasDelayedFailures()) {
                    LOG.warn("Snapshot outbox has unpublished failure events older than one minute");
                }
            }
        } catch (RuntimeException error) {
            // The lease remains recoverable if any database result is uncertain.
            if (System.nanoTime() - nextDatabaseWarning >= 0) {
                LOG.warn("Snapshot outbox database operation deferred");
                nextDatabaseWarning = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean publish(SnapshotOutbox.Claim claim) throws InterruptedException {
        UUID run = observedRun(claim);
        try (var span = RepairTelemetry.linked("kafka.snapshot.publish", RepairTelemetry.anchor("run", run))) {
            span.identity(null, run);
            try {
                var message = new ProducerRecord<>(claim.topic(), claim.key(), claim.payload());
                String trace = RepairTelemetry.header();
                if (trace != null) message.headers().add("traceparent", trace.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                kafka.send(message).get(11, TimeUnit.SECONDS);
            } catch (ExecutionException | TimeoutException | RuntimeException error) {
                span.outcome("retry");
                outbox.retry(claim);
                return false;
            }
        }
        outbox.sent(claim);
        return true;
    }
    private static UUID observedRun(SnapshotOutbox.Claim claim) {
        if (!RepairTelemetry.enabled()) return null;
        try {
            var payload = SnapshotIngestion.JSON.readTree(claim.payload());
            var stored = payload.has("stored") ? payload.path("stored") : payload;
            return UUID.fromString(stored.path("run").path("runId").asText());
        } catch (RuntimeException unavailable) {
            return null;
        }
    }
}
