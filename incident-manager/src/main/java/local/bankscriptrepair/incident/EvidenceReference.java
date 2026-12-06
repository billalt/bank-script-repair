package local.bankscriptrepair.incident;

import java.time.Instant;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.hintsdk.HtmlSnapshot;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector;

record EvidenceReference(HtmlSnapshot.RunIdentity run, int observationNo, long observedSecond, int observedNano,
                         BankOperation operation, PageRole pageRole, Outcome outcome, String structuralSha256,
                         String contentSha256, int byteLength) {
    private static final long MAX_SECOND = Instant.parse("9999-12-31T23:59:59Z").getEpochSecond();

    EvidenceReference {
        if (run == null || observationNo < 0 || observationNo >= HtmlSnapshotCollector.MAX_SNAPSHOTS
                || observedSecond < 0 || observedSecond > MAX_SECOND || observedNano < 0 || observedNano > 999999999
                || operation == null || pageRole == null || outcome == null
                || !FailureEvent.hash(structuralSha256) || !FailureEvent.hash(contentSha256)
                || byteLength < 1 || byteLength > HtmlSnapshotCollector.MAX_STORED_HTML_BYTES) {
            throw new IllegalArgumentException("Invalid diagnosis evidence reference");
        }
    }

    Instant observedAt() {
        return Instant.ofEpochSecond(observedSecond, observedNano);
    }

    static EvidenceReference from(FailureEvent event) {
        var value = event.value();
        return new EvidenceReference(value.run(), value.observationNo(), event.observed().getEpochSecond(),
                event.observed().getNano(), value.operation(), value.pageRole(), value.outcome(),
                value.structuralSha256(), value.contentSha256(), value.byteLength());
    }

    boolean baselineFor(EvidenceReference failure) {
        return outcome == Outcome.SUCCESS && run.bankId().equals(failure.run.bankId())
                && run.scriptVersion().equals(failure.run.scriptVersion()) && run.artifactDigest().equals(failure.run.artifactDigest())
                && operation == failure.operation && pageRole == failure.pageRole && observedAt().isBefore(failure.observedAt());
    }
}
