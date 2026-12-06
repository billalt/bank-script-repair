package local.bankscriptrepair.incident;

import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.hintsdk.DomNormalization;

enum DiagnosisFinding {
    STRUCTURE_CHANGED,
    STRUCTURE_UNCHANGED,
    DATA_VARIATION_ONLY,
    NORMALIZATION_UNKNOWN,
    NO_BASELINE,
    EVIDENCE_MISSING,
    EVIDENCE_CORRUPT,
    EVIDENCE_ACCESS_DENIED,
    EVIDENCE_UNAVAILABLE,
    ATTEMPTS_EXHAUSTED;

    static DiagnosisFinding compare(EvidenceReference failure, DomNormalization.Result failureShape,
                                    EvidenceReference baseline, DomNormalization.Result baselineShape) {
        if (failure.structuralSha256().equals(baseline.structuralSha256())) return STRUCTURE_UNCHANGED;
        if (failure.pageRole() == PageRole.LOGIN_FORM) return STRUCTURE_CHANGED;
        if ((failureShape.status() == DomNormalization.Status.ANCHOR_MISSING && baselineShape.sha256() != null)
                || (baselineShape.status() == DomNormalization.Status.ANCHOR_MISSING && failureShape.sha256() != null)) {
            return STRUCTURE_CHANGED;
        }
        if (failureShape.sha256() == null || baselineShape.sha256() == null) return NORMALIZATION_UNKNOWN;
        return failureShape.sha256().equals(baselineShape.sha256()) ? DATA_VARIATION_ONLY : STRUCTURE_CHANGED;
    }

    record Result(int schemaVersion, int ruleVersion, DiagnosisFinding finding) {}
}
