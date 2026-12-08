package local.bankscriptrepair.snapshot;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import local.bankscriptrepair.bankscript.api.BankOperationObserver.EvidenceKind;
import local.bankscriptrepair.hintsdk.RunEvidence;

@Service
class RunEvidenceStore {
    private final JdbcClient jdbc;
    private final SnapshotRepository snapshots;

    RunEvidenceStore(JdbcClient jdbc, SnapshotRepository snapshots) {
        this.jdbc = jdbc;
        this.snapshots = snapshots;
    }

    record Receipt(int schemaVersion, String eventId, UUID runId) {}
    enum Availability { METADATA_MATCHED, UNAVAILABLE, IDENTITY_MISMATCH }
    record Reference(RunEvidence.Observation observation, Availability availability, String contentSha256) {}
    enum Link { NOT_APPLICABLE, UNLINKED, LINKED }
    record Step(RunEvidence.Event event, Link link, Integer observationNo) {}
    record View(RunEvidence manifest, String coverage, List<Step> timeline, List<Reference> references) {}

    @Transactional
    public void store(RunEvidence manifest) {
        UUID id = manifest.run().runId();
        String json = SnapshotIngestion.JSON.writeValueAsString(manifest);
        jdbc.sql("SET LOCAL synchronous_commit = on").update();
        jdbc.sql("""
                INSERT INTO snapshot_run_evidence(run_id,manifest) VALUES (:id,CAST(:json AS jsonb))
                ON CONFLICT (run_id) DO NOTHING
                """).param("id", id).param("json", json).update();
        if (!jdbc.sql("""
                SELECT manifest=CAST(:json AS jsonb) FROM snapshot_run_evidence WHERE run_id=:id
                """).param("id", id).param("json", json).query(Boolean.class).single()) throw SnapshotFailure.conflict();
        jdbc.sql("""
                INSERT INTO snapshot_outbox(event_id,topic,bank_id,run_id,evidence_run_id,payload)
                VALUES (:event,:topic,:bank,:id,:id,CAST(:receipt AS jsonb))
                ON CONFLICT (event_id) DO NOTHING
                """).param("event", manifest.eventId()).param("topic", RunEvidence.STORED)
                .param("bank", manifest.run().bankId()).param("id", id)
                .param("receipt", SnapshotIngestion.JSON.writeValueAsString(new Receipt(1, manifest.eventId(), id)))
                .update();
    }

    View read(UUID id) {
        var manifest = jdbc.sql("SELECT manifest::text FROM snapshot_run_evidence WHERE run_id=:id")
                .param("id", id).query(String.class).optional()
                .map(json -> SnapshotIngestion.JSON.readValue(json, RunEvidence.class))
                .orElseThrow(SnapshotFailure::notFound);
        Map<Integer, SnapshotObservation> stored = snapshots.forRun(id).stream()
                .collect(Collectors.toMap(SnapshotObservation::observationNo, Function.identity()));
        var references = manifest.observations().stream().map(ref -> {
            var actual = stored.get(ref.observationNo());
            var status = actual == null ? Availability.UNAVAILABLE
                    : matches(manifest, ref, actual) ? Availability.METADATA_MATCHED : Availability.IDENTITY_MISMATCH;
            return new Reference(ref, status, status == Availability.METADATA_MATCHED ? actual.contentSha256() : null);
        }).toList();
        var ordered = manifest.trace().events().stream().map(event -> {
            if (event.kind() != EvidenceKind.CAPTURED) return new Step(event, Link.NOT_APPLICABLE, null);
            var matches = manifest.observations().stream().filter(ref -> ref.matches(event)).toList();
            if (matches.size() == 1) {
                var ref = matches.getFirst();
                if (manifest.trace().events().stream().filter(ref::matches).count() == 1) {
                    return new Step(event, Link.LINKED, ref.observationNo());
                }
            }
            return new Step(event, Link.UNLINKED, null);
        }).toList();
        // Even an intact manifest covers only the instrumented actions. The HTML endpoint verifies bytes separately.
        return new View(manifest, "BEST_EFFORT", ordered, references);
    }

    private static boolean matches(RunEvidence manifest, RunEvidence.Observation ref, SnapshotObservation actual) {
        return actual.run().equals(manifest.run()) && actual.observedAt().equals(ref.at())
                && actual.operation() == ref.operation() && actual.pageRole() == ref.pageRole()
                && actual.outcome() == ref.outcome() && actual.structuralSha256().equals(ref.structuralSha256());
    }
}
