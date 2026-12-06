package local.bankscriptrepair.incident;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.hintsdk.DomNormalization;
import local.bankscriptrepair.hintsdk.HtmlSnapshot.RunIdentity;

import static local.bankscriptrepair.incident.FailureEventTest.A;
import static local.bankscriptrepair.incident.FailureEventTest.B;
import static org.junit.jupiter.api.Assertions.*;

class EvidenceReferenceTest {
    private final Instant observed = Instant.parse("2026-12-06T01:02:03.123456789Z");

    @Test void onlyAnExactScopeSuccessStrictlyBeforeTheFailureQualifies() {
        var failure = ref("bank", "v1", A, BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.FAILURE, observed);
        var earlier = observed.minusNanos(1);
        assertTrue(ref("bank", "v1", A, BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.SUCCESS, earlier).baselineFor(failure));
        assertFalse(ref("other", "v1", A, BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.SUCCESS, earlier).baselineFor(failure));
        assertFalse(ref("bank", "v2", A, BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.SUCCESS, earlier).baselineFor(failure));
        assertFalse(ref("bank", "v1", B, BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.SUCCESS, earlier).baselineFor(failure));
        assertFalse(ref("bank", "v1", A, BankOperation.LOGIN, PageRole.ACCOUNTS, Outcome.SUCCESS, earlier).baselineFor(failure));
        assertFalse(ref("bank", "v1", A, BankOperation.GET_ACCOUNTS, PageRole.LOGIN_FORM, Outcome.SUCCESS, earlier).baselineFor(failure));
        assertFalse(ref("bank", "v1", A, BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.FAILURE, earlier).baselineFor(failure));
        assertFalse(ref("bank", "v1", A, BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.SUCCESS, observed).baselineFor(failure));
        assertFalse(ref("bank", "v1", A, BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.SUCCESS, observed.plusNanos(1))
                .baselineFor(failure));
    }

    @Test void metadataRequiresAnExactSizeAndPreservesNanoseconds() {
        var expected = ref("bank", "v1", A, BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.FAILURE, observed);
        var metadata = new SnapshotEvidenceClient.Metadata(expected.run(), 0, observed.toString(), expected.operation(),
                expected.pageRole(), expected.outcome(), A, B, 32);
        String json = FailureEvent.JSON.writeValueAsString(metadata);
        assertEquals(expected, SnapshotEvidenceClient.metadata(json.getBytes(StandardCharsets.UTF_8)));
        for (String invalid : new String[] {json.replace("\"byteLength\":32", "\"byteLength\":131073"),
                json.replace("\"byteLength\":32", "\"byteLength\":null"), json + "{}"}) {
            assertEquals(SnapshotEvidenceClient.Fault.CORRUPT, assertThrows(SnapshotEvidenceClient.EvidenceFailure.class,
                    () -> SnapshotEvidenceClient.metadata(invalid.getBytes(StandardCharsets.UTF_8))).fault);
        }
    }

    @Test void diagnosisDistinguishesCardinalityChangesFromStructuralChangesAndUnknowns() {
        var failure = ref("bank", "v1", A, BankOperation.GET_ACCOUNTS, PageRole.ACCOUNTS, Outcome.FAILURE, observed);
        var baseline = new EvidenceReference(failure.run(), 0, failure.observedSecond() - 1, 0, failure.operation(),
                failure.pageRole(), Outcome.SUCCESS, B, A, 64);
        var shape = new DomNormalization.Result(1, DomNormalization.Status.KNOWN, A);
        var distinct = new DomNormalization.Result(1, DomNormalization.Status.KNOWN, B);
        var ambiguous = new DomNormalization.Result(1, DomNormalization.Status.AMBIGUOUS, null);
        var renamed = new DomNormalization.Result(1, DomNormalization.Status.ANCHOR_MISSING, null);
        assertEquals(DiagnosisFinding.DATA_VARIATION_ONLY, DiagnosisFinding.compare(failure, shape, baseline, shape));
        assertEquals(DiagnosisFinding.STRUCTURE_CHANGED, DiagnosisFinding.compare(failure, shape, baseline, distinct));
        assertEquals(DiagnosisFinding.STRUCTURE_CHANGED, DiagnosisFinding.compare(failure, renamed, baseline, shape));
        assertEquals(DiagnosisFinding.NORMALIZATION_UNKNOWN, DiagnosisFinding.compare(failure, ambiguous, baseline, shape));
        assertEquals(DiagnosisFinding.STRUCTURE_UNCHANGED, DiagnosisFinding.compare(failure, ambiguous, failure, ambiguous));
    }

    private static EvidenceReference ref(String bank, String version, String digest, BankOperation operation,
                                         PageRole role, Outcome outcome, Instant time) {
        return new EvidenceReference(new RunIdentity(UUID.randomUUID(), bank, version, "r1", digest), 0,
                time.getEpochSecond(), time.getNano(), operation, role, outcome, A, B, 32);
    }
}
