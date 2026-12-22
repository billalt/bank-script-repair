package local.bankscriptrepair.incident;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
final class OperationalIds {
    enum Kind {
        INCIDENT("incident", "incident_id"), JOB("investigation_job", "job_id"),
        PACKAGE("coding_task_package", "package_id"), CANDIDATE("java_repair_candidate", "job_id");

        final String table;
        final String key;
        Kind(String table, String key) {
            this.table = table;
            this.key = key;
        }
    }

    private final JdbcClient jdbc;
    private final ObjectProvider<SnapshotEvidenceClient> snapshots;

    OperationalIds(JdbcClient jdbc, ObjectProvider<SnapshotEvidenceClient> snapshots) {
        this.jdbc = jdbc;
        this.snapshots = snapshots;
    }

    String display(Kind kind, UUID id) {
        if (id == null) return null;
        return jdbc.sql("SELECT operational_id FROM " + kind.table + " WHERE " + kind.key + "=:id")
                .param("id", id).query(String.class).optional().orElse(null);
    }

    UUID uuid(Kind kind, String reference) {
        String value = reference(reference);
        UUID uuid = parseUuid(value);
        if (uuid != null) return uuid;
        String prefix = switch (kind) {
            case INCIDENT -> "INC";
            case JOB -> "INV|COD";
            case PACKAGE -> "PKG";
            case CANDIDATE -> "REP";
        };
        if (!value.matches("(?:" + prefix + ")[0-9]{9,19}")) throw invalid();
        return jdbc.sql("SELECT " + kind.key + " FROM " + kind.table + " WHERE operational_id=:value")
                .param("value", value).query(UUID.class).optional().orElseThrow(OperationalIds::missing);
    }

    Map<UUID, String> displays(Kind kind, List<UUID> ids) {
        if (ids.isEmpty()) return Map.of();
        var map = new HashMap<UUID, String>();
        for (int index = 0; index < ids.size(); index += 100) {
            jdbc.sql("SELECT " + kind.key + ",operational_id FROM " + kind.table + " WHERE " + kind.key + " IN (:ids)")
                    .param("ids", ids.subList(index, Math.min(index + 100, ids.size())))
                    .query((r, n) -> Map.entry(r.getObject(1, UUID.class), r.getString(2)))
                    .list().forEach(entry -> map.put(entry.getKey(), entry.getValue()));
        }
        return map;
    }

    Map<UUID, String> executionDisplays(List<UUID> runs) {
        var snapshot = snapshots.getIfAvailable();
        return snapshot == null || runs.isEmpty() ? Map.of() : snapshot.executionIds(runs);
    }

    List<UUID> associatedIncidents(String reference) {
        String value = reference(reference);
        if (value.startsWith("VAL")) {
            return jdbc.sql("""
                    SELECT j.incident_id FROM validation_operational_id v
                    JOIN investigation_job j USING(job_id) WHERE v.operational_id=:value
                    """).param("value", value).query(UUID.class).list();
        }
        UUID id = parseUuid(value);
        String type = "";
        if (id == null) {
            type = value.substring(0, 3);
            if (type.equals("RUN")) {
                var snapshot = snapshots.getIfAvailable();
                id = snapshot == null ? null : snapshot.executionUuid(value).orElse(null);
                if (id == null) return List.of();
            } else {
                var kind = switch (type) {
                    case "INC" -> Kind.INCIDENT;
                    case "INV", "COD" -> Kind.JOB;
                    case "PKG" -> Kind.PACKAGE;
                    case "REP" -> Kind.CANDIDATE;
                    default -> throw invalid();
                };
                try {
                    id = uuid(kind, value);
                } catch (ResponseStatusException error) {
                    if (error.getStatusCode() != HttpStatus.NOT_FOUND) throw error;
                    return List.of();
                }
            }
        }
        var queries = new ArrayList<String>();
        if (type.isEmpty() || type.equals("INC"))
            queries.add("SELECT incident_id FROM incident WHERE incident_id=:id");
        if (type.isEmpty() || List.of("INV", "COD", "REP").contains(type))
            queries.add("SELECT incident_id FROM investigation_job WHERE job_id=:id");
        if (type.isEmpty() || type.equals("PKG"))
            queries.add("SELECT j.incident_id FROM coding_task_package p JOIN investigation_job j ON j.job_id=p.coding_job WHERE p.package_id=:id");
        if (type.isEmpty()) {
            queries.add("SELECT j.incident_id FROM patch_validation v JOIN investigation_job j USING(job_id) WHERE v.run_id=:id");
            queries.add("SELECT j.incident_id FROM patch_validation_history v JOIN investigation_job j USING(job_id) WHERE v.run_id=:id");
        }
        if (type.isEmpty() || type.equals("RUN")) {
            queries.add("SELECT incident_id FROM incident_evidence WHERE run_id=:id");
            queries.add("SELECT incident_id FROM diagnosis_job WHERE anchor_run_id=:id");
            queries.add("SELECT incident_id FROM diagnosis_job WHERE baseline_ref->'run'->>'runId'=CAST(:id AS text)");
        }
        return jdbc.sql(String.join(" UNION ", queries) + " ORDER BY incident_id LIMIT 100")
                .param("id", id).query(UUID.class).list();
    }

    static String reference(String value) {
        String normalized = value == null ? "" : value.strip().toUpperCase(Locale.ROOT);
        if (parseUuid(normalized) == null && !normalized.matches("(?:INC|INV|COD|PKG|REP|VAL|RUN)[0-9]{9,19}"))
            throw invalid();
        return normalized;
    }

    private static UUID parseUuid(String value) {
        if (!value.matches("[a-fA-F0-9]{8}-(?:[a-fA-F0-9]{4}-){3}[a-fA-F0-9]{12}")) return null;
        return UUID.fromString(value);
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid identifier");
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Identifier unavailable");
    }
}
