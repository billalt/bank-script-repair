package local.bankscriptrepair.incident;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.hintsdk.DomNormalization;
import local.bankscriptrepair.hintsdk.HtmlSnapshot.RunIdentity;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents.Stored;

import static org.junit.jupiter.api.Assertions.*;

class FailureEventTest {
    static final String A = "a".repeat(64);
    static final String B = "b".repeat(64);

    @Test void fingerprintIsStableAcrossObservationsButDiffersAcrossStructuresAndArtifacts() {
        Instant time = Instant.parse("2027-01-01T12:00:00.123456789Z");
        var first = decoded("bank", "r1", A, A, UUID.randomUUID(), time);
        var repeated = decoded("bank", "r1", A, A, UUID.randomUUID(), time.plusNanos(1));
        assertEquals(first.fingerprint(), repeated.fingerprint());
        assertEquals(time, first.observed());
        assertNotEquals(first.coreDigest(), repeated.coreDigest());
        assertNotEquals(first.fingerprint(), decoded("bank", "r1", A, B, UUID.randomUUID(), time).fingerprint());
        assertNotEquals(first.fingerprint(), decoded("bank", "r2", B, A, UUID.randomUUID(), time).fingerprint());
        assertNotEquals(first.fingerprint(), decoded("other", "r1", A, A, UUID.randomUUID(), time).fingerprint());
    }

    @Test void rejectsUnknownMissingDuplicateAndUntrustedFields() {
        UUID run = UUID.fromString("abcdefab-cdef-abcd-efab-cdefabcdefab");
        var value = new String(encoded("bank", "r1", A, A, run, Instant.EPOCH), StandardCharsets.UTF_8);
        for (String invalid : new String[] {
                value.replace("\"schemaVersion\":1", "\"schemaVersion\":2"),
                value.replace("\"schemaVersion\":1", "\"schemaVersion\":1,\"schemaVersion\":1"),
                value.replace("\"schemaVersion\":1", "\"schemaVersion\":\"1\""),
                value.replace("\"schemaVersion\":1,", ""),
                value.replace("\"FAILURE\"", "\"SUCCESS\""),
                value.replace("\"LOGIN_FORM\"", "\"TRANSACTIONS\""),
                value.replace("\"LOGIN\"", "1"),
                value.replace("\"observationNo\":0", "\"observationNo\":16"),
                value.replace("\"byteLength\":32", "\"byteLength\":0"),
                value.replace("failure-stored/", "stored/"),
                value.replace("\"runId\":\"" + run, "\"runId\":\"" + run.toString().toUpperCase(java.util.Locale.ROOT)),
                value.replace("\"schemaVersion\":1", "\"schemaVersion\":1,\"failureType\":\"TIMEOUT\""),
                value + " null"
        }) {
            assertThrows(FailureEvent.Rejected.class, () -> FailureEvent.decode("bank", invalid.getBytes(StandardCharsets.UTF_8)));
        }
        assertThrows(FailureEvent.Rejected.class, () -> FailureEvent.decode("other", value.getBytes(StandardCharsets.UTF_8)));
        assertThrows(FailureEvent.Rejected.class, () -> FailureEvent.decode("bank", new byte[] {(byte) 0xc3, 0x28}));
        var tooLarge = assertThrows(FailureEvent.Rejected.class,
                () -> FailureEvent.decode("bank", new byte[FailureEvent.MAX_EVENT_BYTES + 1]));
        assertEquals(FailureEvent.Rejection.EVENT_TOO_LARGE, tooLarge.reason);
    }

    @Test void v2PreservesTheV1CoreAndRejectsMalformedOrCrossTopicEnrichment() {
        var legacy = decoded("bank", "r1", A, A, UUID.randomUUID(), Instant.EPOCH);
        var hint = new DomNormalization.Result(1, DomNormalization.Status.UNSUPPORTED, null);
        String valid = FailureEvent.JSON.writeValueAsString(new SnapshotKafkaEvents.NormalizedFailure(2, legacy.value(), hint));
        String topic = SnapshotKafkaEvents.FAILURE_STORED_V2;
        assertEquals(legacy.coreDigest(), FailureEvent.decode(topic, "bank", valid.getBytes(StandardCharsets.UTF_8)).coreDigest());
        assertThrows(FailureEvent.Rejected.class, () -> FailureEvent.decode("bank", valid.getBytes(StandardCharsets.UTF_8)));
        for (String invalid : new String[] {valid.replace("\"version\":1", "\"version\":2"),
                valid.replace("\"sha256\":null", "\"sha256\":\"" + A + "\""),
                valid.replace("\"status\":\"UNSUPPORTED\"", "\"status\":\"KNOWN\"").replace("\"sha256\":null", "\"sha256\":\"" + A + "\"")}) {
            assertThrows(FailureEvent.Rejected.class,
                    () -> FailureEvent.decode(topic, "bank", invalid.getBytes(StandardCharsets.UTF_8)));
        }
    }

    static FailureEvent decoded(String bank, String revision, String digest, String structural, UUID run, Instant time) {
        return FailureEvent.decode(bank, encoded(bank, revision, digest, structural, run, time));
    }

    static byte[] encoded(String bank, String revision, String digest, String structural, UUID run, Instant time) {
        return FailureEvent.JSON.writeValueAsBytes(new Stored(1, "failure-stored/" + run + "/0",
                new RunIdentity(run, bank, "v1", revision, digest), 0, time.toString(),
                BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.FAILURE, structural, A, 32));
    }
}
