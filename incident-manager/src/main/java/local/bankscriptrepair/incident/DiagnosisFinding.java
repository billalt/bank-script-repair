package local.bankscriptrepair.incident;

enum DiagnosisFinding {
    STRUCTURE_CHANGED,
    STRUCTURE_UNCHANGED,
    NO_BASELINE,
    EVIDENCE_MISSING,
    EVIDENCE_CORRUPT,
    EVIDENCE_ACCESS_DENIED,
    EVIDENCE_UNAVAILABLE,
    ATTEMPTS_EXHAUSTED;

    record Result(int schemaVersion, int ruleVersion, DiagnosisFinding finding) {}
}
