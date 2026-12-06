package local.bankscriptrepair.incident;

import java.time.Duration;
import java.util.Properties;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.listener.AcknowledgingMessageListener;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.KafkaMessageListenerContainer;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = {"incident.kafka.enabled", "incident.diagnosis.enabled"}, havingValue = "true")
class DiagnosisNotifications {
    @Bean
    KafkaMessageListenerContainer<String, byte[]> diagnosisNotificationListener(ConsumerFactory<String, byte[]> factory,
            DiagnosisQueue queue, @Value("${incident.diagnosis.group:ngwi-incident-diagnosis-v1}") String group) {
        var properties = new ContainerProperties(IncidentPublishing.REQUESTS);
        properties.setGroupId(group);
        properties.setAckMode(ContainerProperties.AckMode.MANUAL_IMMEDIATE);
        properties.setPollTimeout(500);
        properties.setSyncCommitTimeout(Duration.ofSeconds(3));
        properties.setAssignmentCommitOption(ContainerProperties.AssignmentCommitOption.NEVER);
        var options = new Properties();
        options.setProperty(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        // These are wakeups. PostgreSQL polling covers lost or expired notifications.
        options.setProperty(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        options.setProperty(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, "1");
        properties.setKafkaConsumerProperties(options);
        properties.setMessageListener((AcknowledgingMessageListener<String, byte[]>) (record, ack) -> {
            try {
                queue.notify(record.key(), record.value());
            } catch (RuntimeException unavailable) {
                ack.nack(Duration.ofSeconds(2));
                return;
            }
            ack.acknowledge();
        });
        return new KafkaMessageListenerContainer<>(factory, properties);
    }
}
