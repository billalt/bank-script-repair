package local.bankscriptrepair.incident;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "incident.kafka.enabled", havingValue = "true")
class IncidentPublishing {
    static final String REQUESTS = "ngwi.incident.diagnosis-requested.v1";
    static final String DLQ = "ngwi.incident.failure.dlq.v1";
    private static final Logger LOG = LoggerFactory.getLogger(IncidentPublishing.class);
    private final KafkaTemplate<String, byte[]> kafka;
    private final IncidentOutbox outbox;

    IncidentPublishing(KafkaTemplate<String, byte[]> kafka, IncidentOutbox outbox) {
        var factory = kafka.getProducerFactory();
        var options = factory.getConfigurationProperties();
        String acks = String.valueOf(options.get(ProducerConfig.ACKS_CONFIG));
        if (factory.transactionCapable() || !("all".equals(acks) || "-1".equals(acks))
                || !Boolean.parseBoolean(String.valueOf(options.get(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG)))) {
            throw new IllegalArgumentException("Incident publishing requires a nontransactional idempotent producer with acks=all");
        }
        this.kafka = kafka;
        this.outbox = outbox;
    }

    void send(String topic, String key, byte[] payload) throws InterruptedException, ExecutionException, TimeoutException {
        kafka.send(topic, key, payload).get(11, TimeUnit.SECONDS);
    }

    @Scheduled(fixedDelay = 250)
    void publish() {
        try {
            for (int i = 0; i < 32 && !Thread.currentThread().isInterrupted(); i++) {
                var next = outbox.claim();
                if (next.isEmpty() || !publish(next.get())) break;
            }
        } catch (RuntimeException error) {
            LOG.warn("Incident outbox database operation deferred");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean publish(IncidentOutbox.Claim claim) throws InterruptedException {
        try {
            send(REQUESTS, claim.key(), claim.payload());
        } catch (ExecutionException | TimeoutException | RuntimeException error) {
            outbox.retry(claim);
            return false;
        }
        outbox.sent(claim);
        return true;
    }
}
