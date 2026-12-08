package local.bankscriptrepair.snapshot;

import local.bankscriptrepair.hintsdk.RunEvidence;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;

import org.junit.jupiter.api.Test;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.hintsdk.HtmlSnapshot.RunIdentity;
import local.bankscriptrepair.hintsdk.SnapshotSubmission;

import static org.junit.jupiter.api.Assertions.*;

class SnapshotEventsTest {
    @Test void rejectsUnsafeDlqAcknowledgmentAndTransactionalProducer() {
        for (String acks : new String[]{"0", "1"}) {
            var factory = new DefaultKafkaProducerFactory<String, byte[]>(Map.of("acks", acks, "enable.idempotence", true));
            assertThrows(IllegalArgumentException.class,
                    () -> new SnapshotKafkaConsumer(null, new KafkaTemplate<>(factory), null, "observed", "dlq"));
        }
        var factory = new DefaultKafkaProducerFactory<String, byte[]>(Map.of("acks", "all", "enable.idempotence", true));
        assertDoesNotThrow(() -> new SnapshotKafkaConsumer(null, new KafkaTemplate<>(factory), null, "observed", "dlq"));
        var nonIdempotent = new DefaultKafkaProducerFactory<String, byte[]>(
                Map.of("acks", "all", "enable.idempotence", false));
        assertThrows(IllegalArgumentException.class,
                () -> new SnapshotKafkaConsumer(null, new KafkaTemplate<>(nonIdempotent), null, "observed", "dlq"));
        factory.setTransactionIdPrefix("test-");
        assertThrows(IllegalArgumentException.class,
                () -> new SnapshotKafkaConsumer(null, new KafkaTemplate<>(factory), null, "observed", "dlq"));
    }

    @Test void keepsInputAndDeadLetterTopicsSeparateFromOutboxDestinations() {
        assertTrue(SnapshotKafkaConfiguration.validIngressTopics(SnapshotKafkaEvents.OBSERVED, SnapshotKafkaEvents.DLQ));
        assertFalse(SnapshotKafkaConfiguration.validIngressTopics(SnapshotKafkaEvents.STORED, SnapshotKafkaEvents.DLQ));
        assertFalse(SnapshotKafkaConfiguration.validIngressTopics(SnapshotKafkaEvents.OBSERVED,
                SnapshotKafkaEvents.FAILURE_STORED));
        assertFalse(SnapshotKafkaConfiguration.validIngressTopics("same", "same"));
    }

    @Test void requiresVersionStableIdentityAndMatchingBankKey() {
        var run = UUID.randomUUID();
        var input = new SnapshotSubmission(new RunIdentity(run, "bank", "v1", "r1", "a".repeat(64)),
                2, Instant.EPOCH.toString(), BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.SUCCESS,
                "0\tbody\t\t\t", "b".repeat(64));
        String id = "observed/" + run + "/2";
        var event = new SnapshotKafkaEvents.Observed(1, id, input);
        assertTrue(event.matchesIdentity("bank"));
        assertFalse(event.matchesIdentity("another"));
        assertFalse(new SnapshotKafkaEvents.Observed(2, id, input).matchesIdentity("bank"));
        assertFalse(new SnapshotKafkaEvents.Observed(1, id + "3", input).matchesIdentity("bank"));
    }

    @Test void manifestDecoderRequiresExplicitCompletenessFlagsAndEnforcesItsOwnByteLimit() {
        var manifest = new RunEvidence(1, 1, new RunIdentity(UUID.randomUUID(), "bank", "v1", "r1", "a".repeat(64)),
                RunEvidence.Terminal.SUCCESS, new RunEvidence.Trace(List.of(), false, false, null, List.of()), List.of());
        String json = SnapshotIngestion.JSON.writeValueAsString(manifest);
        assertEquals(manifest, SnapshotIngestion.decodeRunEvidence(json.getBytes(StandardCharsets.UTF_8)));
        assertThrows(SnapshotFailure.class, () -> SnapshotIngestion.decodeRunEvidence(
                json.replace("\"truncated\":false,", "").getBytes(StandardCharsets.UTF_8)));
        assertThrows(SnapshotFailure.class, () -> SnapshotIngestion.decodeRunEvidence(
                json.replace("\"snapshotsOmitted\":false", "\"snapshotsOmitted\":null").getBytes(StandardCharsets.UTF_8)));
        assertThrows(SnapshotFailure.class, () -> SnapshotIngestion.decodeRunEvidence(
                (json + " ".repeat(RunEvidence.MAX_BYTES)).getBytes(StandardCharsets.UTF_8)));
    }

    @Test void rejectsOversizeAmbiguousAndNonUtf8Envelopes() {
        assertThrows(SnapshotFailure.class,
                () -> SnapshotIngestion.decode(new byte[SnapshotIngestion.MAX_REQUEST_BYTES + 1],
                        SnapshotKafkaEvents.Observed.class));
        assertThrows(SnapshotFailure.class,
                () -> SnapshotIngestion.decode(new byte[] {(byte) 0xc3, 0x28}, SnapshotKafkaEvents.Observed.class));
        assertThrows(SnapshotFailure.class, () -> SnapshotIngestion.decode(
                "{\"schemaVersion\":1,\"schemaVersion\":2}".getBytes(StandardCharsets.UTF_8),
                SnapshotKafkaEvents.Observed.class));
    }
}
