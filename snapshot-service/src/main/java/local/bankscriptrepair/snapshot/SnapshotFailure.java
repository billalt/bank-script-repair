package local.bankscriptrepair.snapshot;

import org.springframework.http.HttpStatus;

final class SnapshotFailure extends RuntimeException {
    final HttpStatus status;
    final String code;

    SnapshotFailure(HttpStatus status, String code) {
        super(code);
        this.status = status;
        this.code = code;
    }

    static SnapshotFailure invalid() {
        return new SnapshotFailure(HttpStatus.BAD_REQUEST, "INVALID_SNAPSHOT_REQUEST");
    }

    static SnapshotFailure conflict() {
        return new SnapshotFailure(HttpStatus.CONFLICT, "OBSERVATION_ID_CONFLICT");
    }

    static SnapshotFailure notFound() {
        return new SnapshotFailure(HttpStatus.NOT_FOUND, "SNAPSHOT_NOT_FOUND");
    }

    static SnapshotFailure unavailable() {
        return new SnapshotFailure(HttpStatus.SERVICE_UNAVAILABLE, "SNAPSHOT_STORAGE_UNAVAILABLE");
    }

    static SnapshotFailure corrupt() {
        return new SnapshotFailure(HttpStatus.SERVICE_UNAVAILABLE, "SNAPSHOT_CONTENT_CORRUPT");
    }
}
