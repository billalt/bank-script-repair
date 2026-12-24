package local.bankscriptrepair.incident;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

import tools.jackson.databind.JsonNode;
import local.bankscriptrepair.hintsdk.FailureContext;

import static local.bankscriptrepair.incident.InvestigationContract.*;

/** Read-only projections over the authoritative workflow tables. */
@Service
@ConditionalOnProperty(name = "incident.reporting.enabled", havingValue = "true")
class IncidentReporting {
    record Summary(UUID incident, String operationalId, String bank, String operation, String scriptVersion, String status,
                   OffsetDateTime detectedAt, String category, long failures) {}
    record Page(List<Summary> items, int limit, int offset, long total) {}

    private final JdbcClient jdbc;

    private final OperationalIds identifiers;

    IncidentReporting(JdbcClient jdbc, OperationalIds identifiers) {
        this.jdbc = jdbc;
        this.identifiers = identifiers;
    }

    UUID incidentUuid(String reference) {
        return identifiers.uuid(OperationalIds.Kind.INCIDENT, reference);
    }

    Page page(String bank, String status, OffsetDateTime from, OffsetDateTime to, int limit, int offset) {
        return page(bank, status, from, to, limit, offset, null);
    }

    Page page(String bank, String status, OffsetDateTime from, OffsetDateTime to, int limit, int offset, String query) {
        if (bank != null && !bank.matches("[a-z0-9][a-z0-9._-]{0,63}")) throw invalid();
        if (status != null && !List.of("OPEN", "NEEDS_REVIEW", "RESOLVED", "SUPERSEDED").contains(status)) throw invalid();
        if (from != null && to != null && !from.isBefore(to)) throw invalid();
        if (limit < 1 || limit > 100 || offset < 0 || offset > 100000) throw invalid();
        String when = "to_timestamp(i.first_second)+(i.first_nano/1000000000.0)*interval '1 second'";
        String where = "WHERE (CAST(:bank AS varchar) IS NULL OR i.bank_id=:bank) " +
                "AND (CAST(:status AS varchar) IS NULL OR i.state=:status) " +
                "AND (CAST(:fromTime AS timestamptz) IS NULL OR " + when + ">=:fromTime) " +
                "AND (CAST(:toTime AS timestamptz) IS NULL OR " + when + "<:toTime)";
        var params = new LinkedHashMap<String,Object>();
        params.put("bank",bank); params.put("status",status); params.put("fromTime",from); params.put("toTime",to);
        params.put("limit",limit); params.put("offset",offset);
        if (query != null && !query.isBlank()) {
            var matches = identifiers.associatedIncidents(query);
            if (matches.isEmpty()) return new Page(List.of(), limit, offset, 0);
            where += " AND i.incident_id IN (:matches)";
            params.put("matches", matches);
        }
        long total = jdbc.sql("SELECT count(*) FROM incident i " + where).params(params).query(Long.class).single();
        var items = jdbc.sql("""
                SELECT i.incident_id,i.bank_id,i.operation,i.script_version,i.state,i.first_second,i.first_nano,
                    d.failure_context->>'category',i.failure_count,i.operational_id
                FROM incident i LEFT JOIN LATERAL (SELECT failure_context FROM diagnosis_job
                    WHERE incident_id=i.incident_id ORDER BY generation DESC LIMIT 1) d ON true
                """ + where + " ORDER BY i.first_second DESC,i.first_nano DESC,i.incident_id LIMIT :limit OFFSET :offset")
                .params(params).query((r,n) -> new Summary(r.getObject(1,UUID.class),r.getString(10),r.getString(2),r.getString(3),
                        r.getString(4),r.getString(5),instant(r.getLong(6),r.getInt(7)),r.getString(8),r.getLong(9))).list();
        return new Page(items, limit, offset, total);
    }

    Map<String,Object> report(UUID id) {
        var incident = jdbc.sql("""
                SELECT i.incident_id,i.bank_id,i.operation,i.script_version,i.epoch,i.state,i.page_role,
                    i.failure_count,i.first_second,i.first_nano,a.artifact_revision,a.artifact_digest,i.operational_id
                FROM incident i JOIN script_activation a USING(bank_id,script_version,epoch)
                WHERE i.incident_id=:id
                """).param("id",id).query((r,n) -> {
            var m = obj("id",r.getObject(1,UUID.class),"bank",r.getString(2),"operation",r.getString(3),
                    "scriptVersion",r.getString(4),"activationEpoch",r.getLong(5),"status",r.getString(6),
                    "pageRole",r.getString(7),"failureCount",r.getLong(8),"detectedAt",instant(r.getLong(9),r.getInt(10)),
                    "sourceRevision",r.getString(11),"sourceDigest",r.getString(12),"incidentCreatedAt",null,
                    "operationalId",r.getString(13));
            return m;
        }).optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        var evidences = jdbc.sql("""
                SELECT run_id,observation_no,observed_second,observed_nano,content_sha256,byte_length,is_anchor,expires_at
                FROM incident_evidence WHERE incident_id=:id ORDER BY observed_second,observed_nano,run_id,observation_no
                """).param("id",id).query((r,n) -> obj("id",r.getObject(1,UUID.class)+":"+r.getInt(2),
                "runId",r.getObject(1,UUID.class),"observation",r.getInt(2),
                "observedAt",instant(r.getLong(3),r.getInt(4)),"sha256",r.getString(5),"bytes",r.getInt(6),
                "anchor",r.getBoolean(7),"expiresAt",r.getObject(8,OffsetDateTime.class))).list();
        incident.put("evidence", evidences);

        var investigations = jdbc.sql("""
                SELECT j.job_id,j.model,j.state,j.result::text,j.reason,j.created_at,j.parent_investigation,j.manual_parent,j.retry_of,
                    j.operational_id,p.package_id,p.operational_id,parent.operational_id,prior.operational_id
                FROM investigation_job j LEFT JOIN coding_task_package p ON p.coding_job=j.job_id
                LEFT JOIN investigation_job parent ON parent.job_id=j.parent_investigation
                LEFT JOIN investigation_job prior ON prior.job_id=j.retry_of
                WHERE j.incident_id=:id ORDER BY j.created_at,j.job_id
                """).param("id",id).query((r,n) -> {
            var row = obj("job",r.getObject(1,UUID.class),"model",r.getString(2),"state",r.getString(3),
                    "reason",r.getString(5),"createdAt",r.getObject(6,OffsetDateTime.class),
                    "parentInvestigation",r.getObject(7,UUID.class),"supersedesCandidate",r.getObject(8,UUID.class),
                    "retryOf",r.getObject(9,UUID.class),"operationalId",r.getString(10),"package",r.getObject(11,UUID.class),
                    "packageOperationalId",r.getString(12),"parentOperationalId",r.getString(13),"retryOfOperationalId",r.getString(14));
            if (r.getString(4) != null && r.getObject(7) == null) row.put("findings", findings(json(r.getString(4))));
            return row;
        }).list();
        var diagnosisJobs=jdbc.sql("""
                SELECT job_id,generation,state,created_at,available_at,completed_at,failure_context::text,result::text,
                    failure_ref::text,preparation_status,preparation_status IS DISTINCT FROM 'READY' OR COALESCE(
                        diagnosis_input->'failure'=failure_ref AND diagnosis_input->'baseline'=baseline_ref
                        AND diagnosis_input->'failureContext'=failure_context, false)
                FROM diagnosis_job WHERE incident_id=:id ORDER BY generation,created_at,job_id
                """).param("id",id).query((r,n)->{
                var reference=r.getString(9)==null?null:json(r.getString(9));
                return obj("job",r.getObject(1,UUID.class),"generation",r.getInt(2),
                "status",r.getString(3),"createdAt",r.getObject(4,OffsetDateTime.class),
                "availableAt",r.getObject(5,OffsetDateTime.class),"completedAt",r.getObject(6,OffsetDateTime.class),
                "failureContext",r.getString(7)==null?null:safeJson(r.getString(7)),
                "result",r.getString(8)==null?null:safeJson(r.getString(8)),
                "preparation",r.getString(10),"inputConsistent",r.getBoolean(11),
                "failureReference",reference==null?null:obj("run",reference.path("run").path("runId").asText(null),
                        "observation",reference.path("observationNo").asInt(),"observedAt",instant(reference.path("observedSecond").asLong(),
                        reference.path("observedNano").asInt()),"operation",reference.path("operation").asText(null),
                        "pageRole",reference.path("pageRole").asText(null),"outcome",reference.path("outcome").asText(null),
                        "structuralSha256",reference.path("structuralSha256").asText(null),
                        "contentSha256",reference.path("contentSha256").asText(null)),
                "endToEndMillis",duration(r.getObject(4,OffsetDateTime.class),r.getObject(6,OffsetDateTime.class)),
                "processingMillis",null);
                }).list();
        var turns = jdbc.sql("""
                SELECT dispatch.job_id,dispatch.model,dispatch.parent_investigation,dispatch.ticket,dispatch.step,
                    dispatch.sent_at,dispatch.settled_at,dispatch.outcome,dispatch.input_used,dispatch.output_used,
                    dispatch.cost_micro,dispatch.diagnostic,dispatch.provider_status,dispatch.tool,dispatch.receipt_status,
                    (extract(epoch from (dispatch.settled_at-dispatch.sent_at))*1000)::bigint
                FROM (
                    SELECT t.job_id,j.model,j.parent_investigation,t.ticket,t.step,t.sent_at,t.settled_at,t.outcome,
                        t.input_used,t.output_used,t.cost_micro,t.diagnostic,t.provider_status,t.action->>'tool' AS tool,
                        t.receipt->>'status' AS receipt_status
                    FROM investigation_turn t JOIN investigation_job j USING(job_id) WHERE j.incident_id=:id
                    UNION ALL
                    SELECT s.job_id,j.model,j.parent_investigation,s.ticket,NULL::integer,s.created_at,s.settled_at,
                        s.outcome,s.input_used,s.output_used,s.cost_micro,s.diagnostic,s.provider_status,NULL::text,NULL::text
                    FROM repair_send s JOIN investigation_job j USING(job_id)
                    WHERE j.incident_id=:id AND s.diagnostic IS NOT NULL
                ) dispatch ORDER BY dispatch.sent_at,dispatch.ticket
                """).param("id",id).query((r,n) -> obj("job",r.getObject(1,UUID.class),"model",r.getString(2),
                "phase",r.getObject(3)==null?"INVESTIGATION":"CODING","dispatch",r.getObject(4,UUID.class),
                "step",r.getInt(5),"sentAt",r.getObject(6,OffsetDateTime.class),"settledAt",r.getObject(7,OffsetDateTime.class),
                "outcome",r.getString(8),"inputTokens",nullableInt(r,9),"outputTokens",nullableInt(r,10),
                "reservedMicrodollars",r.getLong(11),"diagnostic",r.getString(12),"providerStatus",nullableInt(r,13),
                "tool",r.getString(14),"toolReceiptStatus",r.getString(15),"roundTripMillis",r.getObject(16,Long.class),
                "providerClassification",FailureTriage.provider(r.getString(12),nullableInt(r,13)))).list();
        var latest = diagnosisJobs.isEmpty() ? Map.<String,Object>of() : diagnosisJobs.getLast();
        var failureContext = (JsonNode) latest.get("failureContext");
        incident.put("failureCategory",failureContext==null?null:safeValue(failureContext.path("category").asText(null)));
        incident.put("failureReason",failureContext==null?null:safeValue(failureContext.path("reason").asText(null)));
        incident.put("failureStep",failureContext==null?null:safeValue(failureContext.path("step").asText(null)));
        var failureReference=diagnosisJobs.stream().filter(x->x.get("failureReference")!=null)
                .map(x->map(x.get("failureReference"))).reduce((a,b)->b).orElse(null);
        incident.put("failureObservation",failureReference);
        incident.put("failureOperation",failureReference==null?null:failureReference.get("operation"));
        incident.put("failurePageRole",failureReference==null?null:failureReference.get("pageRole"));
        incident.put("failureOutcome",failureReference==null?null:failureReference.get("outcome"));
        var finding = latest.get("result") instanceof JsonNode result ? result.path("finding").asText(null) : null;
        var context = failureContext == null ? null : FailureEvent.JSON.treeToValue(failureContext, FailureContext.class);
        if (Boolean.FALSE.equals(latest.get("inputConsistent"))) {
            context = null;
            finding = "EVIDENCE_CORRUPT";
        }
        var triage = FailureTriage.assess(context, (String) latest.get("status"), finding, (String) latest.get("preparation"));
        var investigation = investigations.stream().filter(x -> x.get("parentInvestigation")==null).reduce((a,b)->b).orElse(Map.of());
        if (!investigations.isEmpty()) {
            var attempt = investigations.getLast();
            triage = triage.workflow((String) attempt.get("state"), (String) attempt.get("reason"));
        }
        var diagnosis = obj("status", investigation.get("state"),
                "failureCategory",incident.get("failureCategory"),"triage",triage,"jobs",diagnosisJobs,
                "investigations",investigations,"modelTurns",turns,"toolCounts",toolCounts(turns));
        var knowledge = knowledge(id);
        var candidates = candidates(id);
        var validations = validations(id);
        var reviews = reviews(id);
        var usage = usage(id);
        var jobIds = identifiers.displays(OperationalIds.Kind.JOB, keys(investigations, "job"));
        var candidateKeys = new ArrayList<>(keys(candidates, "job"));
        candidateKeys.addAll(keys(listOfMaps(knowledge.get("matches")), "candidate"));
        var candidateIds = identifiers.displays(OperationalIds.Kind.CANDIDATE, candidateKeys.stream().distinct().toList());
        var executionKeys = new ArrayList<>(keys(evidences, "runId"));
        if (failureReference != null) executionKeys.addAll(keys(List.of(failureReference), "run"));
        var executionIds = identifiers.executionDisplays(executionKeys.stream().distinct().toList());
        addIds(evidences, "runId", "runOperationalId", executionIds);
        if (failureReference != null) addIds(List.of(failureReference), "run", "runOperationalId", executionIds);
        addIds(turns, "job", "jobOperationalId", jobIds);
        addIds(candidates, "job", "operationalId", candidateIds);
        addIds(candidates, "investigation", "investigationOperationalId", jobIds);
        addIds(candidates, "supersedesCandidate", "supersedesOperationalId", candidateIds);
        addIds(validations, "candidate", "candidateOperationalId", candidateIds);
        addIds(reviews, "candidate", "candidateOperationalId", candidateIds);
        for (String section : List.of("matches", "retrievals", "prompts"))
            addIds(listOfMaps(knowledge.get(section)), "job", "jobOperationalId", jobIds);
        addIds(listOfMaps(knowledge.get("matches")), "candidate", "candidateOperationalId", candidateIds);
        var timeline = timeline(incident,evidences,diagnosisJobs,investigations,turns,candidates,validations,reviews);
        var report=obj("incident",incident,"diagnosis",diagnosis,"historicalKnowledge",knowledge,
                "candidates",candidates,"validations",validations,"reviews",reviews,
                "timeline",timeline,"aiUsage",usage);
        return report;
    }

    Map<String,Object> timeline(UUID id) { return map(report(id).get("timeline")); }

    Map<String,Object> usage(String bank, OffsetDateTime from, OffsetDateTime to) {
        String where = "WHERE (CAST(:bank AS varchar) IS NULL OR i.bank_id=:bank) " +
                "AND (CAST(:fromTime AS timestamptz) IS NULL OR t.sent_at>=:fromTime) " +
                "AND (CAST(:toTime AS timestamptz) IS NULL OR t.sent_at<:toTime)";
        var params = new LinkedHashMap<String,Object>();
        params.put("bank",bank); params.put("fromTime",from); params.put("toTime",to);
        var rows = jdbc.sql("""
                SELECT j.model,CASE WHEN j.parent_investigation IS NULL THEN 'INVESTIGATION' ELSE 'CODING' END,
                    count(*),sum(t.cost_micro),sum(t.input_used),sum(t.output_used),
                    count(*) FILTER(WHERE t.input_used IS NULL),count(*) FILTER(WHERE t.output_used IS NULL),
                    count(*) FILTER(WHERE t.settled_at IS NULL),count(*) FILTER(WHERE t.settled_at IS NOT NULL)
                FROM investigation_turn t JOIN investigation_job j USING(job_id)
                JOIN incident i USING(incident_id)
                """+where+" GROUP BY j.model,2 ORDER BY j.model,2")
                .params(params).query((r,n) -> obj("model",r.getString(1),"phase",r.getString(2),
                        "dispatches",r.getLong(3),"reservedMicrodollars",r.getLong(4),
                        "inputTokensReported",r.getObject(5,Long.class),"outputTokensReported",r.getObject(6,Long.class),
                        "dispatchesWithUnknownInput",r.getLong(7),"dispatchesWithUnknownOutput",r.getLong(8),
                        "unsettledDispatches",r.getLong(9),"settledDispatches",r.getLong(10))).list();
        return usageMap(rows);
    }

    String markdown(UUID id) {
        var r = report(id);
        var i = map(r.get("incident")); var d = map(r.get("diagnosis"));
        var out = new StringBuilder("# Incident report\n\n")
                .append("- Incident: `").append(i.get("operationalId")).append("` (`").append(i.get("id")).append("`)\n- Bank: `").append(i.get("bank"))
                .append("`\n- Operation: `").append(i.get("operation")).append("`\n- Status: `")
                .append(i.get("status")).append("`\n- Detected: ").append(i.get("detectedAt"))
                .append("\n- Source revision: `").append(i.get("sourceRevision")).append("`\n\n## Investigation\n\n");
        out.append("Category: ").append(md(d.get("failureCategory"))).append("\n\n");
        if (d.get("triage") instanceof FailureTriage triage)
            out.append("Repair eligibility: ").append(triage.repairEligible() ? "Eligible" : "Blocked")
                    .append(" · ").append(triage.reason()).append(". ").append(triage.action()).append(".\n\n");
        out.append("## Runtime evidence\n\n");
        out.append("Failure operation: ").append(md(i.get("failureOperation"))).append("; page: ")
                .append(md(i.get("failurePageRole"))).append("; outcome: ").append(md(i.get("failureOutcome")))
                .append("; classified reason: ").append(md(i.get("failureReason"))).append("\n\n");
        for (Object evidence : list(i.get("evidence"))) {
            var e=map(evidence); out.append("- `").append(md(e.get("id"))).append("` observed ")
                    .append(md(e.get("observedAt"))).append("; SHA-256 `").append(md(e.get("sha256")))
                    .append("`; anchor: ").append(md(e.get("anchor"))).append("\n");
        }
        out.append("\n## Findings\n\n");
        for (Object job : list(d.get("investigations"))) {
            var row=map(job); out.append("- ").append(md(row.get("state"))).append(" job `").append(md(row.get("job")))
                    .append("` model `").append(md(row.get("model"))).append("`\n");
            if (row.get("reason")!=null) out.append("  - Reason: ").append(md(row.get("reason"))).append("\n");
            if (row.containsKey("findings")) {
                var f=map(row.get("findings"));
                for(Object fact:list(f.get("facts"))) { var x=map(fact); out.append("  - Verified finding: ").append(md(x.get("statement")))
                        .append(" (evidence: ").append(md(x.get("evidence"))).append(")\n"); }
                for(Object hypothesis:list(f.get("hypotheses"))) { var x=map(hypothesis); out.append("  - Hypothesis: ").append(md(x.get("cause")))
                        .append("; impact: ").append(md(x.get("impact"))).append("; supporting evidence: ").append(md(x.get("evidence")))
                        .append("; counter-evidence: ").append(md(x.get("counterEvidence"))).append("\n"); }
                out.append("  - Unresolved: ").append(md(f.get("unresolved"))).append("\n");
            }
        }
        var k=map(r.get("historicalKnowledge")); out.append("\n## Historical repair knowledge\n\nRetrieval: ")
                .append(md(k.get("status"))).append(". Historical matches are advisory and do not establish this incident's cause.\n");
        for(Object match:list(k.get("matches"))) { var x=map(match); out.append("- Candidate `").append(md(x.get("candidate")))
                .append("`, similarity ").append(md(x.get("similarity"))).append(", eligible: ").append(md(x.get("eligible")))
                .append(", embedding `").append(md(x.get("model"))).append("@").append(md(x.get("revision")))
                .append("`; ").append(md(x.get("summary"))).append("\n"); }
        out.append("\n## Candidates\n\n");
        for (Object candidate : list(r.get("candidates"))) {
            var c=map(candidate); out.append("- `").append(md(c.getOrDefault("operationalId", c.get("job")))).append("`: ").append(md(c.get("summary")))
                    .append("; changed files: ").append(md(c.get("changedFiles"))).append("; source: `").append(md(c.get("sourceRevision")))
                    .append("`; candidate digest: `").append(md(c.get("candidateDigest"))).append("`; patch: ")
                    .append(md(c.get("patchReference"))).append("; supersedes: ").append(md(c.get("supersedesCandidate"))).append("\n");
        }
        out.append("\n## Validation runs\n\n");
        for(Object validation:list(r.get("validations"))) { var v=map(validation); out.append("- `").append(md(v.getOrDefault("operationalId", v.get("run")))).append("` ")
                .append(md(v.get("status"))).append(" (attempt ").append(md(v.get("attempt"))).append(", ").append(md(v.get("recordType")))
                .append("): report ").append(md(v.get("report"))).append("\n"); }
        out.append("\n## Human review and publication\n\n");
        for(Object review:list(r.get("reviews"))) { var v=map(review); out.append("- Candidate `").append(md(v.get("candidate"))).append("`: ")
                .append(md(v.get("decision"))).append(" by ").append(md(v.get("reviewer"))).append(" at ").append(md(v.get("decidedAt")))
                .append("; publication ").append(md(v.get("publicationStatus"))).append(" (").append(md(v.get("publicationProvenance")))
                .append("); branch `").append(md(v.get("branch"))).append("`, commit `").append(md(v.get("commit")))
                .append("`, PR ").append(md(v.get("pullRequest"))).append("; failure: ").append(md(v.get("failureReason"))).append("\n"); }
        out.append("\nPublication is not deployment or confirmation that the incident is resolved.\n");
        out.append("\n## Timeline\n\n| Time (UTC) | Event | Stage |\n|---|---|---|\n");
        for (Object event : list(map(r.get("timeline")).get("events"))) {
            var e=map(event); out.append("| ").append(e.get("at")).append(" | ").append(e.get("event"))
                    .append(" | ").append(e.get("stage")).append(" |\n");
        }
        var u=map(r.get("aiUsage")); out.append("\n## AI usage and cost\n\n- Model dispatches: ").append(u.get("dispatches"))
                .append("\n- Input tokens: ").append(u.get("inputTokens"))
                .append("\n- Output tokens: ").append(u.get("outputTokens"))
                .append("\n- Reserved budget: $").append(u.get("reservedBudgetUsd"))
                .append("\n- Actual API charges: unavailable\n- Provider provenance: ").append(u.get("providerProvenance"))
                .append("\n\nReserved budget is not actual provider cost.\n");
        return out.toString();
    }

    private static List<Map<String,Object>> listOfMaps(Object value) {
        return list(value).stream().map(IncidentReporting::map).toList();
    }

    private static UUID key(Object value) {
        if (value instanceof UUID uuid) return uuid;
        if (value instanceof String text) return UUID.fromString(text);
        return null;
    }

    private static List<UUID> keys(List<Map<String,Object>> rows, String field) {
        return rows.stream().map(row -> key(row.get(field))).filter(java.util.Objects::nonNull).distinct().toList();
    }

    private static void addIds(List<Map<String,Object>> rows, String key, String label, Map<UUID,String> values) {
        for (var row : rows) {
            UUID id = key(row.get(key));
            if (id != null && values.containsKey(id)) row.put(label, values.get(id));
        }
    }

    private List<Map<String,Object>> candidates(UUID id) {
        return jdbc.sql("""
                SELECT j.job_id,j.parent_investigation,j.manual_parent,j.created_at,c.candidate::text,
                    v.run_id,v.state,v.candidate_hash,vid.operational_id
                FROM java_repair_candidate c JOIN investigation_job j USING(job_id)
                LEFT JOIN patch_validation v USING(job_id)
                LEFT JOIN validation_operational_id vid ON (vid.job_id,vid.run_id)=(v.job_id,v.run_id)
                WHERE j.incident_id=:id ORDER BY j.created_at,j.job_id
                """).param("id",id).query((r,n) -> {
            JsonNode c=json(r.getString(5));
            return obj("job",r.getObject(1,UUID.class),"investigation",r.getObject(2,UUID.class),
                    "supersedesCandidate",r.getObject(3,UUID.class),"createdAt",r.getObject(4,OffsetDateTime.class),
                    "candidateCreatedAt",null,"jobCreatedAt",r.getObject(4,OffsetDateTime.class),
                    "summary",safeValue(c.path("summary").asText(null)),"changedFiles",filePaths(c.path("files")),
                    "sourceRevision",safeValue(c.path("source").path("commit").asText(null)),
                    "candidateDigest",r.getString(8),"patchDigest",safeValue(c.path("diffSha256").asText(null)),
                    "patchReference","/internal/v1/review/"+r.getObject(1,UUID.class)+"/patch",
                    "validationRun",r.getObject(6,UUID.class),"validationStatus",r.getString(7),"validationOperationalId",r.getString(9));
        }).list();
    }

    private List<Map<String,Object>> validations(UUID id) {
        var rows=jdbc.sql("""
                WITH runs AS (
                    SELECT job_id,run_id,previous_run_id,profile,state,attempt,report::text,progress::text,
                        created_at AS stamp,'CURRENT' AS record_type FROM patch_validation
                    UNION ALL
                    SELECT job_id,run_id,previous_run_id,profile,state,attempt,report::text,'[]',
                        archived_at,'PREVIOUS' FROM patch_validation_history
                )
                SELECT v.*,vid.operational_id,prior.operational_id
                FROM runs v JOIN investigation_job j USING(job_id)
                JOIN validation_operational_id vid ON (vid.job_id,vid.run_id)=(v.job_id,v.run_id)
                LEFT JOIN validation_operational_id prior ON (prior.job_id,prior.run_id)=(v.job_id,v.previous_run_id)
                WHERE j.incident_id=:id ORDER BY v.stamp,v.run_id,v.job_id
                """).param("id",id).query((r,n)->obj("candidate",r.getObject(1,UUID.class),"run",r.getObject(2,UUID.class),
                "previousRun",r.getObject(3,UUID.class),"profile",r.getString(4),"status",r.getString(5),
                "attempt",r.getInt(6),"report",safeJson(r.getString(7)),"progress",safeJson(r.getString(8)),
                "queueOrArchiveTimestamp",r.getObject(9,OffsetDateTime.class),"recordType",r.getString(10),
                "completionTimestamp",null,"operationalId",r.getString(11),"previousRunOperationalId",r.getString(12))).list();
        return rows;
    }

    private List<Map<String,Object>> reviews(UUID id) {
        return jdbc.sql("""
                SELECT r.job_id,r.decision,r.reviewer,r.comment,r.decided_at,r.candidate_hash,r.diff_sha,
                    r.source_commit,r.activation_epoch,r.run_id,r.validation_report::text,r.publication_state,
                    r.branch,r.commit_sha,r.pr_url,r.error,r.publication_mode,r.publication_repository
                FROM patch_review r JOIN investigation_job j USING(job_id) WHERE j.incident_id=:id ORDER BY r.decided_at,r.job_id
                """).param("id",id).query((r,n)->obj("candidate",r.getObject(1,UUID.class),"decision",r.getString(2),
                "reviewer",r.getString(3),"comment",safeValue(r.getString(4)),"decidedAt",r.getObject(5,OffsetDateTime.class),
                "bindings",obj("candidateDigest",r.getString(6),"patchDigest",r.getString(7),"sourceRevision",r.getString(8),
                        "activationEpoch",r.getLong(9),"validationRun",r.getObject(10,UUID.class)),
                "validationReport",safeJson(r.getString(11)),"publicationStatus",r.getString(12),"branch",r.getString(13),
                "commit",r.getString(14),"pullRequest",pullRequest(r.getString(15)),"failureReason",r.getString(16),
                "publicationTimestamp",null,"publicationProvenance",provenance(r.getString(15)),
                "publicationMode",r.getString(17),"publicationRepository",r.getString(18))).list();
    }

    private Map<String,Object> knowledge(UUID id) {
        var matches=jdbc.sql("""
                SELECT x.job_id,x.model,x.revision,(m->>'id')::uuid,(m->>'score')::double precision,
                    k.document::text,e.job_id IS NOT NULL,m->>'run',m->>'hash',
                    r.reviewer,r.decided_at,r.diff_sha,r.source_commit,r.activation_epoch,r.validation_report::text,
                    r.publication_mode,r.publication_repository,r.publication_state,r.commit_sha,r.pr_url,r.branch
                FROM investigation_knowledge_context x CROSS JOIN LATERAL jsonb_array_elements(x.matches) m
                LEFT JOIN repair_knowledge k ON k.candidate_id=(m->>'id')::uuid AND k.model=x.model AND k.revision=x.revision
                    AND k.approved_run=(m->>'run')::uuid AND k.candidate_hash=m->>'hash'
                JOIN investigation_job j ON j.job_id=x.job_id
                LEFT JOIN eligible_repair_knowledge e ON e.job_id=k.candidate_id AND e.run_id=k.approved_run
                    AND e.candidate_hash=k.candidate_hash
                LEFT JOIN patch_review r ON r.job_id=k.candidate_id AND r.run_id=k.approved_run AND r.candidate_hash=k.candidate_hash
                WHERE j.incident_id=:id ORDER BY x.job_id,(m->>'score')::double precision DESC,(m->>'id')::uuid
                """).param("id",id).query((r,n)->{
            JsonNode doc=json(java.util.Objects.requireNonNullElse(r.getString(6), "{}"));
            return obj("validationRun",r.getString(8),"candidateDigest",r.getString(9),
                    "job",r.getObject(1,UUID.class),"model",r.getString(2),"revision",r.getString(3),
                    "candidate",r.getObject(4,UUID.class),"similarity",r.getDouble(5),"eligible",r.getBoolean(7),
                    "bank",doc.path("bank").asText(null),"operation",doc.path("operation").asText(null),
                    "category",doc.path("category").asText(null),"summary",safeValue(doc.path("repair").asText(null)),
                    "provenance",r.getString(10)==null?null:obj("reviewer",r.getString(10),
                            "approvedAt",r.getObject(11,OffsetDateTime.class),"patchDigest",r.getString(12),
                            "sourceRevision",r.getString(13),"activationEpoch",r.getLong(14),"validation",safeJson(r.getString(15)),
                            "publicationMode",r.getString(16),"publicationRepository",r.getString(17),"publicationState",r.getString(18),
                            "commit",r.getString(19),"pullRequest",pullRequest(r.getString(20)),"branch",r.getString(21)));
        }).list();
        var retrievals=jdbc.sql("""
                SELECT x.job_id,x.model,x.revision,jsonb_array_length(x.matches)
                FROM investigation_knowledge_context x JOIN investigation_job j USING(job_id)
                WHERE j.incident_id=:id ORDER BY j.created_at,x.job_id
                """).param("id",id).query((r,n)->obj("job",r.getObject(1,UUID.class),"model",r.getString(2),
                "revision",r.getString(3),"matchCount",r.getInt(4))).list();
        var prompts=jdbc.sql("""
                SELECT t.job_id,t.step,j.parent_investigation IS NOT NULL,t.prompt_allocation::text,t.outcome
                FROM investigation_turn t JOIN investigation_job j USING(job_id)
                WHERE j.incident_id=:id ORDER BY j.created_at,t.job_id,t.step
                """).param("id",id).query((r,n)->obj("job",r.getObject(1,UUID.class),"step",r.getInt(2),
                "agent",r.getBoolean(3)?"CODING":"INVESTIGATION","allocation",r.getString(4)==null?null:json(r.getString(4)),
                "outcome",r.getString(5))).list();
        return obj("status",!matches.isEmpty()?"RETRIEVED":retrievals.isEmpty()?"NOT_RECORDED":"NO_MATCH",
                "retrievalAvailable",!retrievals.isEmpty(),"matches",matches,"retrievals",retrievals,"prompts",prompts);
    }

    private Map<String,Object> usage(UUID incident) {
        var rows=jdbc.sql("""
                SELECT j.model,CASE WHEN j.parent_investigation IS NULL THEN 'INVESTIGATION' ELSE 'CODING' END,
                    count(*),sum(t.cost_micro),sum(t.input_used),sum(t.output_used),
                    count(*) FILTER(WHERE t.input_used IS NULL),count(*) FILTER(WHERE t.output_used IS NULL),
                    count(*) FILTER(WHERE t.settled_at IS NULL),count(*) FILTER(WHERE t.settled_at IS NOT NULL)
                FROM investigation_job j JOIN investigation_turn t USING(job_id)
                WHERE j.incident_id=:id GROUP BY j.model,2 ORDER BY 2,j.model
                """).param("id",incident).query((r,n)->obj("model",r.getString(1),"phase",r.getString(2),
                "dispatches",r.getLong(3),"reservedMicrodollars",r.getLong(4),"inputTokensReported",r.getObject(5,Long.class),
                "outputTokensReported",r.getObject(6,Long.class),"dispatchesWithUnknownInput",r.getLong(7),
                "dispatchesWithUnknownOutput",r.getLong(8),"unsettledDispatches",r.getLong(9),"settledDispatches",r.getLong(10))).list();
        return usageMap(rows);
    }

    private static Map<String,Object> usageMap(List<Map<String,Object>> rows) {
        long calls=0,reserved=0,input=0,output=0,unknownInput=0,unknownOutput=0,unsettled=0;
        boolean inputComplete=true,outputComplete=true;
        for(var row:rows) {
            calls+=num(row.get("dispatches")); reserved+=num(row.get("reservedMicrodollars"));
            unknownInput+=num(row.get("dispatchesWithUnknownInput")); unknownOutput+=num(row.get("dispatchesWithUnknownOutput"));
            unsettled+=num(row.get("unsettledDispatches"));
            if(row.get("inputTokensReported")==null) inputComplete=false; else input+=num(row.get("inputTokensReported"));
            if(row.get("outputTokensReported")==null) outputComplete=false; else output+=num(row.get("outputTokensReported"));
        }
        return obj("providerProvenance","NOT_RECORDED","dispatches",calls,
                "inputTokens",inputComplete?input:null,"inputTokensReported",input,"unknownInputDispatches",unknownInput,
                "outputTokens",outputComplete?output:null,"outputTokensReported",output,"unknownOutputDispatches",unknownOutput,
                "unsettledDispatches",unsettled,"reservedMicrodollars",reserved,
                "reservedBudgetUsd",BigDecimal.valueOf(reserved,6).toPlainString(),
                "estimatedInferenceCostUsd",null,"actualApiChargesUsd",null,
                "costLimitation","Reservations are budget accounting, not provider charges; provider provenance and pricing are not stored.",
                "byModelAndPhase",rows);
    }

    private static Map<String,Object> timeline(Map<String,Object> incident,List<Map<String,Object>> evidence,
            List<Map<String,Object>> diagnosisJobs,
            List<Map<String,Object>> jobs,List<Map<String,Object>> turns,List<Map<String,Object>> candidates,
            List<Map<String,Object>> validations,List<Map<String,Object>> reviews) {
        var events=new ArrayList<Map<String,Object>>();
        add(events,"FAILURE_DETECTED","incident",incident.get("detectedAt"),incident.get("id"),incident.get("operationalId"));
        add(events,"INCIDENT_CREATED","incident",null,incident.get("id"),incident.get("operationalId"));
        for(var e:evidence) add(events,"EVIDENCE_RECORDED","evidence",e.get("observedAt"),e.get("id"),e.get("runOperationalId"));
        for(var d:diagnosisJobs) {
            add(events,"DIAGNOSIS_QUEUED","diagnosis",d.get("createdAt"),d.get("job"));
            add(events,"DIAGNOSIS_COMPLETED","diagnosis",d.get("completedAt"),d.get("job"));
        }
        for(var j:jobs) add(events,"JOB_QUEUED",j.get("parentInvestigation")==null?"investigation":"repair",
                j.get("createdAt"),j.get("job"),j.get("operationalId"));
        for(var t:turns) {
            add(events,"MODEL_DISPATCH","model",t.get("sentAt"),t.get("dispatch"));
            add(events,"MODEL_SETTLED","model",t.get("settledAt"),t.get("dispatch"));
        }
        for(var c:candidates) add(events,"CANDIDATE_GENERATED","repair",c.get("candidateCreatedAt"),c.get("job"),c.get("operationalId"));
        for(var v:validations) add(events,v.get("recordType").equals("CURRENT")?"VALIDATION_QUEUED":"VALIDATION_ARCHIVED",
                "validation",v.get("queueOrArchiveTimestamp"),v.get("run"),v.get("operationalId"));
        for(var r:reviews) {
            add(events,"HUMAN_"+r.get("decision"),"review",r.get("decidedAt"),r.get("candidate"),r.get("candidateOperationalId"));
            if ("PUBLISHED".equals(r.get("publicationStatus"))) add(events,"GIT_PUBLISHED","publication",null,r.get("candidate"),r.get("candidateOperationalId"));
        }
        events.sort(Comparator.comparing((Map<String,Object> e)->(String)e.get("at"),
                Comparator.nullsLast(Comparator.naturalOrder())).thenComparing(e->(String)e.get("event")));
        String first=events.stream().map(e->(String)e.get("at")).filter(java.util.Objects::nonNull).findFirst().orElse(null);
        String last=events.stream().map(e->(String)e.get("at")).filter(java.util.Objects::nonNull).reduce((a,b)->b).orElse(null);
        Long elapsed=first==null||last==null?null:Math.max(0,Instant.parse(last).toEpochMilli()-Instant.parse(first).toEpochMilli());
        long modelMillis=turns.stream().map(t->t.get("roundTripMillis")).filter(Number.class::isInstance).map(Number.class::cast)
                .mapToLong(Number::longValue).sum();
        long modelKnown=turns.stream().filter(t->t.get("roundTripMillis")!=null).count();
        return obj("events",events,"incidentToLastRecordedEventMillis",elapsed,
                "modelRoundTripMillisReported",modelMillis,"modelDispatchesWithLatency",modelKnown,
                "modelDispatchesWithoutLatency",turns.size()-modelKnown,
                "queueWaitingMillis",null,"processingMillis",null,"humanApprovalWaitingMillis",null,
                "unavailableDurations",List.of("Incident creation time, investigation/repair completion, validation completion, and publication time are not persisted."));
    }

    private static Map<String,Long> toolCounts(List<Map<String,Object>> turns) {
        var counts=new java.util.TreeMap<String,Long>();
        for(var turn:turns) if(turn.get("tool") instanceof String tool) counts.merge(tool,1L,Long::sum);
        return counts;
    }
    private static Long duration(OffsetDateTime start,OffsetDateTime end) {
        return start==null||end==null?null:Math.max(0,java.time.Duration.between(start,end).toMillis());
    }

    private static Map<String,Object> findings(JsonNode value) {
        var facts=new ArrayList<Map<String,Object>>();
        for(var f:value.path("facts")) facts.add(obj("statement",safeValue(f.path("statement").asText(null)),"evidence",texts(f.path("evidence"))));
        var hypotheses=new ArrayList<Map<String,Object>>();
        for(var h:value.path("hypotheses")) hypotheses.add(obj("cause",safeValue(h.path("cause").asText(null)),
                "impact",safeValue(h.path("impact").asText(null)),"evidence",texts(h.path("evidence")),
                "counterEvidence",texts(h.path("counterEvidence")),"source",sources(h.path("source"))));
        var plan=new ArrayList<Map<String,Object>>();
        for(var p:value.path("plan")) plan.add(obj("change",safeValue(p.path("change").asText(null)),
                "test",safeValue(p.path("test").asText(null)),"source",sources(p.path("source"))));
        return obj("disposition",value.path("disposition").asText(null),"facts",facts,"hypotheses",hypotheses,
                "unresolved",texts(value.path("unresolved")),"repairPlan",plan,
                "rootCause",null,"rootCauseNote","Findings are reported as supported facts and hypotheses; no separate verified root-cause field is persisted.");
    }

    private static List<String> texts(JsonNode rows) {
        var result=new ArrayList<String>(); if(rows.isArray()) for(var row:rows) { var text=safeValue(row.asText(null)); if(text!=null) result.add(text); }
        return result;
    }
    private static List<Map<String,Object>> sources(JsonNode rows) {
        var result=new ArrayList<Map<String,Object>>(); if(rows.isArray()) for(var row:rows)
            result.add(obj("evidence",row.path("evidence").asText(null),"file",row.path("file").asText(null),
                    "firstLine",row.path("first").asInt(),"lastLine",row.path("last").asInt()));
        return result;
    }
    private static List<String> filePaths(JsonNode files) {
        var result=new ArrayList<String>(); if(files.isArray()) for(var file:files) {
            String path=file.path("path").asText(); if(path.matches("bank-scripts/mock-bank-v1/src/(?:main|test)/java/[A-Za-z0-9_./-]{1,240}\\.java")) result.add(path);
        } return result;
    }
    private static Object safeJson(String raw) { return raw==null?null:FailureEvent.JSON.readTree(raw); }
    private static JsonNode json(String raw) { return FailureEvent.JSON.readTree(raw); }
    private static String safeValue(String value) { return value==null||value.length()>1000?null:RepairKnowledge.safe(value); }
    private static String md(Object value) {
        if(value==null)return "unavailable";
        String s=value instanceof String ? (String)value : FailureEvent.JSON.writeValueAsString(value);
        return s.replace("|","\\|").replace("`","'").replace("\r"," ").replace("\n"," ");
    }
    private static OffsetDateTime instant(long seconds,int nanos) { return OffsetDateTime.ofInstant(Instant.ofEpochSecond(seconds,nanos),java.time.ZoneOffset.UTC); }
    private static Integer nullableInt(java.sql.ResultSet r,int column) throws java.sql.SQLException { int n=r.getInt(column); return r.wasNull()?null:n; }
    private static long num(Object value) { return value instanceof Number n?n.longValue():0; }
    private static Map<String,Object> obj(Object... pairs) { var m=new LinkedHashMap<String,Object>(); for(int i=0;i<pairs.length;i+=2)m.put((String)pairs[i],pairs[i+1]); return m; }
    @SuppressWarnings("unchecked") private static Map<String,Object> map(Object value) { return (Map<String,Object>)value; }
    @SuppressWarnings("unchecked") private static List<Object> list(Object value) { return (List<Object>)value; }
    private static void add(List<Map<String,Object>> events,String type,String stage,Object at,Object ref) {
        add(events,type,stage,at,ref,null);
    }
    private static void add(List<Map<String,Object>> events,String type,String stage,Object at,Object ref,Object display) {
        var event=obj("event",type,"stage",stage,"at",at==null?null:at.toString(),"reference",ref);
        if (display != null) event.put("operationalId",display);
        events.add(event);
    }
    private static String provenance(String url) { return url==null?null:url.startsWith("https://example.invalid/")?"SIMULATED":"GITHUB"; }
    private static String pullRequest(String url) {
        return url != null && url.matches("https://(?:github\\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+|example\\.invalid/local/repairs)/pull/[1-9][0-9]{0,11}")
                ? url : null;
    }
    private static ResponseStatusException invalid() { return new ResponseStatusException(HttpStatus.BAD_REQUEST); }
}
