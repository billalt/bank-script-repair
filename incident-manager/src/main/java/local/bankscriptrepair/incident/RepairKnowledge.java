package local.bankscriptrepair.incident;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import static local.bankscriptrepair.incident.InvestigationContract.*;

@Component
@ConditionalOnProperty(name = "incident.knowledge.enabled", havingValue = "true")
class RepairKnowledge {
    static final String MODEL = "sentence-transformers/all-MiniLM-L6-v2";
    static final String REVISION = "8b3219a92973c328a8e22fadcfa821b5dc75636a";
    static final String FIXTURE = "synthetic-token-hash";
    static final String FIXTURE_REVISION = "v1";
    private static final Pattern PRIVATE = Pattern.compile(
            "(?i)[<>@]|https?://|\\b[0-9][0-9 -]{6,}[0-9]\\b|\\b(?:password|passphrase|api key|secret|credential|bearer|session token|account number|customer)\\b");
    private static final String SCOPED = "(e.bank_id || ':' || e.artifact)=ANY(string_to_array(:scope, ','))";
    private static final String BOUND = """
            k.candidate_id=e.job_id AND k.approved_run=e.run_id AND k.candidate_hash=e.candidate_hash
            """;

    record Model(String model, String revision) {}
    record Embedding(String model, String revision, List<Double> vector) {}
    record Store(String model, String revision, List<Double> vector, UUID run, String candidateHash) {}
    record Pending(UUID id, UUID run, String candidateHash, String text) {}
    record Document(String bank, String operation, String category, List<String> symptoms, List<String> hypotheses,
                    String repair, List<String> changedFiles, String sourceRevision, List<String> evidence,
                    JsonNode validation, String approvalTime) {
        String text() {
            return bounded(operation + " " + category + " " + String.join(" ", symptoms) + " "
                    + String.join(" ", hypotheses) + " " + repair);
        }
    }
    record Match(UUID id, double similarity, String bank, String operation, String category,
                 List<String> hypotheses, String repair, List<String> changedFiles,
                 String validation, UUID run, String sourceRevision) {}
    record Context(String query, List<Match> matches) {}
    record Search(String bank, String operation, String category, UUID incident) {}

    private final JdbcClient jdbc;
    private final InvestigationQueue queue;
    private final String scope;
    private final int limit;
    private final double similarity;
    private final boolean crossBank;
    private final boolean fake;

    RepairKnowledge(JdbcClient jdbc, InvestigationQueue queue,
                    @Value("${incident.investigation.synthetic-scope:}") String scope,
                    @Value("${incident.knowledge.top-k:3}") int limit,
                    @Value("${incident.knowledge.minimum-similarity:0.35}") double similarity,
                    @Value("${incident.knowledge.cross-bank:false}") boolean crossBank,
                    @Value("${incident.knowledge.fake:false}") boolean fake) {
        require(limit >= 1 && limit <= 5 && Double.isFinite(similarity) && similarity >= 0 && similarity <= 1);
        this.jdbc = jdbc;
        this.queue = queue;
        this.scope = scope;
        this.limit = limit;
        this.similarity = similarity;
        this.crossBank = crossBank;
        this.fake = fake;
    }

    private void model(String model, String revision) {
        require(MODEL.equals(model) && REVISION.equals(revision)
                || fake && FIXTURE.equals(model) && FIXTURE_REVISION.equals(revision));
    }

    static String vector(List<Double> vector) {
        require(vector != null && vector.size() == 384);
        double norm = 0;
        for (Double n : vector) {
            require(n != null && Double.isFinite(n) && Math.abs(n) <= 1);
            norm += n * n;
        }
        require(norm >= 1e-12);
        return vector.toString();
    }

    List<Pending> pending(Model model) {
        model(model.model(), model.revision());
        return jdbc.sql("""
                SELECT e.job_id,e.run_id,e.candidate_hash, e.bank_id,e.operation,e.category,
                       e.candidate::text,e.findings::text,e.validation_report::text,e.decided_at::text
                FROM eligible_repair_knowledge e WHERE """ + " " + SCOPED + """
                 AND NOT EXISTS (SELECT 1 FROM repair_knowledge k WHERE k.candidate_id=e.job_id
                     AND k.model=:model AND k.revision=:revision
                     AND k.approved_run=e.run_id AND k.candidate_hash=e.candidate_hash)
                 ORDER BY e.decided_at,e.job_id LIMIT 16
                """).param("scope", scope).param("model", model.model()).param("revision", model.revision())
                .query((r, i) -> new Pending(r.getObject(1, UUID.class), r.getObject(2, UUID.class), r.getString(3),
                        document(r.getString(4), r.getString(5), r.getString(6), json(r.getString(7)),
                                json(r.getString(8)), json(r.getString(9)), r.getString(10)).text())).list();
    }

    boolean store(UUID id, Store input) {
        model(input.model(), input.revision());
        require(input.run() != null && FailureEvent.hash(input.candidateHash()));
        String vector = vector(input.vector());
        return jdbc.sql("""
                SELECT e.bank_id,e.operation,e.category,e.candidate::text,e.findings::text,
                       e.validation_report::text,e.decided_at::text
                FROM eligible_repair_knowledge e WHERE e.job_id=:id AND e.run_id=:run AND e.candidate_hash=:hash
                 AND """ + " " + SCOPED).param("scope", scope).param("id", id).param("run", input.run())
                .param("hash", input.candidateHash()).query((r,i) -> document(r.getString(1), r.getString(2),
                        r.getString(3), json(r.getString(4)), json(r.getString(5)), json(r.getString(6)), r.getString(7)))
                .optional().map(doc -> jdbc.sql("""
                    INSERT INTO repair_knowledge(candidate_id,model,revision,approved_run,candidate_hash,incident_id,document,embedding)
                    SELECT e.job_id,:model,:revision,e.run_id,e.candidate_hash,e.incident_id,CAST(:doc AS jsonb),CAST(:vector AS vector)
                    FROM eligible_repair_knowledge e WHERE e.job_id=:id AND e.run_id=:run AND e.candidate_hash=:hash
                     AND """ + " " + SCOPED + """
                     ON CONFLICT (candidate_id,model,revision) DO UPDATE SET
                        approved_run=excluded.approved_run,candidate_hash=excluded.candidate_hash,
                        document=excluded.document,embedding=excluded.embedding,created_at=clock_timestamp()
                     WHERE (repair_knowledge.approved_run,repair_knowledge.candidate_hash)
                        IS DISTINCT FROM (excluded.approved_run,excluded.candidate_hash)
                    """).param("scope", scope).param("model", input.model()).param("revision", input.revision()).param("id", id)
                    .param("run", input.run()).param("hash", input.candidateHash()).param("vector", vector)
                    .param("doc", FailureEvent.JSON.writeValueAsString(doc)).update() == 1).orElse(false);
    }

    @Transactional
    public Context context(UUID job, Lease lease, Embedding input) {
        model(input.model(), input.revision());
        var pin = queue.knowledgePin(job, lease);
        var search = new Search(pin.anchor().run().bankId(), pin.anchor().operation().name(),
                pin.classification() == null ? "UNKNOWN" : pin.classification().category().name(), pin.incident());
        return lookup(job, search, input);
    }

    Context lookup(UUID job, Search search, Embedding input) {
        model(input.model(), input.revision());
        boolean prepared = jdbc.sql("SELECT EXISTS(SELECT FROM investigation_knowledge_context WHERE job_id=:id)")
                .param("id", job).query(Boolean.class).single();
        if (!prepared && input.vector() == null) {
            return new Context(queue.knowledgeQuery(job, search.operation(), search.category()), List.of());
        }
        if (!prepared) {
            jdbc.sql("""
                    INSERT INTO investigation_knowledge_context(job_id,model,revision,matches)
                    SELECT :job,:model,:revision,
                        coalesce(jsonb_agg(jsonb_build_object('id',id,'score',score,'run',run_id,'hash',candidate_hash)),'[]'::jsonb)
                    FROM (
                        SELECT k.candidate_id AS id, e.run_id,e.candidate_hash,
                               1-(embedding <=> CAST(:vector AS vector)) AS score
                        FROM repair_knowledge k JOIN eligible_repair_knowledge e ON """ + " " + BOUND + """
                         WHERE k.model=:model AND k.revision=:revision AND e.incident_id<>:incident
                           AND (:crossBank OR e.bank_id=:bank) AND e.operation=:operation
                           AND e.category=:category AND """ + " " + SCOPED + """
                           AND 1-(embedding <=> CAST(:vector AS vector))>=:threshold
                        ORDER BY score DESC,id LIMIT :limit
                    ) nearest ON CONFLICT (job_id) DO NOTHING
                    """).param("job",job).param("model",input.model()).param("revision",input.revision())
                    .param("vector",vector(input.vector())).param("incident",search.incident()).param("bank",search.bank())
                    .param("operation",search.operation()).param("category",search.category()).param("scope",scope)
                    .param("crossBank",crossBank).param("threshold",similarity).param("limit",limit).update();
        }
        var matches = jdbc.sql("""
                SELECT k.candidate_id,(m->>'score')::double precision,k.document::text,k.approved_run
                FROM investigation_knowledge_context x CROSS JOIN LATERAL jsonb_array_elements(x.matches) m
                JOIN repair_knowledge k ON k.candidate_id=(m->>'id')::uuid AND k.model=x.model AND k.revision=x.revision
                    AND k.approved_run=(m->>'run')::uuid AND k.candidate_hash=m->>'hash'
                JOIN eligible_repair_knowledge e ON """ + " " + BOUND + """
                WHERE x.job_id=:job AND x.model=:model AND x.revision=:revision
                  AND e.incident_id<>:incident AND (:crossBank OR e.bank_id=:bank)
                  AND e.operation=:operation AND e.category=:category AND """ + " " + SCOPED + """
                  AND (m->>'score')::double precision>=:threshold
                ORDER BY 2 DESC,1 LIMIT :limit
                """).param("job",job).param("model",input.model()).param("revision",input.revision())
                .param("incident",search.incident()).param("bank",search.bank()).param("operation",search.operation())
                .param("category",search.category()).param("crossBank",crossBank).param("scope",scope)
                .param("threshold",similarity).param("limit",limit)
                .query((r,i) -> {
                    var doc = FailureEvent.JSON.readValue(r.getString(3), Document.class);
                    return new Match(r.getObject(1, UUID.class), r.getDouble(2), doc.bank(), doc.operation(),
                            doc.category(), doc.hypotheses().isEmpty() ? doc.symptoms() : doc.hypotheses(), doc.repair(),
                            doc.changedFiles().stream().map(path -> path.substring(path.lastIndexOf('/') + 1))
                                    .distinct().limit(3).toList(),
                            "PASSED", r.getObject(4, UUID.class), doc.sourceRevision());
                }).list();
        return new Context(null, matches);
    }

    static String bounded(String value) {
        return value.substring(0, Math.min(value.length(), 1200));
    }

    static String safe(String value) {
        return value == null || value.length() > 400 || containsCredential(value)
                || PRIVATE.matcher(value).find() || value.chars().anyMatch(Character::isISOControl) ? "" : value;
    }

    private static JsonNode json(String text) {
        return FailureEvent.JSON.readTree(text);
    }

    private static List<String> excerpts(JsonNode rows, String field) {
        var excerpts = new ArrayList<String>();
        for (var row : rows) {
            if (!row.path("evidence").isArray() || row.path("evidence").isEmpty()) continue;
            var excerpt = safe(row.path(field).asText());
            if (!excerpt.isBlank()) excerpts.add(excerpt);
            if (excerpts.size() == 2) break;
        }
        return excerpts;
    }

    private static Document document(String bank, String operation, String category, JsonNode candidate,
                                     JsonNode findings, JsonNode validation, String approvalTime) {
        var files = new ArrayList<String>();
        for (var entry : candidate.path("files")) {
            String path = entry.path("path").asText();
            if (path.matches("[A-Za-z0-9_./-]{1,240}\\.java")) files.add(path);
        }
        var evidence = new ArrayList<String>();
        for (var entry : candidate.path("evidence")) {
            if (entry.asText().matches("(?:r-)?e(?:[1-9]|10)")) evidence.add(entry.asText());
        }
        return new Document(bank, operation, category, excerpts(findings.path("facts"), "statement"),
                excerpts(findings.path("hypotheses"), "cause"), safe(candidate.path("summary").asText()),
                files, candidate.path("source").path("commit").asText(), evidence, validation, approvalTime);
    }
}
