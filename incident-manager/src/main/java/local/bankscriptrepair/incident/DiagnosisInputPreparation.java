package local.bankscriptrepair.incident;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import local.bankscriptrepair.hintsdk.DomNormalization;
import local.bankscriptrepair.hintsdk.FailureContext;
import local.bankscriptrepair.hintsdk.ReleaseEvidence;

import static local.bankscriptrepair.incident.DiagnosisInput.Preparation.blocked;
import static local.bankscriptrepair.incident.DiagnosisInput.Status.*;

@Component
final class DiagnosisInputPreparation {
    private static final int MAX_METADATA = 8 * 1024;
    private final ReleaseEvidence releases;
    private final Path manifests;

    DiagnosisInputPreparation(@Value("${failure.release-catalog:}") String catalog,
                              @Value("${failure.source-manifests:}") String manifestDirectory) {
        releases = ReleaseEvidence.load(catalog);
        manifests = manifestDirectory.isBlank() ? null : Path.of(manifestDirectory);
    }

    DiagnosisInput.Preparation prepare(UUID job, DiagnosisQueue.Context context, EvidenceReference baseline,
                                     DomNormalization.Result failureShape, DomNormalization.Result baselineShape,
                                     String profileId, long deadline) {
        var failure = context.failure();
        var classification = context.classification();
        if (classification == null || classification.category() != FailureContext.Category.LAYOUT_CANDIDATE) {
            return blocked(INELIGIBLE);
        }
        if (!releases.trusts(failure.run().artifactDigest(), classification)
                || (context.profileId() != null && !context.profileId().equals(profileId))) {
            return blocked(POLICY_MISMATCH);
        }
        var source = releases.source(failure.run().artifactDigest());
        if (source == null || manifests == null) return blocked(SOURCE_MISSING);
        if (System.nanoTime() - deadline >= 0) return blocked(INPUT_BUDGET_EXCEEDED);
        Path manifest = manifests.resolve(source.manifestSha256() + ".tsv");
        try {
            if (Files.notExists(manifest)) return blocked(SOURCE_MISSING);
            if (Files.size(manifest) > MAX_METADATA) return blocked(INPUT_BUDGET_EXCEEDED);
            if (!source.verifies(ReleaseEvidence.read(manifest, MAX_METADATA))) return blocked(SOURCE_UNVERIFIED);
        } catch (NoSuchFileException error) {
            return blocked(SOURCE_MISSING);
        } catch (IOException error) {
            return blocked(SOURCE_UNVERIFIED);
        }
        if (System.nanoTime() - deadline >= 0) return blocked(INPUT_BUDGET_EXCEEDED);
        var input = new DiagnosisInput(1, job, context.generation(), context.incident(), context.epoch(), classification,
                failure, baseline, failureShape, baselineShape, profileId, source);
        String json = FailureEvent.JSON.writeValueAsString(input);
        return json.getBytes(StandardCharsets.UTF_8).length > MAX_METADATA ? blocked(INPUT_BUDGET_EXCEEDED)
                : new DiagnosisInput.Preparation(READY, json);
    }
}
