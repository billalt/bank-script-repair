package local.bankscriptrepair.snapshot;

import java.time.Instant;
import java.util.UUID;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.hintsdk.HtmlSnapshot.RunIdentity;

record SnapshotObservation(RunIdentity run, int observationNo, Instant observedAt, BankOperation operation,
                           PageRole pageRole, Outcome outcome, String structuralSha256, String contentSha256,
                           int byteLength) {
    record Baseline(String bankId, String scriptVersion, String artifactDigest, BankOperation operation,
                    PageRole pageRole, Instant before) {}

    record Id(UUID runId, int observationNo) {}
}
