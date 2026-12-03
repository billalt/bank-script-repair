package local.bankscriptrepair.hintsdk;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;

/** Inert, sanitized operation evidence. This type is separate from the banking result. */
public record HtmlSnapshot(RunIdentity run, Instant observedAt, BankOperation operation, PageRole pageRole, Outcome outcome,
                           String sanitizedHtml, String structuralSha256) {
    public HtmlSnapshot {
        Objects.requireNonNull(run);
        Objects.requireNonNull(observedAt);
        Objects.requireNonNull(operation);
        Objects.requireNonNull(pageRole);
        Objects.requireNonNull(outcome);
        Objects.requireNonNull(sanitizedHtml);
        Objects.requireNonNull(structuralSha256);
    }

    /** The caller supplies the identity of the resolved artifact, never data from the page. */
    public record RunIdentity(UUID runId, String bankId, String scriptVersion, String artifactRevision,
                              String artifactDigest) {
        private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");

        public RunIdentity {
            Objects.requireNonNull(runId);
            if (!ID.matcher(bankId).matches() || !ID.matcher(scriptVersion).matches()
                    || !ID.matcher(artifactRevision).matches() || !artifactDigest.matches("[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Invalid snapshot run identity");
            }
        }
    }

    @Override public String toString() {
        return "HtmlSnapshot[operation=" + operation + ", pageRole=" + pageRole + ", outcome=" + outcome + "]";
    }
}
