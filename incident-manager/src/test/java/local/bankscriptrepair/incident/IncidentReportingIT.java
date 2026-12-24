package local.bankscriptrepair.incident;

import java.lang.reflect.Proxy;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;
import static local.bankscriptrepair.incident.IncidentReporting.*;

class IncidentReportingIT {
    private static final String TOKEN="c16-reporting-test-token-000000000000000000000000";
    private static final String DIGEST="a".repeat(64), PATCH="b".repeat(64), COMMIT="c".repeat(40);
    private JdbcClient db;

    @Test void authoritativeReportsFilterExportAndAggregateWithoutWriting() {
        assertEquals("true",System.getenv("C16_ISOLATED_TEST_DB"));
        try(var app=new SpringApplicationBuilder(IncidentManagerApplication.class).web(WebApplicationType.NONE).run()) {
            db=app.getBean(JdbcClient.class);
            var reporting=app.getBean(IncidentReporting.class);
            UUID priorCandidate=complete("report-bank","old approved selector repair",true,null);
            UUID currentCandidate=complete("report-bank","repair after current evidence",true,priorCandidate);
            UUID current=db.sql("SELECT incident_id FROM investigation_job WHERE job_id=:job")
                    .param("job",currentCandidate).query(UUID.class).single();
            UUID rejected=revision(current,"rejected manual revision");
            UUID running=bareIncident("report-bank","RUNNING_CASE");
            UUID abstained=bareIncident("other-bank","ABSTAIN_CASE");
            UUID abstainJob=UUID.randomUUID();
            var diagnosis=diagnosis(abstained);
            db.sql("""
                    INSERT INTO investigation_job(job_id,incident_id,diagnosis_id,pin,model,state,result,reason)
                    VALUES (:job,:incident,:diagnosis,'{}'::jsonb,'gpt-6.2-sol','ABSTAINED',
                      '{"disposition":"ABSTAIN","facts":[],"hypotheses":[],"unresolved":["Need additional source evidence"],"plan":[]}'::jsonb,
                      'INSUFFICIENT_EVIDENCE')
                    """).params(java.util.Map.of("job",abstainJob,"incident",abstained,"diagnosis",diagnosis)).update();

            long writesBefore=db.sql("SELECT (SELECT count(*) FROM incident)+(SELECT count(*) FROM investigation_turn) " +
                    "+(SELECT count(*) FROM patch_review)").query(Long.class).single();
            var report=reporting.report(current);
            var incident=map(report.get("incident"));
            assertEquals("report-bank",incident.get("bank"));
            assertEquals("LOGIN",incident.get("operation"));
            assertNotNull(incident.get("detectedAt"));
            assertEquals("LAYOUT_CANDIDATE",incident.get("failureCategory"));
            var investigations=list(map(report.get("diagnosis")).get("investigations"));
            assertTrue(investigations.stream().map(IncidentReportingIT::map).anyMatch(j->j.containsKey("findings")));
            assertNotNull(report.get("historicalKnowledge"));
            var knowledge=map(report.get("historicalKnowledge"));
            assertEquals("RETRIEVED",knowledge.get("status"));
            var matches=list(knowledge.get("matches"));
            assertEquals(1,matches.size());
            assertEquals(priorCandidate,map(matches.getFirst()).get("candidate"));
            assertEquals(true,map(matches.getFirst()).get("eligible"));
            assertEquals(0.92,((Number)map(matches.getFirst()).get("similarity")).doubleValue(),1e-8);
            var candidates=list(report.get("candidates"));
            assertEquals(2,candidates.size());
            assertTrue(candidates.stream().map(IncidentReportingIT::map).anyMatch(c->rejected.equals(c.get("job"))));
            var reviews=list(report.get("reviews"));
            assertTrue(reviews.stream().map(IncidentReportingIT::map).anyMatch(r->"PUBLISHED".equals(r.get("publicationStatus"))));
            var review=reviews.stream().map(IncidentReportingIT::map).filter(r->currentCandidate.equals(r.get("candidate"))).findFirst().orElseThrow();
            assertEquals("SIMULATED",review.get("publicationProvenance"));
            assertNull(review.get("publicationTimestamp"));
            var validations=list(report.get("validations"));
            assertTrue(validations.stream().map(IncidentReportingIT::map).anyMatch(v->"FAILED".equals(v.get("status"))));
            assertTrue(validations.stream().map(IncidentReportingIT::map).anyMatch(v->"PASSED".equals(v.get("status"))));
            var usage=map(report.get("aiUsage"));
            assertEquals(2L,usage.get("dispatches"));
            assertEquals(0L,usage.get("unsettledDispatches"));
            assertEquals("0.100000",usage.get("reservedBudgetUsd"));
            assertNull(usage.get("estimatedInferenceCostUsd"));
            assertNull(usage.get("actualApiChargesUsd"));
            assertEquals("NOT_RECORDED",usage.get("providerProvenance"));
            var timeline=map(report.get("timeline"));
            assertTrue(list(timeline.get("events")).size()>=8);
            assertNull(timeline.get("processingMillis"));
            assertTrue(reporting.markdown(current).contains("# Incident report"));
            var page=reporting.page("report-bank","OPEN",null,null,1,0);
            assertEquals(1,page.items().size()); assertTrue(page.total()>=2);
            var all=reporting.page("report-bank","OPEN",null,null,100,0).items();
            var next=reporting.page("report-bank","OPEN",null,null,1,1);
            assertEquals(1,next.items().size());
            assertEquals(all.get(0).incident(),page.items().getFirst().incident());
            assertEquals(all.get(1).incident(),next.items().getFirst().incident());
            assertEquals(1,reporting.page("report-bank","OPEN",null,null,100,0).items().stream()
                    .filter(x->x.incident().equals(running)).count());
            var abstainReport=reporting.report(abstained);
            var abstainedInvestigation=map(list(map(abstainReport.get("diagnosis")).get("investigations")).getFirst());
            assertEquals("ABSTAINED",abstainedInvestigation.get("state"));
            assertEquals("ABSTAIN",map(abstainedInvestigation.get("findings")).get("disposition"));
            assertThrows(ResponseStatusException.class,()->reporting.page(null,"NOPE",null,null,10,0));
            assertThrows(ResponseStatusException.class,()->reporting.report(UUID.randomUUID()));
            assertEquals(writesBefore,db.sql("SELECT (SELECT count(*) FROM incident)+(SELECT count(*) FROM investigation_turn) " +
                    "+(SELECT count(*) FROM patch_review)").query(Long.class).single());

            String incidentDisplay = (String) incident.get("operationalId");
            assertTrue(incidentDisplay.matches("INC[0-9]{9,19}"));
            assertEquals(current, reporting.incidentUuid(incidentDisplay));
            assertEquals(current, reporting.incidentUuid(current.toString()));
            var candidate = candidates.stream().map(IncidentReportingIT::map)
                    .filter(c -> currentCandidate.equals(c.get("job"))).findFirst().orElseThrow();
            for (String reference : List.of(incidentDisplay, current.toString(), currentCandidate.toString(),
                    (String) candidate.get("operationalId"), (String) map(validations.getFirst()).get("operationalId"))) {
                assertEquals(List.of(current), reporting.page(null,null,null,null,25,0,reference)
                        .items().stream().map(IncidentReporting.Summary::incident).toList());
            }
            assertEquals(0, reporting.page(null,null,null,null,25,0,"INC999999999").total());
            assertThrows(ResponseStatusException.class, () -> reporting.page(null,null,null,null,25,0,"INC01"));
            var controller=new IncidentReportingController(reporting,TOKEN,"w".repeat(40));
            assertThrows(ResponseStatusException.class,()->controller.incidents(request(null),null,null,null,null,25,0,incidentDisplay));
            assertThrows(ResponseStatusException.class, ()->controller.incident(request(null),incidentDisplay));
            assertEquals(200,controller.incidents(request("Bearer "+TOKEN),null,null,null,null,25,0,null).getStatusCode().value());
        }
    }

    private UUID complete(String bank,String summary,boolean approved,UUID historicalCandidate) {
        UUID incident=bareIncident(bank,"LOGIN"), diagnosis=diagnosis(incident), investigation=UUID.randomUUID(), repair=UUID.randomUUID();
        String pin="{\"anchor\":{\"run\":{\"artifactDigest\":\""+DIGEST+"\"}},\"classification\":{\"category\":\"UNKNOWN\"}}";
        String findings="{\"disposition\":\"FINDINGS\",\"facts\":[{\"statement\":\"Runtime evidence records a login failure\",\"evidence\":[\"e1\"]}],"+
                "\"hypotheses\":[{\"cause\":\"The verified login form selector changed\",\"impact\":\"Authentication cannot start\",\"evidence\":[\"e1\"],\"counterEvidence\":[],\"source\":[]}],"+
                "\"unresolved\":[],\"plan\":[{\"change\":\"Use the verified current login selector\",\"test\":\"Run selector validation\",\"source\":[]}] }";
        var anchorRun=db.sql("SELECT anchor_run_id FROM incident WHERE incident_id=:id").param("id",incident).query(UUID.class).single();
        db.sql("UPDATE diagnosis_job SET state='COMPLETED',completed_at=clock_timestamp(),result='{}'::jsonb,"+
                "failure_context='{\"operation\":\"LOGIN\",\"category\":\"LAYOUT_CANDIDATE\",\"reason\":\"SELECTOR_MISMATCH\",\"step\":\"login.submit\"}'::jsonb " +
                "WHERE job_id=:id").param("id",diagnosis).update();
        db.sql("INSERT INTO investigation_job(job_id,incident_id,diagnosis_id,pin,model,state,result) " +
                "VALUES (:id,:incident,:diagnosis,CAST(:pin AS jsonb),'gpt-6.2-sol','COMPLETED',CAST(:findings AS jsonb))")
                .params(java.util.Map.of("id",investigation,"incident",incident,"diagnosis",diagnosis,"pin",pin,"findings",findings)).update();
        addEvidence(incident);
        addTurn(investigation,"SNAPSHOT",50000,1000,200);
        db.sql("INSERT INTO investigation_job(job_id,incident_id,diagnosis_id,pin,model,state,parent_investigation) " +
                "VALUES (:id,:incident,:diagnosis,CAST(:pin AS jsonb),'gpt-6.2-sol','COMPLETED',:parent)")
                .params(java.util.Map.of("id",repair,"incident",incident,"diagnosis",diagnosis,"pin",pin,"parent",investigation)).update();
        addTurn(repair,"EDIT_SOURCE",50000,800,100);
        String candidate="{\"version\":1,\"job\":\""+repair+"\",\"investigation\":\""+investigation+"\",\"incident\":\""+incident+
                "\",\"epoch\":1,\"source\":{\"commit\":\"r1\"},\"summary\":\""+summary+
                "\",\"evidence\":[\"e1\"],\"files\":[{\"path\":\"bank-scripts/mock-bank-v1/src/main/java/Login.java\",\"originalSha256\":\""+"d".repeat(64)+
                "\",\"candidateSha256\":\""+"e".repeat(64)+"\"}],\"diffSha256\":\""+PATCH+"\",\"diff\":\"diff --git\"}";
        db.sql("INSERT INTO java_repair_candidate(job_id,candidate) VALUES (:id,CAST(:value AS jsonb))")
                .param("id",repair).param("value",candidate).update();
        String hash=db.sql("SELECT encode(sha256(convert_to(candidate::text,'UTF8')),'hex') FROM java_repair_candidate WHERE job_id=:id")
                .param("id",repair).query(String.class).single();
        UUID validation=UUID.randomUUID();
        String passed="{\"code\":\"OK\",\"stage\":\"FAILURE\",\"passed\":[\"SOURCE\",\"PATCH\",\"ORIGINAL\",\"COMPILE\",\"TESTS\",\"TARGET\",\"PRESERVATION\",\"AUTHENTICATION\",\"FAILURE\"]}";
        db.sql("INSERT INTO patch_validation(job_id,profile,state,report,candidate_hash,run_id) " +
                "VALUES (:id,'SELECTOR','PASSED',CAST(:report AS jsonb),:hash,:run)")
                .params(java.util.Map.of("id",repair,"report",passed,"hash",hash,"run",validation)).update();
        if(historicalCandidate!=null) db.sql("INSERT INTO patch_validation_history(job_id,run_id,profile,state,attempt,report) " +
                "VALUES (:id,:run,'SELECTOR','FAILED',1,'{\"code\":\"COMPILE_FAILED\",\"stage\":\"COMPILE\",\"passed\":[\"SOURCE\",\"PATCH\"]}'::jsonb)")
                .params(java.util.Map.of("id",repair,"run",UUID.randomUUID())).update();
        if(approved) {
            db.sql("INSERT INTO patch_review(job_id,decision,reviewer,comment,candidate_hash,diff_sha,source_commit,activation_epoch,run_id,"+
                    "validation_report,publication_state,branch,commit_sha,pr_url) " +
                    "VALUES (:id,'APPROVE','reviewer','Reviewed by test',:hash,:patch,'r1',1,:run,CAST(:report AS jsonb),'PUBLISHED',:branch,:commit,:url)")
                    .params(java.util.Map.of("id",repair,"hash",hash,"patch",PATCH,"run",validation,"report",passed,
                            "branch","repair/"+repair,"commit",COMMIT,"url","https://example.invalid/org/repo/pull/1")).update();
            db.sql("INSERT INTO repair_knowledge(candidate_id,model,revision,approved_run,candidate_hash,incident_id,document,embedding) " +
                    "VALUES (:id,'sentence-transformers/all-MiniLM-L6-v2','test-rev',:run,:hash,:incident,"+
                    "'{\"bank\":\"report-bank\",\"operation\":\"LOGIN\",\"category\":\"UNKNOWN\",\"repair\":\"Verified selector repair\"}'::jsonb,CAST(:vector AS vector))")
                    .params(java.util.Map.of("id",repair,"run",validation,"hash",hash,"incident",incident,"vector",vector())).update();
        }
        if(historicalCandidate!=null) {
            String priorHash=db.sql("SELECT encode(sha256(convert_to(candidate::text,'UTF8')),'hex') FROM java_repair_candidate WHERE job_id=:id")
                    .param("id",historicalCandidate).query(String.class).single();
            UUID priorRun=db.sql("SELECT run_id FROM patch_validation WHERE job_id=:id").param("id",historicalCandidate)
                    .query(UUID.class).single();
            db.sql("INSERT INTO investigation_knowledge_context(job_id,model,revision,matches) VALUES (:job,"+
                    "'sentence-transformers/all-MiniLM-L6-v2','test-rev',jsonb_build_array(jsonb_build_object("+
                    "'id',CAST(:candidate AS text),'score',0.92,'run',CAST(:run AS text),'hash',:hash)))")
                    .params(java.util.Map.of("job",investigation,"candidate",historicalCandidate,"run",priorRun,"hash",priorHash)).update();
        }
        return repair;
    }

    private UUID revision(UUID incident,String summary) {
        var parent=db.sql("SELECT parent_investigation FROM investigation_job WHERE incident_id=:incident " +
                        "AND parent_investigation IS NOT NULL ORDER BY created_at LIMIT 1")
                .param("incident",incident).query(UUID.class).single();
        UUID original=db.sql("SELECT job_id FROM java_repair_candidate WHERE job_id IN (SELECT job_id FROM investigation_job WHERE incident_id=:id) " +
                "ORDER BY job_id LIMIT 1").param("id",incident).query(UUID.class).single();
        UUID id=UUID.randomUUID();
        db.sql("INSERT INTO investigation_job(job_id,incident_id,diagnosis_id,pin,model,state,parent_investigation,manual_parent) " +
                "SELECT :id,incident_id,diagnosis_id,pin,model,'COMPLETED',:parent,:original FROM investigation_job WHERE job_id=:parent")
                .params(java.util.Map.of("id",id,"parent",parent,"original",original)).update();
        String value="{\"version\":1,\"job\":\""+id+"\",\"investigation\":\""+parent+"\",\"incident\":\""+incident+
                "\",\"epoch\":1,\"source\":{\"commit\":\"r1\"},\"summary\":\""+summary+
                "\",\"evidence\":[\"e1\"],\"files\":[],\"diffSha256\":\""+"f".repeat(64)+"\",\"diff\":\"diff\"}";
        db.sql("INSERT INTO java_repair_candidate(job_id,candidate) VALUES (:id,CAST(:candidate AS jsonb))")
                .params(java.util.Map.of("id",id,"candidate",value)).update();
        String hash=db.sql("SELECT encode(sha256(convert_to(candidate::text,'UTF8')),'hex') FROM java_repair_candidate WHERE job_id=:id")
                .param("id",id).query(String.class).single();
        db.sql("INSERT INTO patch_validation(job_id,profile,state,report,candidate_hash) VALUES (:id,'SELECTOR','FAILED',"+
                "'{\"code\":\"COMPILE_FAILED\",\"stage\":\"COMPILE\",\"passed\":[]}'::jsonb,:hash)")
                .params(java.util.Map.of("id",id,"hash",hash)).update();
        db.sql("INSERT INTO patch_review(job_id,decision,reviewer,candidate_hash,diff_sha,source_commit,activation_epoch,run_id,"+
                "validation_report) VALUES (:id,'REJECT','reviewer',:hash,:patch,'r1',1,:run,'{}'::jsonb)")
                .params(java.util.Map.of("id",id,"hash",hash,"patch","f".repeat(64),"run",UUID.randomUUID())).update();
        return id;
    }

    private UUID bareIncident(String bank,String operation) {
        db.sql("INSERT INTO script_registration(bank_id,script_version,epoch,state) VALUES (:bank,'v1',1,'ACTIVE') ON CONFLICT DO NOTHING")
                .param("bank",bank).update();
        db.sql("INSERT INTO script_activation(bank_id,script_version,epoch,artifact_digest,artifact_revision,activated_at,v1_eligible) " +
                "VALUES (:bank,'v1',1,:digest,'r1',clock_timestamp(),true) ON CONFLICT DO NOTHING")
                .params(java.util.Map.of("bank",bank,"digest",DIGEST)).update();
        UUID id=UUID.randomUUID(), run=UUID.randomUUID();
        db.sql("INSERT INTO incident(incident_id,bank_id,script_version,epoch,fingerprint_version,fingerprint,operation,page_role,"+
                "structural_sha256,state,failure_count,first_second,first_nano,last_second,last_nano,anchor_run_id,anchor_observation_no) "+
                "VALUES (:id,:bank,'v1',1,1,:fingerprint,:operation,'LOGIN_FORM',:digest,'OPEN',1,extract(epoch from clock_timestamp())::bigint,0,"+
                "extract(epoch from clock_timestamp())::bigint,0,:run,0)")
                .params(java.util.Map.of("id",id,"bank",bank,"fingerprint",FailureEvent.digest(id.toString().getBytes()),
                        "operation",operation,"digest",DIGEST,"run",run)).update();
        return id;
    }
    private UUID diagnosis(UUID incident) {
        UUID id=UUID.randomUUID();
        var run=db.sql("SELECT anchor_run_id FROM incident WHERE incident_id=:id").param("id",incident).query(UUID.class).single();
        db.sql("INSERT INTO diagnosis_job(job_id,incident_id,generation,state,anchor_run_id,anchor_observation_no) " +
                "VALUES (:id,:incident,1,'WAITING',:run,0)").params(java.util.Map.of("id",id,"incident",incident,"run",run)).update();
        return id;
    }
    private void addEvidence(UUID incident) {
        var run=db.sql("SELECT anchor_run_id FROM incident WHERE incident_id=:id").param("id",incident).query(UUID.class).single();
        db.sql("INSERT INTO incident_evidence(incident_id,run_id,observation_no,observed_second,observed_nano,content_sha256,byte_length,is_anchor,expires_at) " +
                "VALUES (:id,:run,0,extract(epoch from clock_timestamp())::bigint,0,:sha,20,true,clock_timestamp()+interval '1 day')")
                .params(java.util.Map.of("id",incident,"run",run,"sha",DIGEST)).update();
    }
    private void addTurn(UUID job,String tool,int cost,int input,int output) {
        db.sql("INSERT INTO investigation_turn(job_id,fence,step,sent_at,cost_micro,settled_at,outcome,input_used,output_used,action,receipt) " +
                "VALUES (:job,1,1,clock_timestamp(),:cost,clock_timestamp(),'SUCCESS',:input,:output,"+
                "jsonb_build_object('tool',:tool),'{}'::jsonb)")
                .params(java.util.Map.of("job",job,"cost",cost,"input",input,"output",output,"tool",tool)).update();
    }
    private static String vector() { var v=new ArrayList<String>(Collections.nCopies(384,"0"));v.set(0,"1");return "["+String.join(",",v)+"]"; }
    private static HttpServletRequest request(String authorization) {
        return (HttpServletRequest)Proxy.newProxyInstance(IncidentReportingIT.class.getClassLoader(),
                new Class[]{HttpServletRequest.class},(proxy,method,args)->method.getName().equals("getHeaders")?
                        Collections.enumeration(authorization==null?List.of():List.of(authorization)):null);
    }
    @SuppressWarnings("unchecked") private static Map<String,Object> map(Object v) { return (Map<String,Object>)v; }
    @SuppressWarnings("unchecked") private static List<Object> list(Object v) { return (List<Object>)v; }
}
