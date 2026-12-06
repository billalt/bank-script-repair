package local.bankscriptrepair.incident;

import java.util.UUID;

import local.bankscriptrepair.hintsdk.DomNormalization;
import local.bankscriptrepair.hintsdk.FailureContext;
import local.bankscriptrepair.hintsdk.ReleaseEvidence;

/** Metadata only. A future authorized reader must reopen the same pinned evidence and source. */
record DiagnosisInput(int schemaVersion, UUID jobId, int generation, UUID incidentId, long activationEpoch,
                      FailureContext failureContext, EvidenceReference failure, EvidenceReference baseline,
                      DomNormalization.Result failureNormalization, DomNormalization.Result baselineNormalization,
                      String profileId, ReleaseEvidence.Source source) {

    enum Status {
        READY, INELIGIBLE, NO_BASELINE, EVIDENCE_MISSING, EVIDENCE_CORRUPT, EVIDENCE_ACCESS_DENIED,
        EVIDENCE_UNAVAILABLE, POLICY_MISMATCH, SOURCE_MISSING, SOURCE_UNVERIFIED, INPUT_BUDGET_EXCEEDED
    }

    static Status blockedStatus(DiagnosisFinding finding) {
        return switch (finding) {
            case NO_BASELINE -> Status.NO_BASELINE;
            case EVIDENCE_MISSING -> Status.EVIDENCE_MISSING;
            case EVIDENCE_CORRUPT -> Status.EVIDENCE_CORRUPT;
            case EVIDENCE_ACCESS_DENIED -> Status.EVIDENCE_ACCESS_DENIED;
            case EVIDENCE_UNAVAILABLE, ATTEMPTS_EXHAUSTED -> Status.EVIDENCE_UNAVAILABLE;
            default -> Status.INELIGIBLE;
        };
    }

    record Preparation(Status status, String json) {
        Preparation {
            if ((status == Status.READY) != (json != null)) throw new IllegalArgumentException("Invalid diagnosis input state");
        }

        static Preparation blocked(Status status) { return new Preparation(status, null); }
    }
}
