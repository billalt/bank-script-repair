package local.bankscriptrepair.ngwi.execution;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.BankSnapshot;
import local.bankscriptrepair.ngwi.registry.ScriptRegistration;

import static local.bankscriptrepair.ngwi.execution.RunRequest.requireIdentifier;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record RunOutcome(
        UUID runId,
        String bankId,
        String scriptVersion,
        String artifactRevision,
        String artifactDigest,
        RunStatus status,
        @JsonFormat(shape = JsonFormat.Shape.STRING) Duration duration,
        BankSnapshot snapshot,
        ScriptFailure scriptFailure,
        InfrastructureFailureCode infrastructureFailure,
        String operationalId) {
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");

    public RunOutcome(UUID runId, String bankId, String scriptVersion, String artifactRevision, String artifactDigest,
                      RunStatus status, Duration duration, BankSnapshot snapshot, ScriptFailure scriptFailure,
                      InfrastructureFailureCode infrastructureFailure) {
        this(runId, bankId, scriptVersion, artifactRevision, artifactDigest, status, duration, snapshot, scriptFailure,
                infrastructureFailure, null);
    }

    public RunOutcome withOperationalId(String id) {
        return new RunOutcome(runId, bankId, scriptVersion, artifactRevision, artifactDigest, status, duration, snapshot,
                scriptFailure, infrastructureFailure, id);
    }

    public RunOutcome {
        Objects.requireNonNull(runId, "runId");
        requireIdentifier(bankId, "bankId");
        requireIdentifier(scriptVersion, "scriptVersion");
        requireIdentifier(artifactRevision, "artifactRevision");
        if (artifactDigest == null || !DIGEST.matcher(artifactDigest).matches()) {
            throw new IllegalArgumentException("Invalid artifactDigest");
        }
        Objects.requireNonNull(status, "status");
        if (Objects.requireNonNull(duration, "duration").isNegative()) {
            throw new IllegalArgumentException("Duration must not be negative");
        }

        boolean validPayload = switch (status) {
            case SUCCESS -> snapshot != null && scriptFailure == null && infrastructureFailure == null;
            case SCRIPT_FAILURE -> snapshot == null && scriptFailure != null && infrastructureFailure == null;
            case TIMEOUT -> snapshot == null && scriptFailure == null && infrastructureFailure == null;
            case INFRASTRUCTURE_FAILURE -> snapshot == null && scriptFailure == null && infrastructureFailure != null;
        };
        if (!validPayload) {
            throw new IllegalArgumentException("Outcome payload does not match status");
        }
    }

    public static RunOutcome success(UUID runId, ScriptRegistration script, Duration duration, BankSnapshot snapshot) {
        return fromRegistration(runId, script, duration, RunStatus.SUCCESS, snapshot, null, null);
    }

    public static RunOutcome scriptFailure(UUID runId, ScriptRegistration script, Duration duration,
                                           BankScriptException failure) {
        if (!script.bankId().equals(failure.bankId()) || !script.scriptVersion().equals(failure.scriptVersion())) {
            throw new IllegalArgumentException("Script failure identity does not match the selected registration");
        }
        return fromRegistration(runId, script, duration, RunStatus.SCRIPT_FAILURE,
                null, ScriptFailure.from(failure), null);
    }

    public static RunOutcome timeout(UUID runId, ScriptRegistration script, Duration duration) {
        return fromRegistration(runId, script, duration, RunStatus.TIMEOUT, null, null, null);
    }

    public static RunOutcome infrastructureFailure(UUID runId, ScriptRegistration script, Duration duration,
                                                    InfrastructureFailureCode failure) {
        return fromRegistration(runId, script, duration, RunStatus.INFRASTRUCTURE_FAILURE, null, null, failure);
    }

    private static RunOutcome fromRegistration(UUID runId, ScriptRegistration script, Duration duration,
                                               RunStatus status, BankSnapshot snapshot, ScriptFailure scriptFailure,
                                               InfrastructureFailureCode infrastructureFailure) {
        return new RunOutcome(runId, script.bankId(), script.scriptVersion(), script.artifactRevision(),
                script.artifactDigest(), status, duration, snapshot, scriptFailure, infrastructureFailure);
    }

    @Override
    public String toString() {
        return "RunOutcome[runId=" + runId + ", status=" + status + ", duration=" + duration
                + ", scriptFailure=" + scriptFailure + ", infrastructureFailure=" + infrastructureFailure + "]";
    }
}
