package local.bankscriptrepair.incident;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SharedAiBudgetTest {
    @Test void combinesBothDurableLedgersWithoutOverflowOrOverReservation() {
        assertTrue(SharedAiBudget.withinLimit(560_000, 0, 560_000, 1_120_000));
        assertTrue(SharedAiBudget.withinLimit(400_000, 500_000, 220_000, 1_120_000));
        assertFalse(SharedAiBudget.withinLimit(560_000, 0, 560_001, 1_120_000));
        assertFalse(SharedAiBudget.withinLimit(800_000, 400_000, 1, 1_120_000));
        assertFalse(SharedAiBudget.withinLimit(Long.MAX_VALUE, 1, 1, Long.MAX_VALUE));
        assertFalse(SharedAiBudget.withinLimit(-1, 0, 1, 1_120_000));
    }

    @Test void zeroCostOfflineReservationsDoNotConsumeTheSharedCeiling() {
        assertTrue(SharedAiBudget.withinLimit(1_120_000, 0, 0, 1_120_000));
    }
}
