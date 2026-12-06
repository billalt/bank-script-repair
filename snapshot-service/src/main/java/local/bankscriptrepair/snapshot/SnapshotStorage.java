package local.bankscriptrepair.snapshot;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.hintsdk.DomNormalizationPolicies;
import local.bankscriptrepair.hintsdk.FailureContext;
import local.bankscriptrepair.hintsdk.ReleaseEvidence;
import local.bankscriptrepair.hintsdk.HtmlSnapshot;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

@Service
final class SnapshotStorage {
    private final SnapshotRepository repository;
    private final SnapshotObjects objects;
    private final SnapshotSettings settings;
    private final boolean publishNormalizedFailures;
    private final boolean publishClassifiedFailures;
    private final ReleaseEvidence releases;
    private final DomNormalizationPolicies normalizationPolicies;

    SnapshotStorage(SnapshotRepository repository, SnapshotObjects objects, SnapshotSettings settings,
                    @Value("${snapshot.kafka.normalized-failures:false}") boolean publishNormalizedFailures,
                    @Value("${dom.normalization.policy-file:}") String policyFile,
                    @Value("${snapshot.kafka.classified-failures:false}") boolean publishClassifiedFailures,
                    @Value("${failure.release-catalog:}") String releaseCatalog) {
        this.repository = repository;
        this.objects = objects;
        this.settings = settings;
        this.publishNormalizedFailures = publishNormalizedFailures;
        this.publishClassifiedFailures = publishClassifiedFailures;
        this.releases = ReleaseEvidence.load(releaseCatalog);
        this.normalizationPolicies = DomNormalizationPolicies.load(policyFile);
    }

    SnapshotObservation ingest(HtmlSnapshot snapshot, int observationNo, boolean enqueueEvents, FailureContext context) {
        if (context != null && (!enqueueEvents || !publishClassifiedFailures || snapshot.outcome() != Outcome.FAILURE
                || snapshot.operation() != context.operation() || !releases.trusts(snapshot.run().artifactDigest(), context))) {
            throw SnapshotFailure.invalid();
        }
        byte[] html = snapshot.sanitizedHtml().getBytes(StandardCharsets.UTF_8);
        var row = new SnapshotObservation(snapshot.run(), observationNo, snapshot.observedAt(), snapshot.operation(),
                snapshot.pageRole(), snapshot.outcome(), snapshot.structuralSha256(), SnapshotObjects.sha256(html), html.length);
        var id = new SnapshotObservation.Id(row.run().runId(), observationNo);
        if (repository.find(id).filter(existing -> !existing.equals(row)).isPresent()) {
            throw SnapshotFailure.conflict();
        }
        objects.putVerified(row, html);
        var normalization = enqueueEvents && (publishNormalizedFailures || publishClassifiedFailures) && snapshot.outcome() == Outcome.FAILURE
                ? normalizationPolicies.normalize(snapshot.sanitizedHtml(), snapshot.run(), snapshot.pageRole()) : null;
        String profile = normalization != null && normalization.sha256() != null
                ? normalizationPolicies.profileId(snapshot.run(), snapshot.pageRole()) : null;
        repository.insert(row, enqueueEvents, normalization, publishNormalizedFailures, publishClassifiedFailures, profile, context);
        return row;
    }

    SnapshotObservation baseline(SnapshotObservation.Baseline query) {
        return repository.baseline(query).orElseThrow(SnapshotFailure::notFound);
    }

    byte[] html(SnapshotObservation.Id id) {
        try {
            return objects.readVerified(metadata(id));
        } catch (NoSuchKeyException missing) {
            throw new SnapshotFailure(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "SNAPSHOT_CONTENT_MISSING");
        }
    }

    SnapshotObservation metadata(SnapshotObservation.Id id) {
        return repository.find(id).orElseThrow(SnapshotFailure::notFound);
    }

    SnapshotObjects.Page orphans(int limit, String cursor) {
        Instant cutoff = Instant.now().minus(settings.orphanGrace());
        var page = objects.list(limit, cursor);
        List<SnapshotObjects.StoredObject> older = page.objects().stream()
                .filter(object -> object.lastModified().isBefore(cutoff)).toList();
        var referenced = repository.referenced(older.stream().map(SnapshotObjects.StoredObject::contentSha256).toList());
        return new SnapshotObjects.Page(older.stream()
                .filter(object -> !referenced.contains(object.contentSha256())).toList(), page.nextCursor());
    }
}
