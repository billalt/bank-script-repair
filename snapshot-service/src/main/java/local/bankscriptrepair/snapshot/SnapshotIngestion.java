package local.bankscriptrepair.snapshot;

import local.bankscriptrepair.hintsdk.RunEvidence;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents;
import local.bankscriptrepair.hintsdk.FailureContext;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Set;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;

import local.bankscriptrepair.hintsdk.HtmlSnapshot;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector;
import local.bankscriptrepair.hintsdk.SnapshotSubmission;

@Service
final class SnapshotIngestion {
    static final int MAX_REQUEST_BYTES = SnapshotKafkaEvents.MAX_OBSERVED_BYTES;
    private static final Instant MAX_OBSERVED_AT = Instant.parse("9999-12-31T23:59:59.999999999Z");
    static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build();

    private static final ObjectReader RUN_EVIDENCE = JSON.readerFor(RunEvidence.class)
            .with(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);

    private final SnapshotStorage storage;
    private final SnapshotSettings settings;

    SnapshotIngestion(SnapshotStorage storage, SnapshotSettings settings) {
        this.storage = storage;
        this.settings = settings;
    }

    SnapshotObservation store(SnapshotSubmission input, boolean enqueueEvents) {
        return store(input, enqueueEvents, null);
    }

    SnapshotObservation store(SnapshotSubmission input, boolean enqueueEvents, FailureContext context) {
        return storage.ingest(validate(input, settings.trustedSelectors()), input.observationNo(), enqueueEvents, context);
    }

    static SnapshotKafkaEvents.ObservationEvent decodeObservation(String topic, byte[] payload) {
        return SnapshotKafkaEvents.OBSERVED_V2.equals(topic)
                ? decode(payload, SnapshotKafkaEvents.ClassifiedObservation.class)
                : decode(payload, SnapshotKafkaEvents.Observed.class);
    }

    static HtmlSnapshot validate(SnapshotSubmission input, Set<String> trustedSelectors) {
        if (input == null || input.run() == null || input.observationNo() == null || input.observedAt() == null) {
            throw SnapshotFailure.invalid();
        }
        Instant observedAt;
        try {
            observedAt = Instant.parse(input.observedAt());
        } catch (DateTimeParseException error) {
            throw SnapshotFailure.invalid();
        }
        if (!validTime(observedAt)) throw SnapshotFailure.invalid();
        validateNumber(input.observationNo());
        return HtmlSnapshotCollector.verifyForStorage(input.run(), observedAt, input.operation(),
                input.pageRole(), input.outcome(), input.projection(), input.structuralSha256(), trustedSelectors)
                .orElseThrow(SnapshotFailure::invalid);
    }

    static RunEvidence decodeRunEvidence(byte[] payload) {
        try {
            return RUN_EVIDENCE.readValue(utf8(payload, RunEvidence.MAX_BYTES));
        } catch (IOException | tools.jackson.core.JacksonException error) {
            throw SnapshotFailure.invalid();
        }
    }

    static <T> T decode(byte[] payload, Class<T> type) {
        try {
            return JSON.readValue(utf8(payload, MAX_REQUEST_BYTES), type);
        } catch (IOException | tools.jackson.core.JacksonException error) {
            throw SnapshotFailure.invalid();
        }
    }

    private static String utf8(byte[] payload, int maxBytes) throws IOException {
        if (payload == null) throw SnapshotFailure.invalid();
        if (payload.length > maxBytes) throw tooLarge();
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(payload)).toString();
    }

    static SnapshotFailure tooLarge() {
        return new SnapshotFailure(HttpStatus.PAYLOAD_TOO_LARGE, "SNAPSHOT_REQUEST_TOO_LARGE");
    }

    static boolean validTime(Instant time) {
        return time != null && !time.isBefore(Instant.EPOCH) && !time.isAfter(MAX_OBSERVED_AT);
    }

    static void validateNumber(int observationNo) {
        if (observationNo < 0 || observationNo >= HtmlSnapshotCollector.MAX_SNAPSHOTS) {
            throw SnapshotFailure.invalid();
        }
    }
}
