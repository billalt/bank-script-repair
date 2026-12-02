package local.bankscriptrepair.bankscript.api;

public enum BankOperation {
    START_BROWSER,
    LOGIN,
    /** @deprecated Use {@link #GET_ACCOUNTS}. */
    @Deprecated(forRemoval = false)
    EXTRACT_ACCOUNTS,

    /** @deprecated Use {@link #GET_TRANSACTIONS}. */
    @Deprecated(forRemoval = false)
    EXTRACT_TRANSACTIONS,

    /** Canonical operation for account extraction. */
    GET_ACCOUNTS,

    /** Canonical operation for transaction extraction. */
    GET_TRANSACTIONS,

    /** Browser resource cleanup. */
    CLEANUP
}
