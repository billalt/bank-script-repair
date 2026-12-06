package local.bankscriptrepair.incident;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.regex.Pattern;

import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.hintsdk.DomNormalization;
import local.bankscriptrepair.hintsdk.FailureContext;
import local.bankscriptrepair.hintsdk.ReleaseEvidence;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents.Stored;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;

record FailureEvent(Stored value, Instant observed, String coreDigest, String fingerprint, DomNormalization.Result normalization,
                    int wireVersion, String profileId, FailureContext context) {
    static final int MAX_EVENT_BYTES = 8192;
    static final Duration REPLAY_WINDOW = Duration.ofDays(30);
    static final Pattern SHA256 = Pattern.compile("[a-f0-9]{64}");
    static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");
    static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES, DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build();

    enum Rejection { INVALID_EVENT, EVENT_TOO_LARGE, EXPIRED_EVENT, UNKNOWN_REGISTRATION, IDENTITY_CONFLICT }

    static final class Rejected extends RuntimeException {
        final Rejection reason;

        Rejected(Rejection reason) {
            super(reason.name());
            this.reason = reason;
        }
    }

    static FailureEvent decode(String key, byte[] payload) {
        return decode(SnapshotKafkaEvents.FAILURE_STORED, key, payload);
    }

    static FailureEvent decode(String topic, String key, byte[] payload) {
        if (!supportedTopic(topic) || payload == null) throw invalid();
        if (payload.length > MAX_EVENT_BYTES) throw new Rejected(Rejection.EVENT_TOO_LARGE);
        try {
            var tree = JSON.readTree(utf8(payload));
            if (tree == null || !tree.isObject()) throw invalid();
            Stored event;
            DomNormalization.Result normalization = null;
            int wireVersion = 1;
            String profileId = null;
            FailureContext context = null;
            if (topic.equals(SnapshotKafkaEvents.FAILURE_STORED_V3)) {
                var v3 = JSON.treeToValue(tree, SnapshotKafkaEvents.ClassifiedFailure.class);
                if (v3.schemaVersion() != 3 || v3.normalization() == null
                        || ((v3.profileId() != null) != (v3.normalization().sha256() != null))
                        || (v3.profileId() != null && !ReleaseEvidence.hash(v3.profileId()))) throw invalid();
                event = v3.stored();
                normalization = v3.normalization();
                profileId = v3.profileId();
                context = v3.failureContext();
                wireVersion = 3;
                tree = tree.path("stored");
            } else if (topic.equals(SnapshotKafkaEvents.FAILURE_STORED_V2)) {
                var v2 = JSON.treeToValue(tree, SnapshotKafkaEvents.NormalizedFailure.class);
                if (v2.schemaVersion() != 2 || v2.normalization() == null) throw invalid();
                event = v2.stored();
                normalization = v2.normalization();
                wireVersion = 2;
                tree = tree.path("stored");
            } else {
                event = JSON.treeToValue(tree, Stored.class);
            }
            if (event == null || event.schemaVersion() != 1 || event.outcome() != Outcome.FAILURE || event.run() == null
                    || !event.run().bankId().equals(key) || event.observationNo() == null
                    || !event.run().runId().toString().equals(tree.path("run").path("runId").asText())
                    || event.observationNo() < 0 || event.observationNo() >= HtmlSnapshotCollector.MAX_SNAPSHOTS
                    || !SnapshotKafkaEvents.id("failure-stored", event.run().runId(), event.observationNo()).equals(event.eventId())
                    || event.operation() == null || event.pageRole() == null || !validRole(event)
                    || event.observedAt() == null || !hash(event.structuralSha256()) || !hash(event.contentSha256())
                    || event.byteLength() == null || event.byteLength() < 1
                    || event.byteLength() > HtmlSnapshotCollector.MAX_STORED_HTML_BYTES) throw invalid();
            if (context != null && context.operation() != event.operation()) throw invalid();
            if (normalization != null && normalization.status() == DomNormalization.Status.KNOWN
                    && event.pageRole().name().equals("LOGIN_FORM")) throw invalid();
            var observed = Instant.parse(event.observedAt());
            if (observed.isBefore(Instant.EPOCH) || observed.isAfter(Instant.parse("9999-12-31T23:59:59.999999999Z"))) {
                throw invalid();
            }
            var run = event.run();
            var fingerprint = digest("incident-fingerprint-v1", run.bankId(), run.scriptVersion(), run.artifactDigest(),
                    event.operation().name(), event.pageRole().name(), event.structuralSha256());
            var core = digest("incident-event-core-v1", event.eventId(), run.bankId(), run.scriptVersion(),
                    run.artifactRevision(), run.artifactDigest(), event.operation().name(), event.pageRole().name(),
                    observed.toString(), event.structuralSha256(), event.contentSha256(), event.byteLength().toString());
            return new FailureEvent(event, observed, core, fingerprint, normalization, wireVersion, profileId, context);
        } catch (JacksonException | CharacterCodingException | DateTimeParseException error) {
            throw invalid();
        }
    }

    static boolean supportedTopic(String topic) {
        return SnapshotKafkaEvents.FAILURE_STORED.equals(topic) || SnapshotKafkaEvents.FAILURE_STORED_V2.equals(topic)
                || SnapshotKafkaEvents.FAILURE_STORED_V3.equals(topic);
    }

    String fingerprint(int policy) {
        if (policy == 1) return fingerprint;
        // The wire contract has no trusted cause. A structural comparison cannot establish failure identity.
        var run = value.run();
        return digest("incident-fingerprint-v2", run.bankId(), run.scriptVersion(), run.artifactDigest(),
                value.operation().name(), value.pageRole().name(), "exact", value.structuralSha256());
    }

    String fingerprint(int policy, FailureContext trusted, boolean reviewedProfile) {
        if (policy != 3) return fingerprint(policy);
        var run = value.run();
        boolean normalized = trusted != null && trusted.category() == FailureContext.Category.LAYOUT_CANDIDATE
                && reviewedProfile && normalization != null && normalization.sha256() != null;
        return digest("incident-fingerprint-v3", run.bankId(), run.scriptVersion(), run.artifactDigest(),
                value.operation().name(), value.pageRole().name(), trusted == null ? "" : trusted.category().name(),
                trusted == null ? "" : trusted.reason().name(), trusted == null ? "" : trusted.step(),
                normalized ? "normalized-v" + normalization.version() : "exact", normalized ? profileId : "",
                normalized ? normalization.sha256() : value.structuralSha256());
    }

    String classificationDigest() {
        return context == null ? null : digest(context.operation().name(), context.reason().name(),
                context.step(), context.category().name());
    }

    String normalizationDigest() {
        if (normalization == null) return null;
        return digest(Integer.toString(normalization.version()), normalization.status().name(),
                normalization.sha256() == null ? "" : normalization.sha256());
    }

    private static boolean validRole(Stored event) {
        return switch (event.operation()) {
            case LOGIN -> event.pageRole().name().equals("LOGIN_FORM");
            case GET_ACCOUNTS -> event.pageRole().name().equals("ACCOUNTS");
            case GET_TRANSACTIONS -> event.pageRole().name().equals("TRANSACTIONS");
            default -> false;
        };
    }

    static String utf8(byte[] bytes) throws CharacterCodingException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    }

    void checkReplayWindow(Instant now) {
        if (observed.isAfter(now.plusSeconds(300))) throw invalid();
        if (observed.isBefore(now.minus(REPLAY_WINDOW))) throw new Rejected(Rejection.EXPIRED_EVENT);
    }

    static boolean hash(String value) {
        return value != null && SHA256.matcher(value).matches();
    }

    private static Rejected invalid() {
        return new Rejected(Rejection.INVALID_EVENT);
    }

    static String digest(byte[] bytes) {
        return HexFormat.of().formatHex(sha256().digest(bytes));
    }

    private static String digest(String... fields) {
        var digest = sha256();
        for (String field : fields) {
            byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
            digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
            digest.update(bytes);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    UUID runId() { return value.run().runId(); }
    int number() { return value.observationNo(); }
    String bank() { return value.run().bankId(); }
    String version() { return value.run().scriptVersion(); }
    String revision() { return value.run().artifactRevision(); }
    String artifact() { return value.run().artifactDigest(); }
}
