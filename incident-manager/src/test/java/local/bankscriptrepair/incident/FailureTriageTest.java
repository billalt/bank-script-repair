package local.bankscriptrepair.incident;

import org.junit.jupiter.api.Test;
import local.bankscriptrepair.hintsdk.FailureContext;
import static local.bankscriptrepair.bankscript.api.BankOperation.LOGIN;
import static local.bankscriptrepair.bankscript.api.BankOperation.START_BROWSER;
import static local.bankscriptrepair.bankscript.api.FailureReason.SELECTOR_MISMATCH;
import static org.junit.jupiter.api.Assertions.*;

class FailureTriageTest {
    private static final FailureContext LAYOUT =
            new FailureContext(LOGIN, SELECTOR_MISMATCH, "login.form", FailureContext.Category.LAYOUT_CANDIDATE);

    @Test void onlyVerifiedChangedLayoutIsEligible() {
        var verified = FailureTriage.assess(LAYOUT, "COMPLETED", "STRUCTURE_CHANGED", "READY");
        assertTrue(verified.repairEligible());
        assertFalse(verified.workflow("BLOCKED", "CODING_EVIDENCE_MISSING").repairEligible());
        assertFalse(verified.workflow("ABSTAINED", null).repairEligible());
        assertFalse(FailureTriage.assess(null, "COMPLETED", "STRUCTURE_CHANGED", "READY").repairEligible());
        assertFalse(FailureTriage.assess(LAYOUT, "COMPLETED", "STRUCTURE_CHANGED", "SOURCE_MISSING").repairEligible());
        assertFalse(FailureTriage.assess(LAYOUT, "COMPLETED", "NORMALIZATION_UNKNOWN", "READY").repairEligible());
        assertFalse(FailureTriage.assess(LAYOUT, "COMPLETED", "DATA_VARIATION_ONLY", "READY").repairEligible());
        var unsupported = new FailureContext(START_BROWSER, SELECTOR_MISMATCH, "browser.selector",
                FailureContext.Category.LAYOUT_CANDIDATE);
        assertEquals(FailureTriage.Reason.UNSUPPORTED_OPERATION,
                FailureTriage.assess(unsupported, "COMPLETED", "STRUCTURE_CHANGED", "READY").reason());
        assertEquals(FailureTriage.Reason.EVIDENCE_CONFLICT,
                FailureTriage.assess(LAYOUT, "COMPLETED", "STRUCTURE_CHANGED", "POLICY_MISMATCH").reason());
    }

    @Test void providerStatusAndDiagnosticMustAgree() {
        assertEquals("NETWORK", FailureTriage.provider("PROVIDER_CONNECTION", null));
        assertEquals("TEMPORARY_PROVIDER", FailureTriage.provider("PROVIDER_UNAVAILABLE", 503));
        assertEquals("TEMPORARY_PROVIDER", FailureTriage.provider("PROVIDER_RATE_LIMIT", 429));
        assertEquals("UNKNOWN", FailureTriage.provider("PROVIDER_UNAVAILABLE", null));
        assertEquals("UNKNOWN", FailureTriage.provider("PROVIDER_TIMEOUT", null));
        assertEquals("UNKNOWN", FailureTriage.provider("PROVIDER_RATE_LIMIT", 200));
    }
}
