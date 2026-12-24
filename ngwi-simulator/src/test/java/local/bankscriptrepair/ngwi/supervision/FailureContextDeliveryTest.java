package local.bankscriptrepair.ngwi.supervision;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.bankscript.api.FailureReason;
import local.bankscriptrepair.hintsdk.HtmlSnapshot;
import local.bankscriptrepair.hintsdk.FailureContext;
import local.bankscriptrepair.hintsdk.HtmlSnapshot.RunIdentity;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector.Capture;
import local.bankscriptrepair.hintsdk.ReleaseEvidence;
import local.bankscriptrepair.ngwi.worker.protocol.ScriptIdentity;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerRequest;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerResult;

import static org.junit.jupiter.api.Assertions.*;

class FailureContextDeliveryTest {
    @Test void aBundleCannotAssignOneStepIdToTwoFailureReasons(@TempDir Path directory) throws Exception {
        String digest = "a".repeat(64);
        String prefix = "step\t" + digest + "\tGET_TRANSACTIONS\t";
        Path catalog = Files.writeString(directory.resolve("release.tsv"),
                prefix + "SELECTOR_MISMATCH\ttransactions.require-rows\tLAYOUT_CANDIDATE\n"
                + prefix + "AUTHENTICATION_FAILED\ttransactions.require-rows\tAUTHENTICATION\n");
        assertThrows(IllegalArgumentException.class, () -> ReleaseEvidence.load(catalog.toString()));
    }

    @Test void onlyTheReviewedTerminalFailureAndItsUniqueCaptureGainContext(@TempDir Path directory) throws Exception {
        String digest = "a".repeat(64);
        var releases = ReleaseEvidence.load(Files.writeString(directory.resolve("release.tsv"), "step\t" + digest
                + "\tGET_TRANSACTIONS\tSELECTOR_MISMATCH\ttransactions.require-rows\tLAYOUT_CANDIDATE\n").toString());
        var run = new RunIdentity(UUID.randomUUID(), "bank", "v1", "release", digest);
        var identity = new ScriptIdentity(run.bankId(), run.scriptVersion(), run.artifactRevision(), run.artifactDigest());
        var terminal = result(run.runId(), identity, "transactions.require-rows");
        var failure = capture(run, Outcome.FAILURE);
        var success = capture(run, Outcome.SUCCESS);
        assertNotNull(SnapshotKafkaDelivery.classify(List.of(success, failure), terminal, releases));
        var incomplete = new WorkerResult(terminal.protocolVersion(), terminal.runId(), identity, terminal.status(),
                null, new WorkerResult.ScriptFailure(BankOperation.GET_TRANSACTIONS, null,
                        FailureReason.SELECTOR_MISMATCH, null,
                        List.of(local.bankscriptrepair.bankscript.api.BankScriptException.CleanupResource.PAGE),
                        "transactions.require-rows"), null);
        assertNull(SnapshotKafkaDelivery.classify(List.of(failure), incomplete, releases));
        assertNull(SnapshotKafkaDelivery.classify(List.of(success), terminal, releases));
        assertNull(SnapshotKafkaDelivery.classify(List.of(failure, failure), terminal, releases));
        assertNull(SnapshotKafkaDelivery.classify(List.of(failure), result(UUID.randomUUID(), identity,
                "transactions.require-rows"), releases));
        assertNull(SnapshotKafkaDelivery.classify(List.of(failure), result(run.runId(), identity,
                "transactions.caller-supplied"), releases));
    }

    @Test void classifiedTerminalDiagnosticsDoNotPromoteGenericNavigationFailures(@TempDir Path directory) throws Exception {
        String digest = "a".repeat(64);
        String prefix = "step\t" + digest + "\t";
        var releases = ReleaseEvidence.load(Files.writeString(directory.resolve("release.tsv"),
                prefix + "LOGIN\tAUTHENTICATION_FAILED\tlogin.check-authentication\tAUTHENTICATION\n"
                + prefix + "START_BROWSER\tBROWSER_START_FAILED\tbrowser.start-failed\tINFRASTRUCTURE\n").toString());
        var run = new RunIdentity(UUID.randomUUID(), "bank", "v1", "release", digest);
        var identity = new ScriptIdentity(run.bankId(), run.scriptVersion(), run.artifactRevision(), run.artifactDigest());
        var login = new Capture(new HtmlSnapshot(run, Instant.now(), BankOperation.LOGIN, PageRole.LOGIN_FORM,
                Outcome.FAILURE, "<body></body>", digest), "0\tbody\t\t\t");
        var auth = diagnostic(run, identity, BankOperation.LOGIN, FailureReason.AUTHENTICATION_FAILED, "login.check-authentication");
        assertEquals(FailureContext.Category.AUTHENTICATION,
                SnapshotKafkaDelivery.classify(List.of(login), auth, releases).category());
        var browser = diagnostic(run, identity, BankOperation.START_BROWSER, FailureReason.BROWSER_START_FAILED, null);
        var start = new Capture(new HtmlSnapshot(run, Instant.now(), BankOperation.START_BROWSER, PageRole.LOGIN_FORM,
                Outcome.FAILURE, "<body></body>", digest), "0\tbody\t\t\t");
        assertEquals(FailureContext.Category.INFRASTRUCTURE,
                SnapshotKafkaDelivery.classify(List.of(start), browser, releases).category());
        assertNull(SnapshotKafkaDelivery.classify(List.of(login), browser, releases));
        assertNull(SnapshotKafkaDelivery.classify(List.of(login),
                diagnostic(run, identity, BankOperation.LOGIN, FailureReason.NAVIGATION_FAILED, null), releases));
    }

    private static WorkerResult diagnostic(RunIdentity run, ScriptIdentity identity, BankOperation operation,
                                           FailureReason reason, String step) {
        return new WorkerResult(WorkerRequest.CLASSIFIED_PROTOCOL_VERSION, run.runId(), identity, WorkerResult.Status.SCRIPT_FAILURE,
                null, new WorkerResult.ScriptFailure(operation, null, reason, null, List.of(), step), null);
    }

    private static WorkerResult result(UUID run, ScriptIdentity script, String step) {
        return new WorkerResult(WorkerRequest.CLASSIFIED_PROTOCOL_VERSION, run, script, WorkerResult.Status.SCRIPT_FAILURE,
                null, new WorkerResult.ScriptFailure(BankOperation.GET_TRANSACTIONS, null,
                FailureReason.SELECTOR_MISMATCH, null, List.of(), step), null);
    }

    private static Capture capture(RunIdentity run, Outcome outcome) {
        return new Capture(new HtmlSnapshot(run, Instant.now(), BankOperation.GET_TRANSACTIONS, PageRole.TRANSACTIONS,
                outcome, "<body></body>", "a".repeat(64)), "0\tbody\t\t\t");
    }
}
