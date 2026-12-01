package local.bankscriptrepair.bankscript.api;

/** A bank script returns a complete snapshot or reports a structured failure. */
@FunctionalInterface
public interface BankScript {
    BankSnapshot run(BankScriptConfig config) throws BankScriptException;
}
