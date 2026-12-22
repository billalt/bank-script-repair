package local.bankscriptrepair.incident;

import java.util.Set;
import javax.sql.DataSource;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import local.bankscriptrepair.observability.RepairTelemetry;

@RestController
class TelemetryMetrics {
    private final JdbcClient jdbc;
    private final DataSource datasource;
    private final IncidentConsumer consumer;
    private final long configuredCap;

    TelemetryMetrics(JdbcClient jdbc, DataSource datasource, org.springframework.beans.factory.ObjectProvider<IncidentConsumer> consumer,
                     @org.springframework.beans.factory.annotation.Value("${incident.ai.global-daily-micro:0}") long configuredCap) {
        this.jdbc = jdbc;
        this.datasource = datasource;
        this.consumer = consumer.getIfAvailable();
        this.configuredCap = configuredCap;
    }

    private record MetricValue(String label, String value) {}

    @Transactional(readOnly = true, timeout = 4)
    @GetMapping(value = "/internal/v1/telemetry/metrics", produces = "text/plain")
    public String metrics(HttpServletRequest request) {
        if (!RepairTelemetry.enabled() || !Set.of("127.0.0.1","::1","0:0:0:0:0:0:0:1").contains(request.getRemoteAddr()))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var result = new StringBuilder();
        collect(result, "repair_incidents", """
                SELECT i.operation,i.state,coalesce(d.failure_context->>'category','UNKNOWN'),count(*)
                FROM incident i LEFT JOIN LATERAL (SELECT failure_context FROM diagnosis_job
                    WHERE incident_id=i.incident_id ORDER BY generation DESC LIMIT 1) d ON true GROUP BY 1,2,3
                """, "operation","state","classification");
        collect(result, "repair_agent_jobs", """
                SELECT CASE WHEN parent_investigation IS NULL THEN 'investigation' ELSE 'coding' END,state,count(*)
                FROM investigation_job GROUP BY 1,2
                """, "agent","state");
        collect(result, "repair_model_dispatches_total", """
                SELECT CASE WHEN j.parent_investigation IS NULL THEN 'investigation' ELSE 'coding' END,
                    coalesce(t.outcome,'UNSETTLED'),count(*)
                FROM investigation_turn t JOIN investigation_job j USING(job_id) GROUP BY 1,2
                """, "agent","outcome");
        for (String direction : new String[]{"input","output"}) {
            collect(result, "repair_model_" + direction + "_tokens_total", """
                    SELECT CASE WHEN j.parent_investigation IS NULL THEN 'investigation' ELSE 'coding' END,
                        sum(%s_used)
                    FROM investigation_turn t JOIN investigation_job j USING(job_id) GROUP BY 1 HAVING count(%s_used)>0
                    """.formatted(direction,direction), "agent");
        }
        collect(result, "repair_validations_total", """
                SELECT profile,state,count(*) FROM (
                    SELECT profile,state FROM patch_validation UNION ALL SELECT profile,state FROM patch_validation_history
                ) v GROUP BY 1,2
                """, "profile","state");
        collect(result, "repair_reviews_total", "SELECT decision,count(*) FROM patch_review GROUP BY 1", "decision");
        collect(result, "repair_publications", """
                SELECT publication_state,count(*) FROM patch_review WHERE publication_state IS NOT NULL GROUP BY 1
                """, "state");
        collect(result, "repair_rag_retrieved_matches_total", """
                SELECT CASE WHEN j.parent_investigation IS NULL THEN 'investigation' ELSE 'coding' END,
                    sum(jsonb_array_length(k.matches))
                FROM investigation_knowledge_context k JOIN investigation_job j USING (job_id) GROUP BY 1
                """, "agent");
        collect(result, "repair_rag_prompt_matches_total", """
                SELECT CASE WHEN j.parent_investigation IS NULL THEN 'investigation' ELSE 'coding' END, d.value,count(*)
                FROM investigation_turn t JOIN investigation_job j USING (job_id)
                CROSS JOIN LATERAL jsonb_each_text(t.prompt_allocation->'decisions') d GROUP BY 1,2
                """, "agent","decision");
        long reserved = jdbc.sql(reserved()).query(Long.class).single();
        long cap = jdbc.sql("SELECT settings::bigint FROM ai_reservation_quota").query(Long.class).optional().orElse(configuredCap);
        sample(result, "repair_budget_reserved_microdollars", reserved);
        if (cap > 0) {
            sample(result, "repair_budget_available_microdollars", Math.max(0, cap - reserved));
            sample(result, "repair_budget_cap_microdollars", cap);
        }
        if (datasource instanceof HikariDataSource hikari && hikari.getHikariPoolMXBean() != null) {
            sample(result, "repair_db_connections_active", hikari.getHikariPoolMXBean().getActiveConnections());
            sample(result, "repair_db_connections_capacity", hikari.getMaximumPoolSize());
            sample(result, "repair_db_threads_waiting", hikari.getHikariPoolMXBean().getThreadsAwaitingConnection());
        }
        if (consumer != null && consumer.observedLag() >= 0) {
            sample(result, "repair_kafka_consumer_max_lag_records", consumer.observedLag());
        }
        return result.toString();
    }

    private static String reserved() {
        return """
                SELECT coalesce(sum(cost_micro),0) AS reserved FROM (
                    SELECT cost_micro FROM investigation_turn WHERE sent_at >= statement_timestamp()-interval '24 hours'
                    UNION ALL SELECT cost_micro FROM repair_send WHERE created_at >= statement_timestamp()-interval '24 hours'
                ) ledger
                """;
    }

    private void collect(StringBuilder result, String name, String sql, String... labels) {
        jdbc.sql(sql).query((row, n) -> {
            var tags = new MetricValue[labels.length];
            for (int i = 0; i < labels.length; i++) {
                String value = row.getString(i+1);
                tags[i] = new MetricValue(labels[i], boundedLabel(labels[i], value));
            }
            sample(result, name, row.getLong(labels.length+1), tags);
            return n;
        }).list();
    }

    private static String boundedLabel(String label, String value) {
        if (value == null) return "unknown";
        return switch (label) {
            case "operation" -> Set.of("LOGIN","GET_ACCOUNTS","GET_TRANSACTIONS","LOGOUT").contains(value) ? value : "other";
            case "classification" -> Set.of("UNKNOWN","LAYOUT_CANDIDATE","NETWORK","AUTHENTICATION","INFRASTRUCTURE").contains(value)
                    ? value : "other";
            default -> value.matches("[A-Za-z_]{1,40}") ? value : "other";
        };
    }

    private static void sample(StringBuilder result, String name, long value, MetricValue... tags) {
        result.append(name);
        if (tags.length > 0) {
            result.append('{');
            for (int i = 0; i < tags.length; i++) {
                if (i > 0) result.append(',');
                result.append(tags[i].label()).append("=\"").append(tags[i].value()).append('"');
            }
            result.append('}');
        }
        result.append(' ').append(value).append('\n');
    }
}
