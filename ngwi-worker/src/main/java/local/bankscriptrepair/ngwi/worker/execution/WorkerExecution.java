package local.bankscriptrepair.ngwi.worker.execution;

import static local.bankscriptrepair.ngwi.worker.protocol.WorkerResult.WorkerFailureCode.ARTIFACT_VERIFICATION_FAILED;
import static local.bankscriptrepair.ngwi.worker.protocol.WorkerResult.WorkerFailureCode.CLEANUP_FAILED;
import static local.bankscriptrepair.ngwi.worker.protocol.WorkerResult.WorkerFailureCode.SCRIPT_EXECUTION_FAILED;
import static local.bankscriptrepair.ngwi.worker.protocol.WorkerResult.WorkerFailureCode.SCRIPT_LOADING_FAILED;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.ServiceConfigurationError;

import local.bankscriptrepair.bankscript.api.BankScript;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector;
import local.bankscriptrepair.hintsdk.RunEvidence;
import local.bankscriptrepair.ngwi.worker.artifact.ArtifactVerificationException;
import local.bankscriptrepair.ngwi.worker.artifact.ArtifactVerifier;
import local.bankscriptrepair.ngwi.worker.loading.BankScriptLoader;
import local.bankscriptrepair.ngwi.worker.loading.BankScriptLoadingException;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerRequest;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerResult;
import local.bankscriptrepair.ngwi.worker.protocol.SnapshotEvidence;

/** Runs inside one dedicated worker JVM whose bootstrap paths came from the launcher. */
public final class WorkerExecution {
    private final Path runDirectory;
    private final Path chromium;
    private final boolean container;

    public WorkerExecution(Path runDirectory, Path chromium) {
        this(runDirectory, chromium, false);
    }

    public WorkerExecution(Path runDirectory, Path chromium, boolean container) {
        this.runDirectory = runDirectory;
        this.chromium = chromium;
        this.container = container;
    }

    public WorkerResult execute(WorkerRequest request) {
        try (var browserLauncher = ChromiumLauncher.prepare(runDirectory, chromium, container)) {
            var bundle = new ArtifactVerifier().verify(Path.of(request.bundleLocation()),
                    request.script().artifactDigest(), runDirectory);
            try (var loaded = new BankScriptLoader().load(bundle, request.implementationClass())) {
                return run(request, loaded.script());
            }
        } catch (ArtifactVerificationException error) {
            boolean cleanupFailed = error.code() == ArtifactVerificationException.Code.CLEANUP_FAILED
                    || error.getSuppressed().length != 0;
            return WorkerResult.workerFailure(request, cleanupFailed ? CLEANUP_FAILED : ARTIFACT_VERIFICATION_FAILED);
        } catch (BankScriptLoadingException error) {
            boolean cleanupFailed = error.code() == BankScriptLoadingException.Code.CLEANUP_FAILED
                    || error.getSuppressed().length != 0;
            return WorkerResult.workerFailure(request, cleanupFailed ? CLEANUP_FAILED : SCRIPT_LOADING_FAILED);
        } catch (ChromiumLauncher.CleanupFailure error) {
            return WorkerResult.workerFailure(request, CLEANUP_FAILED);
        } catch (IOException | RuntimeException | LinkageError | ServiceConfigurationError error) {
            return WorkerResult.workerFailure(request,
                    error.getSuppressed().length == 0 ? SCRIPT_EXECUTION_FAILED : CLEANUP_FAILED);
        }
    }

    private static WorkerResult run(WorkerRequest request, BankScript script) {
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        thread.setContextClassLoader(script.getClass().getClassLoader());
        var collector = collector(request);
        WorkerResult result;
        Throwable observedFailure = null;
        try {
            var snapshot = collector == null ? script.run(request.config()) : script.run(request.config(), collector);
            result = WorkerResult.success(request, snapshot);
        } catch (BankScriptException failure) {
            observedFailure = failure;
            result = WorkerResult.scriptFailure(request, failure);
        } catch (RuntimeException | LinkageError | ServiceConfigurationError | AssertionError error) {
            observedFailure = error;
            result = WorkerResult.workerFailure(request, SCRIPT_EXECUTION_FAILED);
        } finally {
            thread.setContextClassLoader(previous);
        }
        if (collector == null) return result;
        RunEvidence.Trace trace = null;
        if (collector.telemetryEnabled()) {
            try {
                trace = collector.trace(failureKind(observedFailure), ownedFrames(observedFailure, script.getClass().getName()));
            } catch (RuntimeException | LinkageError ignored) {
                // Observability never replaces the worker result.
            }
        }
        return result.withEvidence(SnapshotEvidence.encode(request, collector.captures(), trace));
    }

    private static RunEvidence.FailureKind failureKind(Throwable failure) {
        if (failure == null) return null;
        if (failure instanceof BankScriptException) return RunEvidence.FailureKind.BANK_SCRIPT;
        if (failure instanceof AssertionError) return RunEvidence.FailureKind.ASSERTION;
        if (failure instanceof LinkageError) return RunEvidence.FailureKind.LINKAGE;
        if (failure instanceof RuntimeException) return RunEvidence.FailureKind.RUNTIME;
        return RunEvidence.FailureKind.OTHER;
    }

    static List<RunEvidence.Frame> ownedFrames(Throwable failure, String entry) {
        // The final API exception cannot override getStackTrace with script-controlled code.
        if (!(failure instanceof BankScriptException)) return List.of();
        var frames = new ArrayList<RunEvidence.Frame>();
        var reported = failure.getStackTrace();
        for (int i = 0; i < Math.min(32, reported.length) && frames.size() < 4; i++) {
            var frame = reported[i];
            var owner = frame.getClassName();
            var site = owner.equals(entry) ? RunEvidence.CodeSite.SCRIPT_ENTRY
                    : owner.equals(HtmlSnapshotCollector.class.getName()) ? RunEvidence.CodeSite.SDK
                    : owner.equals(WorkerExecution.class.getName()) ? RunEvidence.CodeSite.WORKER : null;
            if (site != null && frame.getLineNumber() > 0 && frame.getLineNumber() <= 65535) {
                frames.add(new RunEvidence.Frame(site, frame.getLineNumber()));
            }
        }
        return frames;
    }

    private static HtmlSnapshotCollector collector(WorkerRequest request) {
        var plan = request.evidence();
        if (plan == null) return null;
        try {
            var collector = new HtmlSnapshotCollector(SnapshotEvidence.identity(request), plan.policy(), plan.workerTimeLeft(),
                    plan.successes());
            if (request.protocolVersion() == WorkerRequest.TIMELINE_PROTOCOL_VERSION) collector.enableTimeline();
            return collector;
        } catch (RuntimeException | LinkageError error) {
            return null;
        }
    }
}
