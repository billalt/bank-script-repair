package local.bankscriptrepair.hintsdk;

import java.util.UUID;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.hintsdk.HtmlSnapshot.RunIdentity;

/** Versioned wire types shared by the simulator and Snapshot Service. */
public final class SnapshotKafkaEvents {
    public static final String OBSERVED = "ngwi.snapshot.observed.v1";
    public static final String STORED = "ngwi.snapshot.stored.v1";
    public static final String FAILURE_STORED = "ngwi.snapshot.failure-stored.v1";
    public static final String FAILURE_STORED_V2 = "ngwi.snapshot.failure-stored.v2";
    public static final String DLQ = "ngwi.snapshot.observed.dlq.v1";
    public static final int VERSION = 1;
    public static final int MAX_OBSERVED_BYTES = 512 * 1024;

    private SnapshotKafkaEvents() {}

    public static String id(String kind, UUID runId, int observationNo) {
        return kind + "/" + runId + "/" + observationNo;
    }

    public record Observed(int schemaVersion, String eventId, SnapshotSubmission observation) {
        public boolean matchesIdentity(String key) {
            return schemaVersion == VERSION && observation != null && observation.run() != null
                    && observation.observationNo() != null && observation.run().bankId().equals(key)
                    && id("observed", observation.run().runId(), observation.observationNo()).equals(eventId);
        }

        @Override public String toString() { return "SnapshotObserved"; }
    }

    public record Stored(int schemaVersion, String eventId, RunIdentity run, Integer observationNo, String observedAt,
                         BankOperation operation, PageRole pageRole, Outcome outcome, String structuralSha256,
                         String contentSha256, Integer byteLength) {
        public String topic() {
            return outcome == Outcome.FAILURE ? FAILURE_STORED : STORED;
        }

        @Override public String toString() { return "SnapshotStored"; }
    }

    /** V2 nests the immutable V1 metadata, with the same logical observation and event identities. */
    public record NormalizedFailure(int schemaVersion, Stored stored, DomNormalization.Result normalization) {}

    public record Rejected(int schemaVersion, String eventId, String sourceTopic, Integer sourcePartition, Long sourceOffset,
                           String payloadSha256, String reason) {}
}
