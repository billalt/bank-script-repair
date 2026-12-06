package local.bankscriptrepair.bankscript.api;

import java.io.Serial;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/** A checked failure whose exception message contains only the operation and reason. */
public final class BankScriptException extends Exception {
    @Serial
    private static final long serialVersionUID = 1L;

    private static final Pattern PAGE_PATH = Pattern.compile("/[A-Za-z0-9/._~-]*");
    private static final Pattern DOT_SEGMENT = Pattern.compile("/\\.{1,2}(?:/|$)");

    private final String bankId;
    private final String scriptVersion;
    private final BankOperation operation;
    private final String selector;
    private final FailureReason failureReason;
    private final String safePagePath;
    private final String stepId;
    private final EnumSet<CleanupResource> cleanupFailures = EnumSet.noneOf(CleanupResource.class);

    public enum CleanupResource {
        ROUTE_RESPONSE,
        PAGE,
        BROWSER_CONTEXT,
        BROWSER,
        PLAYWRIGHT
    }

    /**
     * Pass a selector defined by the script and a trusted root-relative route without sensitive
     * values. Either may be {@code null} when it does not apply to the failure.
     */
    public BankScriptException(
            String bankId,
            String scriptVersion,
            BankOperation operation,
            String selector,
            FailureReason failureReason,
            String safePagePath) {
        this(bankId, scriptVersion, operation, selector, failureReason, safePagePath, null);
    }

    public BankScriptException(String bankId, String scriptVersion, BankOperation operation, String selector,
                               FailureReason failureReason, String safePagePath, String stepId) {
        super(message(operation, failureReason), null, false, true);
        Validation.requireText(bankId, "bankId");
        Validation.requireText(scriptVersion, "scriptVersion");
        if (selector != null) {
            Validation.requireText(selector, "selector");
        }
        if (safePagePath != null && (!PAGE_PATH.matcher(safePagePath).matches()
                || safePagePath.contains("//") || DOT_SEGMENT.matcher(safePagePath).find())) {
            throw new IllegalArgumentException("safePagePath must be a normalized root-relative path"
                    + " without a query or fragment");
        }
        this.bankId = bankId;
        this.scriptVersion = scriptVersion;
        this.operation = operation;
        this.selector = selector;
        this.failureReason = failureReason;
        this.safePagePath = safePagePath;
        if (stepId != null && !stepId.matches("[a-z][a-z0-9.-]{0,63}")) {
            throw new IllegalArgumentException("Invalid failure step ID");
        }
        this.stepId = stepId;
    }

    private static String message(BankOperation operation, FailureReason failureReason) {
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(failureReason, "failureReason");
        return operation + " failed (" + failureReason + ")";
    }

    public String bankId() {
        return bankId;
    }

    public String scriptVersion() {
        return scriptVersion;
    }

    public BankOperation operation() {
        return operation;
    }

    public String selector() {
        return selector;
    }

    public FailureReason failureReason() {
        return failureReason;
    }

    /** Adds a resource label without retaining the underlying exception. */
    public void recordCleanupFailure(CleanupResource resource) {
        cleanupFailures.add(resource);
    }

    public List<CleanupResource> cleanupFailures() {
        return List.copyOf(cleanupFailures);
    }

    public String stepId() { return stepId; }

    public String safePagePath() {
        return safePagePath;
    }
}
