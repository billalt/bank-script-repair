package local.bankscriptrepair.ngwi.worker.protocol;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.annotation.JsonDeserialize;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.BankScriptException.CleanupResource;
import local.bankscriptrepair.bankscript.api.BankSnapshot;
import local.bankscriptrepair.bankscript.api.FailureReason;

/** One worker result. NGWI owns the overall timeout and the final execution outcome. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record WorkerResult(
        int protocolVersion,
        UUID runId,
        ScriptIdentity script,
        Status status,
        BankSnapshot snapshot,
        ScriptFailure scriptFailure,
        WorkerFailureCode workerFailureCode,
        @JsonDeserialize(using = SnapshotEvidence.OptionalField.class) String evidence) {

    public WorkerResult(int protocolVersion, UUID runId, ScriptIdentity script, Status status,
                        BankSnapshot snapshot, ScriptFailure scriptFailure, WorkerFailureCode workerFailureCode) {
        this(protocolVersion, runId, script, status, snapshot, scriptFailure, workerFailureCode, null);
    }

    public WorkerResult withEvidence(String evidence) {
        return new WorkerResult(protocolVersion, runId, script, status, snapshot, scriptFailure, workerFailureCode,
                evidence);
    }

    public enum Status {
        SUCCESS,
        SCRIPT_FAILURE,
        WORKER_FAILURE
    }

    public enum WorkerFailureCode {
        ARTIFACT_VERIFICATION_FAILED,
        SCRIPT_LOADING_FAILED,
        SCRIPT_EXECUTION_FAILED,
        CLEANUP_FAILED
    }

    public WorkerResult {
        WorkerRequest.requireProtocolVersion(protocolVersion);
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(script, "script");
        Objects.requireNonNull(status, "status");
        if ((snapshot != null) != (status == Status.SUCCESS)
                || (scriptFailure != null) != (status == Status.SCRIPT_FAILURE)
                || (workerFailureCode != null) != (status == Status.WORKER_FAILURE)
                || (scriptFailure != null && scriptFailure.stepId() != null
                    && protocolVersion != WorkerRequest.CLASSIFIED_PROTOCOL_VERSION)) {
            throw new IllegalArgumentException("Invalid worker result payload");
        }
    }

    public static WorkerResult success(WorkerRequest request, BankSnapshot snapshot) {
        return new WorkerResult(request.protocolVersion(), request.runId(), request.script(),
                Status.SUCCESS, snapshot, null, null);
    }

    public static WorkerResult scriptFailure(WorkerRequest request, BankScriptException failure) {
        if (!request.script().bankId().equals(failure.bankId())
                || !request.script().scriptVersion().equals(failure.scriptVersion())) {
            throw new IllegalArgumentException("Script failure identity differs from request");
        }
        String selector = failure.selector();
        var diagnostic = new ScriptFailure(failure.operation(), ScriptFailure.isValidSelector(selector) ? selector : null,
                failure.failureReason(), failure.safePagePath(), failure.cleanupFailures(),
                request.protocolVersion() == WorkerRequest.CLASSIFIED_PROTOCOL_VERSION ? failure.stepId() : null);
        return new WorkerResult(request.protocolVersion(), request.runId(), request.script(),
                Status.SCRIPT_FAILURE, null, diagnostic, null);
    }

    public static WorkerResult workerFailure(WorkerRequest request, WorkerFailureCode code) {
        return new WorkerResult(request.protocolVersion(), request.runId(), request.script(),
                Status.WORKER_FAILURE, null, null, code);
    }

    @Override
    public String toString() {
        return "WorkerResult[protocolVersion=" + protocolVersion + ", runId=" + runId + ", status=" + status + "]";
    }

    /** Carries trusted diagnostic values only. Syntax checks do not detect sensitive values. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ScriptFailure(
            BankOperation operation,
            String selector,
            FailureReason failureReason,
            String safePagePath,
            List<CleanupResource> cleanupFailures,
            String stepId) {

        public ScriptFailure(BankOperation operation, String selector, FailureReason failureReason,
                             String safePagePath, List<CleanupResource> cleanupFailures) {
            this(operation, selector, failureReason, safePagePath, cleanupFailures, null);
        }

        private static final Pattern SELECTOR = Pattern.compile(
                "(?:[A-Za-z][A-Za-z0-9-]*)?(?:[.#][A-Za-z_][A-Za-z0-9_-]*)+"
                        + "|:scope > (?:\\*|[A-Za-z][A-Za-z0-9-]*(?:[.#][A-Za-z_][A-Za-z0-9_-]*)*)");
        private static final Pattern PAGE_PATH = Pattern.compile("/[A-Za-z0-9/._~-]*");
        private static final Pattern DOT_SEGMENT = Pattern.compile("/\\.{1,2}(?:/|$)");

        public ScriptFailure {
            Objects.requireNonNull(operation, "operation");
            if (stepId != null && !stepId.matches("[a-z][a-z0-9.-]{0,63}")) {
                throw new IllegalArgumentException("Invalid failure step ID");
            }
            Objects.requireNonNull(failureReason, "failureReason");
            if (!isValidSelector(selector)) {
                throw new IllegalArgumentException("Invalid diagnostic selector");
            }
            if (safePagePath != null && (!PAGE_PATH.matcher(safePagePath).matches()
                    || safePagePath.contains("//") || DOT_SEGMENT.matcher(safePagePath).find())) {
                throw new IllegalArgumentException("Invalid diagnostic page path");
            }
            cleanupFailures = List.copyOf(Objects.requireNonNull(cleanupFailures, "cleanupFailures"));
            if (Set.copyOf(cleanupFailures).size() != cleanupFailures.size()) {
                throw new IllegalArgumentException("Duplicate cleanup failure labels");
            }
        }

        private static boolean isValidSelector(String selector) {
            return selector == null || (selector.length() <= 256 && SELECTOR.matcher(selector).matches());
        }

        @Override
        public String toString() {
            return "ScriptFailure[operation=" + operation + ", failureReason=" + failureReason
                    + ", cleanupFailures=" + cleanupFailures + "]";
        }
    }
}
