package local.bankscriptrepair.hintsdk;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.FailureReason;

/** Reviewed diagnostic codes only. Exact run and observation identity comes from the enclosing event. */
public record FailureContext(BankOperation operation, FailureReason reason, String step, Category category) {
    public enum Category { LAYOUT_CANDIDATE, AUTHENTICATION, INFRASTRUCTURE, NETWORK, UNKNOWN }

    public FailureContext {
        if (operation == null || reason == null || category == null || step == null
                || !step.matches("[a-z][a-z0-9.-]{0,63}")
                || (category == Category.LAYOUT_CANDIDATE && reason != FailureReason.SELECTOR_MISMATCH)
                || (category == Category.AUTHENTICATION && reason != FailureReason.AUTHENTICATION_FAILED)
                || (category == Category.INFRASTRUCTURE && reason != FailureReason.BROWSER_START_FAILED
                    && reason != FailureReason.CLEANUP_FAILED)
                || category == Category.NETWORK) {
            throw new IllegalArgumentException("Invalid failure context");
        }
    }

    public boolean matches(SnapshotSubmission observation) {
        return observation != null && observation.outcome() == Outcome.FAILURE && observation.operation() == operation;
    }
}
