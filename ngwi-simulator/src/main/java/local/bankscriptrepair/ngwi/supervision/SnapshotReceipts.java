package local.bankscriptrepair.ngwi.supervision;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.regex.Pattern;

import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents.Stored;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;

final class SnapshotReceipts {
    static final int MAX_BYTES = 8 * 1024;
    private static final Pattern SHA256 = Pattern.compile("[a-f0-9]{64}");
    static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build();

    private SnapshotReceipts() {}

    static Stored expected(HtmlSnapshotCollector.Capture capture, int observationNo) {
        var snapshot = capture.snapshot();
        byte[] html = snapshot.sanitizedHtml().getBytes(StandardCharsets.UTF_8);
        return new Stored(SnapshotKafkaEvents.VERSION,
                SnapshotKafkaEvents.id("stored", snapshot.run().runId(), observationNo), snapshot.run(), observationNo,
                snapshot.observedAt().toString(), snapshot.operation(), snapshot.pageRole(), snapshot.outcome(),
                snapshot.structuralSha256(), HexFormat.of().formatHex(sha256(html)), html.length);
    }

    static Stored decode(String key, byte[] payload) {
        if (payload == null || payload.length > MAX_BYTES) return null;
        try {
            var json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(payload)).toString();
            var receipt = JSON.readValue(json, Stored.class);
            if (receipt == null || receipt.schemaVersion() != SnapshotKafkaEvents.VERSION || receipt.run() == null
                    || !receipt.run().bankId().equals(key) || receipt.outcome() != Outcome.SUCCESS
                    || receipt.observationNo() == null || receipt.observationNo() < 0
                    || receipt.observationNo() >= HtmlSnapshotCollector.MAX_SNAPSHOTS
                    || !SnapshotKafkaEvents.id("stored", receipt.run().runId(), receipt.observationNo()).equals(receipt.eventId())
                    || receipt.operation() == null || receipt.pageRole() == null || receipt.observedAt() == null
                    || receipt.byteLength() == null || receipt.byteLength() < 1
                    || receipt.byteLength() > HtmlSnapshotCollector.MAX_STORED_HTML_BYTES
                    || !isHash(receipt.structuralSha256()) || !isHash(receipt.contentSha256())
                    || !Instant.parse(receipt.observedAt()).toString().equals(receipt.observedAt())) return null;
            return receipt;
        } catch (IOException | tools.jackson.core.JacksonException | DateTimeParseException error) {
            return null;
        }
    }

    static SnapshotSampler.Key samplingKey(Stored receipt) {
        var run = receipt.run();
        return new SnapshotSampler.Key(run.bankId(), run.scriptVersion(), run.artifactDigest(), receipt.operation());
    }

    static byte[] fingerprint(Stored receipt) {
        return HexFormat.of().formatHex(sha256(JSON.writeValueAsBytes(receipt))).getBytes(StandardCharsets.US_ASCII);
    }

    private static boolean isHash(String value) {
        return value != null && SHA256.matcher(value).matches();
    }

    private static byte[] sha256(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }
}
