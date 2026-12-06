package local.bankscriptrepair.incident;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

final class IncidentRedrive {
    private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(1);

    private IncidentRedrive() {}

    static int run(String[] args) {
        if (args.length != 3) return usage();
        int partition;
        long offset;
        try {
            partition = Integer.parseInt(args[1]);
            offset = Long.parseLong(args[2]);
            if (partition < 0 || offset < 0) return usage();
        } catch (NumberFormatException error) {
            return usage();
        }
        try {
            var config = new Properties();
            config.setProperty("bootstrap.servers", System.getenv().getOrDefault("INCIDENT_KAFKA_BOOTSTRAP", "127.0.0.1:19092"));
            var settings = System.getenv("INCIDENT_REDRIVE_KAFKA_CONFIG");
            if (settings != null) {
                try (var input = Files.newInputStream(Path.of(settings))) {
                    config.load(input);
                }
            }
            config.remove("group.id");
            config.remove("group.instance.id");
            config.remove("transactional.id");
            config.setProperty("enable.auto.commit", "false");
            config.setProperty("auto.offset.reset", "none");
            config.setProperty("isolation.level", "read_committed");
            config.setProperty("allow.auto.create.topics", "false");
            config.setProperty("max.poll.records", "1");
            config.setProperty("fetch.max.bytes", "1048576");
            config.setProperty("max.partition.fetch.bytes", "1048576");
            config.setProperty("acks", "all");
            config.setProperty("enable.idempotence", "true");
            config.setProperty("max.block.ms", "2000");
            config.setProperty("request.timeout.ms", "5000");
            config.setProperty("delivery.timeout.ms", "10000");
            var reader = new KafkaConsumer<>(config, new StringDeserializer(), new ByteArrayDeserializer());
            try {
                var writer = new KafkaProducer<>(config, new StringSerializer(), new ByteArraySerializer());
                try {
                    String id = redrive(reader, writer, partition, offset);
                    System.out.println("Kafka acknowledged " + id);
                } finally {
                    writer.close(CLOSE_TIMEOUT);
                }
            } finally {
                reader.close(CLOSE_TIMEOUT);
            }
            return 0;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            System.err.println("Incident redrive interrupted");
        } catch (InvalidReference error) {
            System.err.println("Incident DLQ reference is invalid, expired, or no longer retained");
        } catch (Exception error) {
            System.err.println("Incident redrive could not confirm publication");
        }
        return 1;
    }

    static String redrive(Consumer<String, byte[]> reader, Producer<String, byte[]> writer, int partition, long offset)
            throws Exception {
        var dlq = readExact(reader, new TopicPartition(IncidentPublishing.DLQ, partition), offset);
        var reference = reference(dlq);
        var source = readExact(reader, new TopicPartition(reference.sourceTopic(), reference.sourcePartition()),
                reference.sourceOffset());
        if (source.value() == null || !reference.payloadSha256().equals(FailureEvent.digest(source.value()))) {
            throw new InvalidReference();
        }
        FailureEvent event;
        try {
            event = FailureEvent.decode(source.topic(), source.key(), source.value());
            event.checkReplayWindow(Instant.now());
        } catch (FailureEvent.Rejected error) {
            throw new InvalidReference();
        }
        writer.send(new ProducerRecord<>(source.topic(), source.key(), source.value())).get(11, TimeUnit.SECONDS);
        return event.value().eventId();
    }

    private static IncidentConsumer.RejectionRecord reference(ConsumerRecord<String, byte[]> dlq) {
        if (dlq.value() == null || dlq.value().length > FailureEvent.MAX_EVENT_BYTES) throw new InvalidReference();
        try {
            var value = FailureEvent.JSON.readValue(FailureEvent.utf8(dlq.value()), IncidentConsumer.RejectionRecord.class);
            if (value == null || value.schemaVersion() != 1 || !FailureEvent.supportedTopic(value.sourceTopic())
                    || value.sourcePartition() == null || value.sourcePartition() < 0
                    || value.sourceOffset() == null || value.sourceOffset() < 0
                    || !FailureEvent.hash(value.payloadSha256()) || value.reason() == null
                    || value.reason() == FailureEvent.Rejection.EXPIRED_EVENT) throw new InvalidReference();
            var expected = IncidentConsumer.RejectionRecord.id(value.sourceTopic(), value.sourcePartition(), value.sourceOffset());
            if (!expected.equals(dlq.key()) || !expected.equals(value.eventId())) throw new InvalidReference();
            return value;
        } catch (java.nio.charset.CharacterCodingException | tools.jackson.core.JacksonException error) {
            throw new InvalidReference();
        }
    }

    private static ConsumerRecord<String, byte[]> readExact(Consumer<String, byte[]> reader, TopicPartition partition,
                                                             long offset) {
        var assigned = List.of(partition);
        reader.assign(assigned);
        if (offset < reader.beginningOffsets(assigned, Duration.ofSeconds(4)).get(partition)
                || offset >= reader.endOffsets(assigned, Duration.ofSeconds(4)).get(partition)) throw new InvalidReference();
        reader.seek(partition, offset);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() - deadline < 0) {
            for (var record : reader.poll(Duration.ofMillis(250)).records(partition)) {
                if (record.offset() == offset) return record;
                if (record.offset() > offset) throw new InvalidReference();
            }
        }
        throw new InvalidReference();
    }

    private static int usage() {
        System.err.println("Usage: redrive <dlq-partition> <dlq-offset>");
        return 2;
    }

    private static final class InvalidReference extends RuntimeException {}
}
