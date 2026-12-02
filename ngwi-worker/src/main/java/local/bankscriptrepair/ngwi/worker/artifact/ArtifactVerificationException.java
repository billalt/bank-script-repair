package local.bankscriptrepair.ngwi.worker.artifact;

import java.io.IOException;
import java.io.Serial;

/** A verification failure with a safe, stable diagnostic code. */
public final class ArtifactVerificationException extends IOException {
    @Serial
    private static final long serialVersionUID = 1L;

    public enum Code {
        INVALID_EXPECTED_DIGEST,
        INVALID_BUNDLE_PATH,
        MISSING_MANIFEST,
        INVALID_MANIFEST,
        MANIFEST_TOO_LARGE,
        MANIFEST_DIGEST_MISMATCH,
        DUPLICATE_JAR,
        MISSING_JAR,
        UNLISTED_JAR,
        ARTIFACT_TOO_LARGE,
        JAR_DIGEST_MISMATCH,
        INVALID_JAR,
        JAR_CLASS_PATH_NOT_ALLOWED,
        IO_ERROR,
        CLEANUP_FAILED
    }

    private final Code code;

    ArtifactVerificationException(Code code) {
        super(code.name());
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
