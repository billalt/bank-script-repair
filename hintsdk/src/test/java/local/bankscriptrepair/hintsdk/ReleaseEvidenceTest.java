package local.bankscriptrepair.hintsdk;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.FailureReason;

class ReleaseEvidenceTest {
    @Test
    void classifiesMissingRuntimeStepOnlyFromUnambiguousArtifactScopedPolicy() throws Exception {
        String digest = "a".repeat(64);
        Path catalog = Files.createTempFile("release-evidence", ".tsv");
        try {
            Files.writeString(catalog, "step\t" + digest
                    + "\tLOGIN\tSELECTOR_MISMATCH\tlogin.selector-policy\tLAYOUT_CANDIDATE\n");
            var evidence = ReleaseEvidence.load(catalog.toString());
            var classification = evidence.classify(digest, BankOperation.LOGIN, FailureReason.SELECTOR_MISMATCH, null);
            assertNotNull(classification);
            assertEquals(FailureContext.Category.LAYOUT_CANDIDATE, classification.category());
            assertTrue(evidence.trusts(digest, classification));
            assertNull(evidence.classify("b".repeat(64), BankOperation.LOGIN, FailureReason.SELECTOR_MISMATCH, null));

            Files.writeString(catalog, "step\t" + digest
                    + "\tLOGIN\tSELECTOR_MISMATCH\tlogin.selector-policy\tLAYOUT_CANDIDATE\n"
                    + "step\t" + digest
                    + "\tLOGIN\tSELECTOR_MISMATCH\tlogin.selector-unknown-policy\tUNKNOWN\n");
            assertNull(ReleaseEvidence.load(catalog.toString()).classify(
                    digest, BankOperation.LOGIN, FailureReason.SELECTOR_MISMATCH, null));
        } finally {
            Files.deleteIfExists(catalog);
        }
    }
}
