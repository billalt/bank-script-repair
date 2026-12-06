package local.bankscriptrepair.hintsdk;

import java.util.UUID;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.hintsdk.HtmlSnapshot.RunIdentity;

/** Versioned wire types shared by the simulator and Snapshot Service. */
public final class SnapshotKafkaEvents {
    public static final String OBSERVED = "ngwi.snapshot.observed.v1";
    public static final String OBSERVED_V2 = "ngwi.snapshot.observed.v2";
    public static final String STORED = "ngwi.snapshot.stored.v1";
    public static final String FAILURE_STORED = "ngwi.snapshot.failure-stored.v1";
    public static final String FAILURE_STORED_V2 = "ngwi.snapshot.failure-stored.v2";
    public static final String FAILURE_STORED_V3 = "ngwi.snapshot.failure-stored.v3";
    public static final String DLQ = "ngwi.snapshot.observed.dlq.v1";
    public static final int VERSION = 1;
    public static final int MAX_OBSERVED_BYTES = 512 * 1024;

    private SnapshotKafkaEvents() {}

    public static String id(String kind, UUID runId, int observationNo) {
        return kind + "/" + runId + "/" + observationNo;
    }

    public sealed interface ObservationEvent permits Observed, ClassifiedObservation {
        String eventId();
        SnapshotSubmission observation();
        boolean matchesIdentity(String key);
        default FailureContext failureContext() { return null; }
        default String topic() { return OBSERVED; }
    }

    public record Observed(int schemaVersion, String eventId, SnapshotSubmission observation) implements ObservationEvent {
        public boolean matchesIdentity(String key) {
            return schemaVersion == VERSION && observation != null && observation.run() != null
                    && observation.observationNo() != null && observation.run().bankId().equals(key)
                    && id("observed", observation.run().runId(), observation.observationNo()).equals(eventId);
        }

        @Override public String toString() { return "SnapshotObserved"; }
    }

    public record ClassifiedObservation(int schemaVersion, Observed observed, FailureContext failureContext)
            implements ObservationEvent {
        public boolean matchesIdentity(String key) {
            return schemaVersion == 2 && observed != null && observed.matchesIdentity(key)
                    && failureContext != null && failureContext.matches(observed.observation());
        }
        public String eventId() { return observed.eventId(); }
        public SnapshotSubmission observation() { return observed == null ? null : observed.observation(); }
        public String topic() { return OBSERVED_V2; }
        @Override public String toString() { return "ClassifiedObservation"; }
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

    public record ClassifiedFailure(int schemaVersion, Stored stored, DomNormalization.Result normalization,
                                    String profileId, FailureContext failureContext) {}

    public record Rejected(int schemaVersion, String eventId, String sourceTopic, Integer sourcePartition, Long sourceOffset,
                           String payloadSha256, String reason) {}
}
