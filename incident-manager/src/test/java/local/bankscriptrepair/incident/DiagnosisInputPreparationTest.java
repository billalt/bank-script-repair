package local.bankscriptrepair.incident;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.bankscript.api.FailureReason;
import local.bankscriptrepair.hintsdk.DomNormalization;
import local.bankscriptrepair.hintsdk.FailureContext;
import local.bankscriptrepair.hintsdk.HtmlSnapshot.RunIdentity;
import local.bankscriptrepair.hintsdk.ReleaseEvidence;

import static local.bankscriptrepair.incident.DiagnosisInput.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class DiagnosisInputPreparationTest {
    @TempDir Path directory;

    @Test void preparesOnlyReferencesVerifiedAgainstTheExactRelease() throws Exception {
        String artifact = "a".repeat(64);
        String commit = "b".repeat(40);
        byte[] manifest = ("source-v1\t" + artifact + "\tbank-source\t" + commit
                + "\nextractor/Rows.java\t" + "c".repeat(64) + "\t100\n").getBytes(StandardCharsets.US_ASCII);
        String digest = ReleaseEvidence.sha256(manifest);
        var catalog = Files.writeString(directory.resolve("release.tsv"), "source\t" + artifact + "\tbank-source\t"
                + commit + "\t" + digest + "\nstep\t" + artifact
                + "\tGET_TRANSACTIONS\tSELECTOR_MISMATCH\ttransactions.require-marked-rows\tLAYOUT_CANDIDATE\n");
        var preparation = new DiagnosisInputPreparation(catalog.toString(), directory.toString());
        var failure = evidence(artifact, Outcome.FAILURE);
        var baseline = evidence(artifact, Outcome.SUCCESS);
        var trusted = new FailureContext(BankOperation.GET_TRANSACTIONS, FailureReason.SELECTOR_MISMATCH,
                "transactions.require-marked-rows", FailureContext.Category.LAYOUT_CANDIDATE);
        var context = new DiagnosisQueue.Context(failure, baseline, false, false, null, null,
                1, UUID.randomUUID(), 1, trusted);
        var shape = new DomNormalization.Result(1, DomNormalization.Status.AMBIGUOUS, null);

        assertEquals(SOURCE_MISSING, prepare(preparation, context, baseline, shape).status());
        Path installed = directory.resolve(digest + ".tsv");
        Files.writeString(installed, new String(manifest, StandardCharsets.US_ASCII).replace(commit, "d".repeat(40)));
        assertEquals(SOURCE_UNVERIFIED, prepare(preparation, context, baseline, shape).status());
        var mismatchedSource = new ReleaseEvidence.Source("e".repeat(64), "bank-source", commit, digest);
        assertFalse(mismatchedSource.verifies(manifest));
        Files.write(installed, manifest);
        var ready = prepare(preparation, context, baseline, shape);
        assertEquals(READY, ready.status());
        var json = FailureEvent.JSON.readTree(ready.json());
        assertEquals(commit, json.path("source").path("commit").asText());
        assertEquals(artifact, json.path("source").path("bundleDigest").asText());
        assertEquals(failure.run().runId().toString(), json.path("failure").path("run").path("runId").asText());
        assertFalse(ready.json().contains("extractor/Rows.java"));

        var unrelated = new DiagnosisQueue.Context(evidence("e".repeat(64), Outcome.FAILURE), baseline, false, false,
                null, null, 1, UUID.randomUUID(), 1, trusted);
        assertEquals(POLICY_MISMATCH, prepare(preparation, unrelated, baseline, shape).status());
        Files.write(installed, new byte[8193]);
        assertEquals(INPUT_BUDGET_EXCEEDED, prepare(preparation, context, baseline, shape).status());
    }

    private static DiagnosisInput.Preparation prepare(DiagnosisInputPreparation preparation, DiagnosisQueue.Context context,
                                                      EvidenceReference baseline, DomNormalization.Result shape) {
        return preparation.prepare(UUID.randomUUID(), context, baseline, shape, shape, null,
                System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2));
    }

    private static EvidenceReference evidence(String digest, Outcome outcome) {
        return new EvidenceReference(new RunIdentity(UUID.randomUUID(), "bank", "v1", "r1", digest), 0,
                Instant.now().getEpochSecond(), 0, BankOperation.GET_TRANSACTIONS, PageRole.TRANSACTIONS,
                outcome, "c".repeat(64), "d".repeat(64), 36);
    }
}
