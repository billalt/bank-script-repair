package local.bankscriptrepair.bankscript.api;

public enum FailureReason {
    BROWSER_START_FAILED,
    AUTHENTICATION_FAILED,
    NAVIGATION_FAILED,
    SELECTOR_MISMATCH,
    INVALID_DATA,
    TIMEOUT,
    UNSAFE_DEBUG_LOGGING,
    CLEANUP_FAILED
}
