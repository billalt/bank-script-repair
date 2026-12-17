package local.bankscriptrepair.incident;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import static local.bankscriptrepair.incident.InvestigationContract.*;
import static org.junit.jupiter.api.Assertions.*;

class InvestigationReviewTest {
    @Test void declinesEarlyAbstentionWhileKnownCaptureAndSourceLeadsRemain() {
        var runtime = turn(1, Tool.RUN_EVIDENCE, "{\"offset\":0}", "OK", """
                {"events":[{"kind":"MATCH_COUNT","count":0,"document":1,"frameRole":"MAIN"},
                           {"kind":"CAPTURED","document":1,"frameRole":"MAIN"}],
                 "sourceFiles":[{"id":"f0","sdk":false}],
                 "failureFrames":[{"site":"SCRIPT_ENTRY","line":3}]}
                """, List.of());
        var baseline = turn(2, Tool.SNAPSHOT, "{\"id\":\"baseline\",\"offset\":0}", "OK", "{}", List.of());
        var anchor = turn(3, Tool.SNAPSHOT, "{\"id\":\"anchor\",\"offset\":0}", "OK", "{}", List.of());
        var otherLines = turn(4, Tool.READ_SOURCE, "{\"file\":\"f0\",\"first\":1,\"last\":3}", "OK", "{}",
                List.of(new SourceRange("f0", 1, 2)));
        var source = turn(5, Tool.READ_SOURCE, "{\"file\":\"f0\",\"first\":3,\"last\":4}", "OK", "{}",
                List.of(new SourceRange("f0", 3, 4)));

        assertEquals(Diagnostic.INVESTIGATION_RUNTIME_PENDING, rejected(List.of(), Disposition.ABSTAIN, 1));
        assertEquals(Diagnostic.INVESTIGATION_CAPTURE_PENDING, rejected(List.of(runtime, baseline), Disposition.ABSTAIN, 3));
        assertEquals(Diagnostic.INVESTIGATION_SOURCE_PENDING,
                rejected(List.of(runtime, anchor, otherLines), Disposition.FINDINGS, 5));
        assertDoesNotThrow(() -> InvestigationReview.requireReviewed(
                null, Disposition.FINDINGS, List.of(runtime, source, anchor), 6));
        assertDoesNotThrow(() -> InvestigationReview.requireReviewed(null, Disposition.ABSTAIN, List.of(runtime), 10));
        assertEquals(Diagnostic.INVESTIGATION_CAPTURE_PENDING, rejected(List.of(runtime), Disposition.FINDINGS, 10));
    }

    @Test void allowsAbstentionForConflictingOrUnavailableEvidence() {
        var contradictory = turn(1, Tool.RUN_EVIDENCE, "{\"offset\":0}", "OK", """
                {"events":[{"kind":"NAVIGATION_OK","document":1},{"kind":"NAVIGATION_FAILED","document":1},
                           {"kind":"MATCH_COUNT","count":0,"document":2},{"kind":"CAPTURED","document":1}],
                 "sourceFiles":[{"id":"f0","sdk":false},{"id":"f1","sdk":false}],
                 "failureFrames":[{"site":"SCRIPT_ENTRY","line":3}]}
                """, List.of());
        var unavailable = turn(1, Tool.RUN_EVIDENCE, "{\"offset\":0}", "MISSING", "{}", List.of());
        assertDoesNotThrow(() -> InvestigationReview.requireReviewed(null, Disposition.ABSTAIN, List.of(contradictory), 2));
        assertDoesNotThrow(() -> InvestigationReview.requireReviewed(null, Disposition.ABSTAIN, List.of(unavailable), 2));
    }

    @Test void acceptsCollectorEvidenceOnlyWhenItCoversThePinnedEntryFrame() {
        var runtime = new InvestigationEvidence.Collected("c1", "RUNTIME", "OK", "a".repeat(40),
                "b".repeat(64), "c".repeat(64), null, 0, 0,
                FailureEvent.JSON.readTree("{\"frames\":[{\"site\":\"SCRIPT_ENTRY\",\"line\":7}]}"));
        var entry = new InvestigationEvidence.Collected("c2", "SOURCE", "OK", "a".repeat(40),
                "b".repeat(64), "d".repeat(64), "f0", 5, 9,
                FailureEvent.JSON.readTree("{\"role\":\"ENTRY\"}"));
        var packet = new InvestigationEvidence.Packet("READY", "a".repeat(40), "b".repeat(64),
                "e".repeat(64), List.of(runtime, entry));

        assertDoesNotThrow(() -> InvestigationReview.requireReviewed(null, Disposition.FINDINGS, List.of(), 3, packet));
        var missingFrame = new InvestigationEvidence.Collected("c2", "SOURCE", "OK", "a".repeat(40),
                "b".repeat(64), "d".repeat(64), "f0", 8, 12,
                FailureEvent.JSON.readTree("{\"role\":\"ENTRY\"}"));
        var incomplete = new InvestigationEvidence.Packet("READY", "a".repeat(40), "b".repeat(64),
                "f".repeat(64), List.of(runtime, missingFrame));
        assertEquals(Diagnostic.INVESTIGATION_SOURCE_PENDING, assertThrows(DecisionRejected.class,
                () -> InvestigationReview.requireReviewed(null, Disposition.FINDINGS, List.of(), 3, incomplete)).diagnostic);
    }

    @Test void reservesTheSolCacheWriteCeiling() {
        assertEquals(24_000, reservationMicro("gpt-5.4-mini"));
        assertEquals(56_000, reservationMicro("gpt-6.2-sol"));
        assertEquals(0, reservationMicro("gpt-6.2-sol", true));
        assertEquals(56_000, reservationMicro("gpt-6.2-sol", false));
    }

    private static Diagnostic rejected(List<Turn> history, Disposition disposition, int step) {
        return assertThrows(DecisionRejected.class,
                () -> InvestigationReview.requireReviewed(null, disposition, history, step)).diagnostic;
    }

    private static Turn turn(int step, Tool tool, String arguments, String status, String data,
                             List<SourceRange> ranges) {
        return new Turn(UUID.randomUUID(), step, new Action(tool, FailureEvent.JSON.readTree(arguments)),
                new Receipt("e" + step, status, FailureEvent.JSON.readTree(data), ranges));
    }
}
