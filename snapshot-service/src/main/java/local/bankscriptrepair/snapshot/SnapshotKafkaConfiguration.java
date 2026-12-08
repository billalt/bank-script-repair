package local.bankscriptrepair.snapshot;

import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents;
import local.bankscriptrepair.hintsdk.RunEvidence;

import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Properties;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.InvalidOffsetException;
import org.apache.kafka.common.TopicPartition;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.listener.AcknowledgingMessageListener;
import org.springframework.kafka.listener.CommonContainerStoppingErrorHandler;
import org.springframework.kafka.listener.ConsumerAwareRebalanceListener;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.KafkaMessageListenerContainer;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.util.backoff.FixedBackOff;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "snapshot.kafka.enabled", havingValue = "true")
class SnapshotKafkaConfiguration {
    static boolean validIngressTopics(String observed, String dlq) {
        return validIngressTopic(observed) && validIngressTopic(dlq) && !observed.equals(dlq)
                && !SnapshotKafkaEvents.OBSERVED_V2.equals(dlq) && !RunEvidence.OBSERVED.equals(observed)
                && !RunEvidence.OBSERVED.equals(dlq);
    }

    private static boolean validIngressTopic(String topic) {
        return topic.matches("[A-Za-z0-9._-]{1,249}") && !topic.equals(".") && !topic.equals("..")
                && !topic.equals(SnapshotKafkaEvents.STORED) && !topic.equals(SnapshotKafkaEvents.FAILURE_STORED)
                && !topic.equals(SnapshotKafkaEvents.FAILURE_STORED_V2) && !topic.equals(SnapshotKafkaEvents.FAILURE_STORED_V3)
                && !topic.equals(RunEvidence.STORED);
    }

    @Bean
    KafkaMessageListenerContainer<String, byte[]> snapshotKafkaListener(
            ConsumerFactory<String, byte[]> consumers, SnapshotKafkaConsumer listener,
            DefaultErrorHandler snapshotKafkaErrorHandler,
            @Value("${snapshot.kafka.observed-topic:" + SnapshotKafkaEvents.OBSERVED + "}") String topic,
            @Value("${snapshot.kafka.group-id:ngwi-snapshot-storage-v1}") String group,
            @Value("${snapshot.kafka.classified-failures:false}") boolean classified,
            @Value("${snapshot.kafka.run-evidence:false}") boolean timeline) {
        var topics = new java.util.LinkedHashSet<String>();
        topics.add(topic);
        if (classified) topics.add(SnapshotKafkaEvents.OBSERVED_V2);
        if (timeline) topics.add(RunEvidence.OBSERVED);
        var properties = new ContainerProperties(topics.toArray(String[]::new));
        properties.setGroupId(group);
        properties.setPollTimeout(1000);
        properties.setAckMode(ContainerProperties.AckMode.MANUAL_IMMEDIATE);
        properties.setAssignmentCommitOption(ContainerProperties.AssignmentCommitOption.NEVER);
        properties.setSyncCommits(true);
        properties.setAsyncAcks(false);
        var consumerOptions = new Properties();
        consumerOptions.setProperty(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        consumerOptions.setProperty(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "none");
        consumerOptions.setProperty(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        properties.setKafkaConsumerProperties(consumerOptions);
        properties.setConsumerRebalanceListener(new ConsumerAwareRebalanceListener() {
            @Override
            public void onPartitionsAssigned(Consumer<?, ?> consumer, Collection<TopicPartition> partitions) {
                if (partitions.isEmpty()) return;
                var offsets = consumer.committed(new HashSet<>(partitions), Duration.ofSeconds(5));
                var newPartitions = partitions.stream().filter(partition -> offsets.get(partition) == null).toList();
                if (!newPartitions.isEmpty()) consumer.seekToBeginning(newPartitions);
            }
        });
        // The direct listener avoids the annotated adapter's position lookup before assignment initialization.
        properties.setMessageListener((AcknowledgingMessageListener<String, byte[]>) listener::consume);
        var container = new KafkaMessageListenerContainer<>(consumers, properties);
        container.setCommonErrorHandler(snapshotKafkaErrorHandler);
        return container;
    }

    @Bean
    DefaultErrorHandler snapshotKafkaErrorHandler() {
        // An unexpected listener failure must never be treated as a successful recovery.
        var stop = new CommonContainerStoppingErrorHandler();
        var handler = new DefaultErrorHandler(new FixedBackOff(2000, FixedBackOff.UNLIMITED_ATTEMPTS)) {
            @Override
            public void handleOtherException(Exception error, Consumer<?, ?> consumer,
                                             MessageListenerContainer container, boolean batchListener) {
                if (error instanceof InvalidOffsetException) {
                    stop.handleOtherException(error, consumer, container, batchListener);
                    return;
                }
                super.handleOtherException(error, consumer, container, batchListener);
            }
        };
        handler.setClassifications(Map.of(), true);
        handler.setAckAfterHandle(false);
        return handler;
    }
}
