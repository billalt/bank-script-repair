package local.bankscriptrepair.ngwi.worker.protocol;

import java.io.IOException;
import java.io.Serial;

/** Protocol errors expose a fixed code only. Raw JSON and underlying errors are sensitive. */
public final class WorkerProtocolException extends IOException {
    @Serial
    private static final long serialVersionUID = 1L;

    public enum Code {
        INVALID_LENGTH,
        MESSAGE_TOO_LARGE,
        TRUNCATED_FRAME,
        INVALID_MESSAGE,
        IO_ERROR
    }

    private final Code code;

    WorkerProtocolException(Code code) {
        super(code.name(), null);
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
