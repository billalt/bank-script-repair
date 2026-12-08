package local.bankscriptrepair.snapshot;

import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents;
import local.bankscriptrepair.hintsdk.DomNormalization;
import local.bankscriptrepair.hintsdk.FailureContext;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.hintsdk.HtmlSnapshot.RunIdentity;

@Repository
class SnapshotRepository {
    private final JdbcClient jdbc;

    SnapshotRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<SnapshotObservation> find(SnapshotObservation.Id id) {
        return jdbc.sql("""
                SELECT * FROM snapshot_observation WHERE run_id = :run AND observation_no = :no
                """).param("run", id.runId()).param("no", id.observationNo()).query(SnapshotRepository::map).optional();
    }

    Optional<SnapshotObservation> baseline(SnapshotObservation.Baseline query) {
        return jdbc.sql("""
                SELECT * FROM snapshot_observation
                WHERE bank_id = :bank AND script_version = :version AND artifact_digest = :digest
                  AND operation = :operation AND page_role = :role AND outcome = 'SUCCESS'
                  AND (observed_second, observed_nano) < (:second, :nano)
                ORDER BY observed_second DESC, observed_nano DESC, run_id DESC, observation_no DESC
                LIMIT 1
                """).param("bank", query.bankId()).param("version", query.scriptVersion())
                .param("digest", query.artifactDigest()).param("operation", query.operation().name())
                .param("role", query.pageRole().name()).param("second", query.before().getEpochSecond())
                .param("nano", query.before().getNano()).query(SnapshotRepository::map).optional();
    }

    List<SnapshotObservation> forRun(UUID runId) {
        return jdbc.sql("SELECT * FROM snapshot_observation WHERE run_id=:run ORDER BY observation_no LIMIT 16")
                .param("run", runId).query(SnapshotRepository::map).list();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void insert(SnapshotObservation observation, boolean enqueueEvents, DomNormalization.Result normalization) {
        insert(observation, enqueueEvents, normalization, true, false, null, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void insert(SnapshotObservation observation, boolean enqueueEvents, DomNormalization.Result normalization,
                       boolean publishV2, boolean publishV3, String profileId, FailureContext context) {
        jdbc.sql("SET LOCAL synchronous_commit = on").update();
        var run = observation.run();
        int inserted = jdbc.sql("""
                INSERT INTO snapshot_observation (run_id, observation_no, bank_id, script_version, artifact_revision,
                  artifact_digest, operation, page_role, outcome, observed_second, observed_nano,
                  structural_sha256, content_sha256, byte_length)
                VALUES (:run, :no, :bank, :version, :revision, :digest, :operation, :role, :outcome,
                  :second, :nano, :structural, :content, :length)
                ON CONFLICT (run_id, observation_no) DO NOTHING
                """).param("run", run.runId()).param("no", observation.observationNo()).param("bank", run.bankId())
                .param("version", run.scriptVersion()).param("revision", run.artifactRevision())
                .param("digest", run.artifactDigest()).param("operation", observation.operation().name())
                .param("role", observation.pageRole().name()).param("outcome", observation.outcome().name())
                .param("second", observation.observedAt().getEpochSecond()).param("nano", observation.observedAt().getNano())
                .param("structural", observation.structuralSha256()).param("content", observation.contentSha256())
                .param("length", observation.byteLength()).update();
        if (inserted == 0 && find(new SnapshotObservation.Id(run.runId(), observation.observationNo()))
                .filter(observation::equals).isEmpty()) {
            throw SnapshotFailure.conflict();
        }
        if (context != null) {
            int matched = jdbc.sql("""
                    UPDATE snapshot_observation SET failure_context=CAST(:context AS jsonb)
                    WHERE run_id=:run AND observation_no=:no
                      AND (failure_context IS NULL OR failure_context=CAST(:context AS jsonb))
                    """).param("run", run.runId()).param("no", observation.observationNo())
                    .param("context", SnapshotIngestion.JSON.writeValueAsString(context)).update();
            if (matched != 1) throw SnapshotFailure.conflict();
        }
        if (enqueueEvents) {
            var kind = observation.outcome() == Outcome.FAILURE ? "failure-stored" : "stored";
            var event = new SnapshotKafkaEvents.Stored(SnapshotKafkaEvents.VERSION,
                    SnapshotKafkaEvents.id(kind, run.runId(), observation.observationNo()), run,
                    observation.observationNo(), observation.observedAt().toString(), observation.operation(),
                    observation.pageRole(), observation.outcome(), observation.structuralSha256(),
                    observation.contentSha256(), observation.byteLength());
            enqueue(event.eventId(), event.topic(), run, observation.observationNo(), event);
            if (publishV2 && normalization != null) {
                enqueue(event.eventId() + "/v2", SnapshotKafkaEvents.FAILURE_STORED_V2, run, observation.observationNo(),
                        new SnapshotKafkaEvents.NormalizedFailure(2, event, normalization));
            }
            if (publishV3 && normalization != null) {
                // A legacy replay may arrive after a classified write. Use the durable context.
                var accepted = jdbc.sql("""
                        SELECT failure_context::text FROM snapshot_observation WHERE run_id=:run AND observation_no=:no
                        """).param("run", run.runId()).param("no", observation.observationNo()).query(String.class)
                        .optional().map(value -> SnapshotIngestion.JSON.readValue(value, FailureContext.class)).orElse(null);
                enqueue(event.eventId() + "/v3", SnapshotKafkaEvents.FAILURE_STORED_V3, run, observation.observationNo(),
                        new SnapshotKafkaEvents.ClassifiedFailure(3, event, normalization, profileId, accepted));
            }
        }
    }

    private void enqueue(String outboxId, String topic, RunIdentity run, int number, Object payload) {
        jdbc.sql("""
                INSERT INTO snapshot_outbox (event_id, topic, bank_id, run_id, observation_no, payload)
                VALUES (:id, :topic, :bank, :run, :no, CAST(:payload AS jsonb))
                ON CONFLICT (event_id) DO NOTHING
                """).param("id", outboxId).param("topic", topic).param("bank", run.bankId())
                .param("run", run.runId()).param("no", number)
                .param("payload", SnapshotIngestion.JSON.writeValueAsString(payload)).update();
    }

    Set<String> referenced(Collection<String> digests) {
        if (digests.isEmpty()) return Set.of();
        return new HashSet<>(jdbc.sql("""
                SELECT DISTINCT content_sha256 FROM snapshot_observation WHERE content_sha256 IN (:digests)
                """).param("digests", digests).query(String.class).list());
    }

    private static SnapshotObservation map(ResultSet row, int rowNumber) throws SQLException {
        return new SnapshotObservation(new RunIdentity(row.getObject("run_id", UUID.class), row.getString("bank_id"),
                row.getString("script_version"), row.getString("artifact_revision"), row.getString("artifact_digest")),
                row.getInt("observation_no"), Instant.ofEpochSecond(row.getLong("observed_second"), row.getInt("observed_nano")),
                BankOperation.valueOf(row.getString("operation")), PageRole.valueOf(row.getString("page_role")),
                Outcome.valueOf(row.getString("outcome")), row.getString("structural_sha256"),
                row.getString("content_sha256"), row.getInt("byte_length"));
    }
}
