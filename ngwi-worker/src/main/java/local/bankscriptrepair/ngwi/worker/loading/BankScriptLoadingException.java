package local.bankscriptrepair.ngwi.worker.loading;

import java.io.Serial;

/** A coded failure without class names, paths, or underlying exception details. */
public final class BankScriptLoadingException extends Exception {
    @Serial
    private static final long serialVersionUID = 1L;

    public enum Code {
        BUNDLE_UNAVAILABLE,
        DUPLICATE_BANK_SCRIPT_API,
        INVALID_IMPLEMENTATION_NAME,
        IMPLEMENTATION_NOT_FOUND,
        INVALID_IMPLEMENTATION,
        INVALID_CONSTRUCTOR,
        MISSING_DEPENDENCY,
        INCOMPATIBLE_IMPLEMENTATION,
        INSTANTIATION_FAILED,
        CLEANUP_FAILED
    }

    private final Code code;

    BankScriptLoadingException(Code code) {
        super(code.name());
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
