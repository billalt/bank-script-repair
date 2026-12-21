package local.bankscriptrepair.incident;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import local.bankscriptrepair.hintsdk.ReleaseEvidence;

final class RepairRequirements {
    enum Id { LOGIN_CONTROL_COMPARISON, LOGIN_CANDIDATE_READINESS, PARSER_COMPATIBILITY, UNCLASSIFIED }
    enum Status { RESOLVED, BLOCKED }
    enum EvidenceResult { SAME_SANITIZED_CONTROLS, VERIFIED_FORM_ROLES, READY_TO_PROPOSE, VERIFIED_SELECTOR_SUBSTITUTION, EVIDENCE_MISSING, UNCLASSIFIED }

    record Question(Id id, String question) {}
    record Resolution(Id id, Status status, EvidenceResult result, List<String> evidence,
                      Integer legacyQuestionIndex, String validationProfileDigest) {}
    record LegacyReview(UUID investigation, String findingsDigest, Map<Integer, List<Id>> questions) {}
    record LegacyReviews(List<LegacyReview> reviews) {}

    static Map<Integer, List<Id>> reviewed(Path repository, UUID investigation, String digest) throws IOException {
        if (repository == null) return Map.of();
        var path = repository.resolve("infrastructure/validation/profiles/legacy-requirement-reviews.json");
        var config = FailureEvent.JSON.readValue(ReleaseEvidence.read(path, 16_384), LegacyReviews.class);
        var matches = config.reviews().stream().filter(review -> investigation.equals(review.investigation())
                && digest.equals(review.findingsDigest())).toList();
        return matches.size() == 1 ? matches.getFirst().questions() : Map.of();
    }

    record ParserReview(UUID investigation, String findingsDigest, List<Integer> structuredIndexes) {}
    record ParserReviews(List<ParserReview> reviews) {}

    static java.util.Set<Integer> reviewedParserQuestions(Path repository, UUID investigation, String digest) throws IOException {
        if (repository == null) return java.util.Set.of();
        var path = repository.resolve("infrastructure/validation/profiles/legacy-parser-requirements.json");
        var config = FailureEvent.JSON.readValue(ReleaseEvidence.read(path, 16_384), ParserReviews.class);
        var matches = config.reviews().stream().filter(review -> investigation.equals(review.investigation())
                && digest.equals(review.findingsDigest())).toList();
        return matches.size() == 1 ? java.util.Set.copyOf(matches.getFirst().structuredIndexes()) : java.util.Set.of();
    }

    static List<Resolution> resolve(List<Question> structured, int legacyCount, Map<Integer, List<Id>> legacy,
                                    List<String> snapshots, boolean controlsVerified, boolean sameSanitizedControls,
                                    List<String> sourceAndRuntime, boolean sourceAndScopeVerified, String profileDigest) {
        return resolve(structured, legacyCount, legacy, snapshots, controlsVerified, sameSanitizedControls,
                sourceAndRuntime, sourceAndScopeVerified, profileDigest, java.util.Set.of(), false);
    }

    static List<Resolution> resolve(List<Question> structured, int legacyCount, Map<Integer, List<Id>> legacy,
                                    List<String> snapshots, boolean controlsVerified, boolean sameSanitizedControls,
                                    List<String> sourceAndRuntime, boolean sourceAndScopeVerified, String profileDigest,
                                    java.util.Set<Integer> reviewedParserIndexes, boolean parserVerified) {
        var resolutions = new ArrayList<Resolution>();
        if (structured != null) for (int index = 0; index < structured.size(); index++) {
            var declared = structured.get(index).id();
            boolean reviewed = declared == Id.UNCLASSIFIED && reviewedParserIndexes.contains(index);
            var id = reviewed ? Id.PARSER_COMPATIBILITY : declared;
            if (id == Id.PARSER_COMPATIBILITY && parserVerified && snapshots.size() == 2 && !sourceAndRuntime.isEmpty()) {
                var citations = java.util.stream.Stream.concat(snapshots.stream(), sourceAndRuntime.stream()).distinct().toList();
                resolutions.add(new Resolution(id, Status.RESOLVED, EvidenceResult.VERIFIED_SELECTOR_SUBSTITUTION,
                        citations, reviewed ? index : null, profileDigest));
            } else {
                resolutions.add(resolve(id, reviewed ? index : null, snapshots, controlsVerified, sameSanitizedControls,
                        sourceAndRuntime, sourceAndScopeVerified, profileDigest));
            }
        }
        for (int index = 0; index < legacyCount; index++) {
            var ids = legacy.getOrDefault(index, List.of());
            if (ids.isEmpty()) ids = List.of(Id.UNCLASSIFIED);
            for (Id id : ids) resolutions.add(resolve(id, index, snapshots, controlsVerified, sameSanitizedControls,
                    sourceAndRuntime, sourceAndScopeVerified, profileDigest));
        }
        return List.copyOf(resolutions);
    }

    private static Resolution resolve(Id id, Integer index, List<String> snapshots, boolean controlsVerified,
                                      boolean sameSanitizedControls, List<String> sourceAndRuntime,
                                      boolean sourceAndScopeVerified, String profileDigest) {
        boolean controlsReady = controlsVerified && snapshots.size() == 2;
        return switch (id) {
            case LOGIN_CONTROL_COMPARISON -> controlsReady
                    ? new Resolution(id, Status.RESOLVED, sameSanitizedControls
                        ? EvidenceResult.SAME_SANITIZED_CONTROLS : EvidenceResult.VERIFIED_FORM_ROLES, snapshots, index, null)
                    : blocked(id, index, EvidenceResult.EVIDENCE_MISSING);
            case LOGIN_CANDIDATE_READINESS -> controlsReady && sourceAndScopeVerified
                    && !sourceAndRuntime.isEmpty() && FailureEvent.hash(profileDigest)
                    ? new Resolution(id, Status.RESOLVED, EvidenceResult.READY_TO_PROPOSE,
                        java.util.stream.Stream.concat(snapshots.stream(), sourceAndRuntime.stream()).distinct().toList(),
                        index, profileDigest)
                    : blocked(id, index, EvidenceResult.EVIDENCE_MISSING);
            case PARSER_COMPATIBILITY -> blocked(id, index, EvidenceResult.EVIDENCE_MISSING);
            case UNCLASSIFIED -> blocked(id, index, EvidenceResult.UNCLASSIFIED);
        };
    }

    private static Resolution blocked(Id id, Integer index, EvidenceResult reason) {
        return new Resolution(id, Status.BLOCKED, reason, List.of(), index, null);
    }
}
