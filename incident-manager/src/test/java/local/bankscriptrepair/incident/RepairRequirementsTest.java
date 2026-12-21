package local.bankscriptrepair.incident;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static local.bankscriptrepair.incident.RepairRequirements.*;
import static org.junit.jupiter.api.Assertions.*;

class RepairRequirementsTest {
    private static final List<String> SNAPSHOTS = List.of("c2", "c3");
    private static final List<String> SOURCE = List.of("c1", "p1");
    private static final String PROFILE = "a".repeat(64);

    @Test
    void equivalentWordingUsesTheSameTypedResolutionAndEvidence() {
        var first = resolve(List.of(new Question(Id.LOGIN_CONTROL_COMPARISON, "Did the controls change?")),
                0, Map.of(), SNAPSHOTS, true, true, SOURCE, true, PROFILE);
        var second = resolve(List.of(new Question(Id.LOGIN_CONTROL_COMPARISON, "Compare the login widgets across layouts.")),
                0, Map.of(), SNAPSHOTS, true, true, SOURCE, true, PROFILE);
        assertEquals(first, second);
        assertEquals(EvidenceResult.SAME_SANITIZED_CONTROLS, first.getFirst().result());
        assertEquals(SNAPSHOTS, first.getFirst().evidence());
    }

    @Test
    void missingControlComparisonOrCandidateInputsStillBlock() {
        var questions = List.of(new Question(Id.LOGIN_CONTROL_COMPARISON, "Compare controls."),
                new Question(Id.LOGIN_CANDIDATE_READINESS, "Is there enough evidence to propose a patch?"));
        var missingBaseline = resolve(questions, 0, Map.of(), List.of("c2"), true, true, SOURCE, true, PROFILE);
        assertTrue(missingBaseline.stream().allMatch(item -> item.status() == Status.BLOCKED));
        var missingSource = resolve(questions, 0, Map.of(), SNAPSHOTS, true, true, SOURCE, false, PROFILE);
        assertEquals(List.of(Status.RESOLVED, Status.BLOCKED), missingSource.stream().map(Resolution::status).toList());
        var missingProfile = resolve(questions, 0, Map.of(), SNAPSHOTS, true, true, SOURCE, true, null);
        assertEquals(Status.BLOCKED, missingProfile.get(1).status());
    }

    @Test
    void legacyReviewRequiresTheExactOriginalRecord(@org.junit.jupiter.api.io.TempDir java.nio.file.Path repo)
            throws Exception {
        var id = java.util.UUID.randomUUID();
        var path = repo.resolve("infrastructure/validation/profiles/legacy-requirement-reviews.json");
        java.nio.file.Files.createDirectories(path.getParent());
        java.nio.file.Files.writeString(path, """
                {"reviews":[{"investigation":"%s","findingsDigest":"%s",
                "questions":{"0":["LOGIN_CONTROL_COMPARISON"]}}]}
                """.formatted(id, PROFILE));
        assertEquals(Map.of(0, List.of(Id.LOGIN_CONTROL_COMPARISON)), reviewed(repo, id, PROFILE));
        assertTrue(reviewed(repo, id, "b".repeat(64)).isEmpty());
        assertTrue(reviewed(repo, java.util.UUID.randomUUID(), PROFILE).isEmpty());
    }

    @Test
    void reviewedHistoricalParserQuestionStillRequiresCompatibilityProof() {
        var questions = List.of(new Question(Id.UNCLASSIFIED, "Will the parser accept the replacement rows?"),
                new Question(Id.UNCLASSIFIED, "Can navigation change to another origin?"));
        var reviews = java.util.Set.of(0);
        var verified = resolve(questions, 0, Map.of(), SNAPSHOTS, false, false, SOURCE, false, PROFILE, reviews, true);
        assertEquals(EvidenceResult.VERIFIED_SELECTOR_SUBSTITUTION, verified.getFirst().result());
        assertEquals(Status.BLOCKED, verified.getLast().status());
        var unavailable = resolve(questions, 0, Map.of(), SNAPSHOTS, false, false, SOURCE, false, PROFILE, reviews, false);
        assertEquals(EvidenceResult.EVIDENCE_MISSING, unavailable.getFirst().result());
        assertTrue(unavailable.stream().allMatch(item -> item.status() == Status.BLOCKED));
    }

    @Test
    void unknownAndUnreviewedQuestionsCannotBorrowAnotherResolution() {
        var result = resolve(List.of(new Question(Id.UNCLASSIFIED, "Can this flow use a different redirect host?")),
                2, Map.of(0, List.of(Id.LOGIN_CONTROL_COMPARISON, Id.LOGIN_CANDIDATE_READINESS)),
                SNAPSHOTS, true, true, SOURCE, true, PROFILE);
        assertEquals(List.of(Status.BLOCKED, Status.RESOLVED, Status.RESOLVED, Status.BLOCKED),
                result.stream().map(Resolution::status).toList());
        assertEquals(EvidenceResult.READY_TO_PROPOSE, result.get(2).result());
        assertEquals(PROFILE, result.get(2).validationProfileDigest());
        assertEquals(1, result.getLast().legacyQuestionIndex());
    }
}
