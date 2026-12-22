package local.bankscriptrepair.snapshot;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
class ExecutionIdentifiers {
    record Identity(UUID runId, String operationalId) {}
    private final JdbcClient jdbc;

    ExecutionIdentifiers(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public Identity register(UUID run) {
        jdbc.sql("""
                INSERT INTO execution_operational_id(run_id) SELECT :run
                WHERE NOT EXISTS (SELECT 1 FROM execution_operational_id WHERE run_id=:run)
                ON CONFLICT (run_id) DO NOTHING
                """).param("run", run).update();
        return find(run.toString());
    }

    Identity find(String reference) {
        if (reference.matches("RUN[0-9]{9,19}")) {
            return jdbc.sql("SELECT run_id,operational_id FROM execution_operational_id WHERE operational_id=:id")
                    .param("id", reference).query(Identity.class).optional().orElseThrow(SnapshotFailure::notFound);
        }
        UUID run;
        try {
            run = UUID.fromString(reference);
            if (!run.toString().equalsIgnoreCase(reference)) throw new IllegalArgumentException();
        } catch (IllegalArgumentException error) {
            throw SnapshotFailure.invalid();
        }
        return jdbc.sql("SELECT run_id,operational_id FROM execution_operational_id WHERE run_id=:id")
                .param("id", run).query(Identity.class).optional().orElseThrow(SnapshotFailure::notFound);
    }

    List<Identity> findAll(List<UUID> runs) {
        if (runs.isEmpty() || runs.size() > 100) throw SnapshotFailure.invalid();
        return jdbc.sql("SELECT run_id,operational_id FROM execution_operational_id WHERE run_id IN (:ids)")
                .param("ids", runs).query(Identity.class).list();
    }
}
