package local.bankscriptrepair.hintsdk;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.hintsdk.HtmlSnapshot.RunIdentity;

/** One observation on the private version 1 storage API. */
public record SnapshotSubmission(RunIdentity run, Integer observationNo, String observedAt, BankOperation operation,
                                 PageRole pageRole, Outcome outcome, String projection, String structuralSha256) {
    public static SnapshotSubmission from(HtmlSnapshotCollector.Capture capture, int observationNo) {
        var snapshot = capture.snapshot();
        return new SnapshotSubmission(snapshot.run(), observationNo, snapshot.observedAt().toString(), snapshot.operation(),
                snapshot.pageRole(), snapshot.outcome(), capture.projection(), snapshot.structuralSha256());
    }

    @Override public String toString() { return "SnapshotSubmission"; }
}
