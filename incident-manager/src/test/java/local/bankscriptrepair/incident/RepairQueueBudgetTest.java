package local.bankscriptrepair.incident;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RepairQueueBudgetTest {
    @Test void repairAgentSupportsTenBoundedModelSendsAcrossItsTwoStages() {
        assertEquals(10, RepairQueue.MAX_SENDS_PER_JOB);
        assertEquals(10, RepairQueue.MAX_CLAIMS_PER_JOB);
        assertEquals(5, RepairQueue.MAX_SENDS_PER_STAGE);
        assertTrue(RepairQueue.withinJobBudget(9, 4, 9L * 8192, 4L * 2000 + 1000, 8192, 2000));
        assertFalse(RepairQueue.withinJobBudget(10, 4, 9L * 8192, 4L * 2000 + 1000, 8192, 2000));
        assertFalse(RepairQueue.withinJobBudget(9, 5, 9L * 8192, 4L * 2000 + 1000, 8192, 2000));
        assertFalse(RepairQueue.withinJobBudget(9, 4, RepairQueue.MAX_JOB_INPUT_TOKENS, 0, 8192, 1000));
        assertFalse(RepairQueue.withinJobBudget(9, 4, 0, RepairQueue.MAX_JOB_OUTPUT_TOKENS, 8192, 1000));
    }
}
