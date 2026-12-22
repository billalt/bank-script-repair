package local.bankscriptrepair.incident;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.junit.jupiter.api.Assertions.*;
import static local.bankscriptrepair.incident.RepairKnowledge.*;

class RepairKnowledgeIT {
    private static final String DIGEST = "a".repeat(64);
    private static final String REPORT = "{\"code\":\"OK\",\"stage\":\"FAILURE\"}";
    private JdbcClient db;
    private final List<UUID> incidents = new ArrayList<>();

    @Test void authoritativeIngestionAndExactScopedRetrievalSurviveReconciliation() {
        assertEquals("true", System.getenv("C15_ISOLATED_TEST_DB"));
        try (var app = new SpringApplicationBuilder(IncidentManagerApplication.class)
                .web(WebApplicationType.NONE).run()) {
            db = app.getBean(JdbcClient.class);
            assertEquals("0.8.2", db.sql("SELECT extversion FROM pg_extension WHERE extname='vector'")
                    .query(String.class).single());
            var local = knowledge(false);
            var cross = knowledge(true);
            var selector = candidate("test-a", "LOGIN", "UNKNOWN", "selector login form", "APPROVE", "PASSED");
            var pagination = candidate("test-a", "GET_TRANSACTIONS", "UNKNOWN", "transaction pagination", "APPROVE", "PASSED");
            var accounts = candidate("test-a", "GET_ACCOUNTS", "UNKNOWN", "accounts list selector", "APPROVE", "PASSED");
            var otherBank = candidate("test-b", "LOGIN", "UNKNOWN", "selector login form", "APPROVE", "PASSED");
            var unauthorized = candidate("outside", "LOGIN", "UNKNOWN", "selector login form", "APPROVE", "PASSED");
            var irrelevant = candidate("test-a", "LOGIN", "UNKNOWN", "network outage", "APPROVE", "PASSED");
            var anotherCategory = candidate("test-a", "LOGIN", "NETWORK", "selector login form", "APPROVE", "PASSED");
            var rejected = candidate("test-a", "LOGIN", "UNKNOWN", "selector", "REJECT", "PASSED");
            var failed = candidate("test-a", "LOGIN", "UNKNOWN", "selector", "APPROVE", "FAILED");
            var unapproved = candidate("test-a", "LOGIN", "UNKNOWN", "selector", null, "PASSED");

            var model = new Model(FIXTURE, FIXTURE_REVISION);
            var queryBody = FailureEvent.JSON.readValue("""
                    {"model":"synthetic-token-hash","revision":"v1","vector":null}
                    """, Embedding.class);
            assertNull(queryBody.vector());
            var pending = local.pending(model);
            assertEquals(6, pending.size());
            assertTrue(pending.stream().noneMatch(row -> row.text().contains("<html>")));
            assertFalse(pending.stream().map(Pending::id).anyMatch(List.of(unauthorized, rejected, failed, unapproved)::contains));
            assertEquals(pending, knowledge(false).pending(model), "Interrupted before embedding: still durable pending work");
            for (var row : pending) {
                var value = basis(List.of(pagination, accounts).contains(row.id()) ? 1 : row.id().equals(irrelevant) ? 2 : 0);
                var input = new Store(FIXTURE, FIXTURE_REVISION, value, row.run(), row.candidateHash());
                assertTrue(local.store(row.id(), input));
                assertFalse(local.store(row.id(), input));
            }
            assertTrue(local.pending(model).isEmpty());
            assertEquals(6L, db.sql("SELECT count(*) FROM repair_knowledge").query(Long.class).single());
            assertThrows(RuntimeException.class, () -> local.pending(new Model(FIXTURE, "v2")));
            assertThrows(RuntimeException.class, () -> vector(List.of(1.0)));

            var login = new Search("test-a", "LOGIN", "UNKNOWN", UUID.randomUUID());
            var loginJob = queryJob();
            var initial = local.lookup(loginJob, login, embedding(0));
            assertEquals(List.of(selector), ids(initial));
            var match = initial.matches().getFirst();
            assertEquals("PASSED", match.validation());
            assertEquals(DIGEST, match.sourceRevision());
            assertEquals(pending.stream().filter(row -> row.id().equals(selector)).findFirst().orElseThrow().run(),
                    match.run());
            assertEquals(1.0, local.lookup(loginJob, login, new Embedding(FIXTURE, FIXTURE_REVISION, null))
                    .matches().getFirst().similarity(), 1e-6);
            assertEquals(List.of(pagination), ids(local.lookup(queryJob(),
                    new Search("test-a", "GET_TRANSACTIONS", "UNKNOWN", UUID.randomUUID()), embedding(1))));
            assertTrue(ids(local.lookup(queryJob(), new Search("test-a", "GET_TRANSACTIONS", "UNKNOWN",
                    incidents.get(1)), embedding(1))).isEmpty(), "The current transaction incident is excluded");
            assertTrue(ids(local.lookup(queryJob(), new Search("test-a", "GET_TRANSACTIONS", "UNKNOWN",
                    UUID.randomUUID()), embedding(0))).isEmpty(), "Identical login embeddings cannot match transactions");
            assertEquals(List.of(accounts), ids(local.lookup(queryJob(),
                    new Search("test-a", "GET_ACCOUNTS", "UNKNOWN", UUID.randomUUID()), embedding(1))));
            assertEquals(List.of(anotherCategory), ids(local.lookup(queryJob(),
                    new Search("test-a", "LOGIN", "NETWORK", UUID.randomUUID()), embedding(0))));
            assertTrue(ids(local.lookup(queryJob(), login, embedding(8))).isEmpty());
            assertTrue(ids(local.lookup(queryJob(), new Search("test-a", "GET_ACCOUNTS", "UNKNOWN",
                    UUID.randomUUID()), embedding(0))).isEmpty(), "Even identical login embeddings cannot match accounts");
            assertEquals(java.util.Set.of(selector, otherBank),
                    java.util.Set.copyOf(ids(cross.lookup(queryJob(), login, embedding(0)))));
            assertTrue(ids(local.lookup(queryJob(), new Search("test-a", "LOGIN", "UNKNOWN", incidents.getFirst()),
                    embedding(0))).isEmpty());
            assertTrue(ids(local.lookup(loginJob, login, new Embedding(MODEL, REVISION, null))).isEmpty());

            db.sql("UPDATE incident SET state='SUPERSEDED' WHERE incident_id=:id")
                    .param("id", incidents.getFirst()).update();
            assertTrue(ids(local.lookup(loginJob, login, new Embedding(FIXTURE, FIXTURE_REVISION, null))).isEmpty());
            assertTrue(ids(local.lookup(queryJob(), login, embedding(0))).isEmpty());
        }
    }

    private RepairKnowledge knowledge(boolean crossBank) {
        return new RepairKnowledge(db, null, "test-a:" + DIGEST + ",test-b:" + DIGEST, 3, 0.35, crossBank, true);
    }

    private static List<UUID> ids(Context context) {
        return context.matches().stream().map(Match::id).toList();
    }

    private static Embedding embedding(int axis) {
        return new Embedding(FIXTURE, FIXTURE_REVISION, basis(axis));
    }

    private static List<Double> basis(int axis) {
        var value = new ArrayList<>(Collections.nCopies(384, 0.0));
        value.set(axis, 1.0);
        return value;
    }

    private UUID queryJob() {
        return db.sql("""
                INSERT INTO investigation_job(incident_id, diagnosis_id, pin, model, parent_investigation, manual_parent)
                SELECT i.incident_id,i.diagnosis_id,i.pin,i.model,i.job_id,i.job_id
                FROM investigation_job i WHERE i.incident_id=:id AND i.parent_investigation IS NULL
                RETURNING job_id
                """)
                .param("id", incidents.getFirst()).query(UUID.class).single();
    }

    private UUID candidate(String bank, String operation, String category, String summary, String decision, String state) {
        UUID incident = UUID.randomUUID();
        UUID diagnosis = UUID.randomUUID();
        UUID parent = UUID.randomUUID();
        UUID candidate = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        incidents.add(incident);
        db.sql("INSERT INTO script_registration(bank_id,script_version,epoch,state) VALUES (:bank,'v1',1,'ACTIVE') ON CONFLICT DO NOTHING")
                .param("bank",bank).update();
        db.sql("""
                INSERT INTO script_activation(bank_id,script_version,epoch,artifact_digest,artifact_revision,activated_at,v1_eligible)
                VALUES (:bank,'v1',1,:digest,'r1',clock_timestamp(),true) ON CONFLICT DO NOTHING
                """).param("bank",bank).param("digest",DIGEST).update();
        db.sql("""
                INSERT INTO incident(incident_id,bank_id,script_version,epoch,fingerprint_version,fingerprint,operation,
                    page_role,structural_sha256,state,failure_count,first_second,first_nano,last_second,last_nano,anchor_run_id,anchor_observation_no)
                VALUES (:incident,:bank,'v1',1,1,:fingerprint,:operation,'LOGIN_FORM',:digest,'OPEN',1,1,0,1,0,:run,0)
                """).param("incident",incident).param("bank",bank).param("fingerprint",FailureEvent.digest(incident.toString().getBytes()))
                .param("operation",operation).param("digest",DIGEST).param("run",run).update();
        db.sql("""
                INSERT INTO diagnosis_job(job_id,incident_id,generation,state,anchor_run_id,anchor_observation_no)
                VALUES (:diagnosis,:incident,1,'COMPLETED',:run,0)
                """).param("diagnosis",diagnosis).param("incident",incident).param("run",run).update();
        db.sql("""
                INSERT INTO investigation_job(job_id,incident_id,diagnosis_id,pin,model,state,result)
                VALUES (:parent,:incident,:diagnosis,jsonb_build_object('anchor',jsonb_build_object('run',
                    jsonb_build_object('artifactDigest',CAST(:digest AS text))), 'classification',
                    jsonb_build_object('category',CAST(:category AS text))),'gpt-6.2-sol','COMPLETED',
                    '{"disposition":"FINDINGS","facts":[{"statement":"Raw <html> excluded","evidence":["e1"]}]}')
                """).param("parent",parent).param("incident",incident).param("diagnosis",diagnosis)
                .param("digest",DIGEST).param("category",category).update();
        db.sql("""
                INSERT INTO investigation_job(job_id,incident_id,diagnosis_id,pin,model,state,parent_investigation)
                SELECT :candidate,incident_id,diagnosis_id,pin,model,'COMPLETED',job_id FROM investigation_job WHERE job_id=:parent
                """).param("candidate",candidate).param("parent",parent).update();
        db.sql("""
                INSERT INTO java_repair_candidate(job_id,candidate)
                VALUES (:candidate,jsonb_build_object('incident',CAST(:incident AS text),'investigation',CAST(:parent AS text),
                    'epoch',1,'summary',CAST(:summary AS text),'diffSha256',CAST(:digest AS text),
                    'source',jsonb_build_object('commit',CAST(:digest AS text))))
                """).param("candidate",candidate).param("incident",incident).param("parent",parent)
                .param("summary",summary).param("digest",DIGEST).update();
        db.sql("""
                INSERT INTO patch_validation(job_id,profile,state,report,candidate_hash)
                SELECT job_id,'SELECTOR',:state,CAST(:report AS jsonb),encode(sha256(convert_to(candidate::text,'UTF8')),'hex')
                FROM java_repair_candidate WHERE job_id=:candidate
                """).param("candidate",candidate).param("state",state).param("report",REPORT).update();
        if (decision != null) db.sql("""
                INSERT INTO patch_review(job_id,decision,reviewer,candidate_hash,diff_sha,source_commit,
                    activation_epoch,run_id,validation_report,publication_state)
                SELECT job_id,:decision,'synthetic',candidate_hash,:digest,:digest,1,run_id,report,
                    CASE WHEN :decision='APPROVE' THEN 'QUEUED' END FROM patch_validation WHERE job_id=:candidate
                """).param("decision",decision).param("digest",DIGEST).param("candidate",candidate).update();
        return candidate;
    }
}
