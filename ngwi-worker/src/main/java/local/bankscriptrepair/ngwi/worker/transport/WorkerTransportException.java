package local.bankscriptrepair.ngwi.worker.transport;

import java.io.IOException;
import java.io.Serial;

/** An exchange failure that exposes only its fixed code. */
public final class WorkerTransportException extends IOException {
    @Serial
    private static final long serialVersionUID = 1L;

    public enum Code {
        CONNECTION_TIMEOUT,
        READ_TIMEOUT,
        WRITE_TIMEOUT,
        INTERRUPTED,
        UNEXPECTED_CONNECTION,
        INCOMPLETE_MESSAGE,
        INVALID_MESSAGE,
        RUN_ID_MISMATCH,
        SCRIPT_IDENTITY_MISMATCH,
        RESPONSE_FAILED,
        IO_ERROR,
        CLEANUP_FAILED
    }

    private final Code code;

    WorkerTransportException(Code code) {
        super(code.name(), null);
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
