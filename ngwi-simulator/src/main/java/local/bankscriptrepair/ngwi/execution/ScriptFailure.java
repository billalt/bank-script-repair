package local.bankscriptrepair.ngwi.execution;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import com.fasterxml.jackson.annotation.JsonInclude;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.BankScriptException.CleanupResource;
import local.bankscriptrepair.bankscript.api.FailureReason;

/** Diagnostics copied from trusted scripts. Selectors and routes must contain static metadata only. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ScriptFailure(
        BankOperation operation,
        String selector,
        FailureReason failureReason,
        String safePagePath,
        List<CleanupResource> cleanupFailures) {
    private static final Pattern SELECTOR = Pattern.compile(
            "(?:[A-Za-z][A-Za-z0-9-]*)?(?:[.#][A-Za-z_][A-Za-z0-9_-]*)+"
                    + "|:scope > (?:\\*|[A-Za-z][A-Za-z0-9-]*(?:[.#][A-Za-z_][A-Za-z0-9_-]*)*)");
    private static final Pattern PAGE_PATH = Pattern.compile("/[A-Za-z0-9/._~-]*");
    private static final Pattern DOT_SEGMENT = Pattern.compile("/\\.{1,2}(?:/|$)");

    public ScriptFailure {
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(failureReason, "failureReason");
        if (selector != null && (selector.length() > 256 || !SELECTOR.matcher(selector).matches())) {
            throw new IllegalArgumentException("Invalid diagnostic selector");
        }
        if (safePagePath != null && (!PAGE_PATH.matcher(safePagePath).matches()
                || safePagePath.contains("//") || DOT_SEGMENT.matcher(safePagePath).find())) {
            throw new IllegalArgumentException("Invalid diagnostic page path");
        }
        cleanupFailures = List.copyOf(Objects.requireNonNull(cleanupFailures, "cleanupFailures"));
        if (Set.copyOf(cleanupFailures).size() != cleanupFailures.size()) {
            throw new IllegalArgumentException("Duplicate cleanup failure labels");
        }
    }

    @Override
    public String toString() {
        return "ScriptFailure[operation=" + operation + ", failureReason=" + failureReason
                + ", cleanupFailures=" + cleanupFailures + "]";
    }

    static ScriptFailure from(BankScriptException failure) {
        return new ScriptFailure(failure.operation(), failure.selector(), failure.failureReason(),
                failure.safePagePath(), failure.cleanupFailures());
    }
}
