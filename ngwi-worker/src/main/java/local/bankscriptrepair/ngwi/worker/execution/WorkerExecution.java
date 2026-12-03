package local.bankscriptrepair.ngwi.worker.execution;

import static local.bankscriptrepair.ngwi.worker.protocol.WorkerResult.WorkerFailureCode.ARTIFACT_VERIFICATION_FAILED;
import static local.bankscriptrepair.ngwi.worker.protocol.WorkerResult.WorkerFailureCode.CLEANUP_FAILED;
import static local.bankscriptrepair.ngwi.worker.protocol.WorkerResult.WorkerFailureCode.SCRIPT_EXECUTION_FAILED;
import static local.bankscriptrepair.ngwi.worker.protocol.WorkerResult.WorkerFailureCode.SCRIPT_LOADING_FAILED;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ServiceConfigurationError;

import local.bankscriptrepair.bankscript.api.BankScript;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector;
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
        try {
            var snapshot = collector == null ? script.run(request.config()) : script.run(request.config(), collector);
            result = WorkerResult.success(request, snapshot);
        } catch (BankScriptException failure) {
            result = WorkerResult.scriptFailure(request, failure);
        } catch (RuntimeException | LinkageError | ServiceConfigurationError | AssertionError error) {
            result = WorkerResult.workerFailure(request, SCRIPT_EXECUTION_FAILED);
        } finally {
            thread.setContextClassLoader(previous);
        }
        return collector == null ? result : result.withEvidence(SnapshotEvidence.encode(request, collector.captures()));
    }

    private static HtmlSnapshotCollector collector(WorkerRequest request) {
        var plan = request.evidence();
        if (plan == null) return null;
        try {
            return new HtmlSnapshotCollector(SnapshotEvidence.identity(request), plan.policy(), plan.workerTimeLeft(),
                    plan.successes());
        } catch (RuntimeException | LinkageError error) {
            return null;
        }
    }
}
