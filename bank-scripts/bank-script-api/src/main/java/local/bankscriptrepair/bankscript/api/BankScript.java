package local.bankscriptrepair.bankscript.api;

/** A bank script returns a complete snapshot or reports a structured failure. */
@FunctionalInterface
public interface BankScript {
    BankSnapshot run(BankScriptConfig config) throws BankScriptException;

    /** Existing scripts can ignore optional HTML evidence. */
    default BankSnapshot run(BankScriptConfig config, BankOperationObserver observer) throws BankScriptException {
        return run(config);
    }
}
