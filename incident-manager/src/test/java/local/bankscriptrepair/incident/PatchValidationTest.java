package local.bankscriptrepair.incident;

import java.util.List;

import org.junit.jupiter.api.Test;

import static local.bankscriptrepair.incident.PatchValidation.*;
import static org.junit.jupiter.api.Assertions.*;

class PatchValidationTest {
    @Test void successfulReportRequiresEveryIndependentCheck() {
        assertTrue(new Report(Code.OK, Stage.FAILURE, List.of(Stage.values())).valid());
        assertFalse(new Report(Code.OK, Stage.PATCH, List.of(Stage.SOURCE, Stage.PATCH)).valid());
        assertFalse(new Report(Code.OK, Stage.SOURCE, List.of(Stage.SOURCE, Stage.SOURCE)).valid());
    }

    @Test void failureReportCanPreserveTheCompletedChecks() {
        var report = new Report(Code.MISSING_RECORDS, Stage.TARGET,
                List.of(Stage.SOURCE, Stage.PATCH, Stage.ORIGINAL, Stage.COMPILE, Stage.TESTS));
        assertTrue(report.valid());
        assertFalse(new Report(Code.TIMEOUT, null, List.of()).valid());
    }
}
