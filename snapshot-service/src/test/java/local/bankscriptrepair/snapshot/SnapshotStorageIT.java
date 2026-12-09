package local.bankscriptrepair.snapshot;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.hintsdk.DomSanitizer;
import local.bankscriptrepair.hintsdk.HtmlSnapshot.RunIdentity;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "SNAPSHOT_STORAGE_IT", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(30)
class SnapshotStorageIT {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant TIME = Instant.parse("2026-01-02T03:04:05.123456789Z");
    private static final String API = "/internal/v1/snapshots";
    private final String bucket = "snapshot-it-" + UUID.randomUUID();
    private final List<UUID> runs = new ArrayList<>();
    private ConfigurableApplicationContext app;
    private S3Client objects;
    private JdbcClient db;
    private HttpClient http;
    private URI base;
    private String token;
    private final String evidenceToken = UUID.randomUUID().toString();

    @BeforeAll void start() {
        token = required("SNAPSHOT_API_TOKEN");
        objects = SnapshotObjects.client(new SnapshotSettings.S3(
                URI.create(System.getenv().getOrDefault("SNAPSHOT_S3_ENDPOINT", "http://127.0.0.1:9000")), bucket,
                required("SNAPSHOT_S3_ACCESS_KEY"), required("SNAPSHOT_S3_SECRET_KEY")));
        objects.createBucket(request -> request.bucket(bucket));
        app = new SpringApplicationBuilder(SnapshotServiceApplication.class).run("--server.port=0",
                "--snapshot.s3.bucket=" + bucket, "--snapshot.evidence-read-token=" + evidenceToken, "--snapshot.trusted-selectors=loginForm", "--snapshot.orphan-grace=0s",
                "--spring.datasource.hikari.connection-init-sql=SET statement_timeout = '2s'; SET synchronous_commit = off");
        db = app.getBean(JdbcClient.class);
        int port = ((WebServerApplicationContext) app).getWebServer().getPort();
        base = URI.create("http://127.0.0.1:" + port + API);
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    }

    @AfterAll void cleanUp() {
        try {
            if (db != null && !runs.isEmpty()) {
                db.sql("DELETE FROM snapshot_outbox WHERE run_id IN (:runs)").param("runs", runs).update();
                db.sql("DELETE FROM snapshot_observation WHERE run_id IN (:runs)").param("runs", runs).update();
            }
        } finally {
            try {
                if (objects != null) {
                    try (var client = objects) {
                        for (var page : client.listObjectsV2Paginator(request -> request.bucket(bucket))) {
                            for (var object : page.contents()) remove(object.key());
                        }
                        client.deleteBucket(request -> request.bucket(bucket));
                    }
                }
            } finally {
                if (http != null) http.close();
                if (app != null) app.close();
            }
        }
    }

    @Test void expiredOutboxClaimCanBeRecoveredAndStaleOwnerCannotMarkOrReleaseIt() {
        var run = run();
        enqueueFailure(run);
        var outbox = app.getBean(SnapshotOutbox.class);
        var claim = outbox.claim().orElseThrow();
        assertEquals("failure-stored/" + run.runId() + "/0", claim.id());
        assertTrue(outbox.claim().isEmpty());
        db.sql("UPDATE snapshot_outbox SET available_at = now() WHERE event_id = :id")
                .param("id", claim.id()).update();
        var recovered = outbox.claim().orElseThrow();
        assertNotEquals(claim.token(), recovered.token());
        assertArrayEquals(claim.payload(), recovered.payload());
        outbox.sent(claim);
        outbox.retry(claim);
        assertTrue(outbox.claim().isEmpty());
        assertFalse(db.sql("SELECT sent_at IS NOT NULL FROM snapshot_outbox WHERE event_id = :id")
                .param("id", claim.id()).query(Boolean.class).single());
        outbox.sent(recovered);
        assertTrue(db.sql("SELECT sent_at IS NOT NULL FROM snapshot_outbox WHERE event_id = :id")
                .param("id", claim.id()).query(Boolean.class).single());
    }

    @Test void publisherRetriesUnacknowledgedFailureWithSameKeyAndPayload() {
        var run = run();
        enqueueFailure(run);
        var records = new ArrayList<byte[]>();
        var kafka = new KafkaTemplate<String, byte[]>(new DefaultKafkaProducerFactory<>(Map.of())) {
            @Override public CompletableFuture<SendResult<String, byte[]>> send(String topic, String key, byte[] value) {
                assertEquals("ngwi.snapshot.failure-stored.v1", topic);
                assertEquals(run.bankId(), key);
                records.add(value);
                return records.size() == 1 ? CompletableFuture.failedFuture(new IllegalStateException("lost ack"))
                        : CompletableFuture.completedFuture(null);
            }
        };
        var publisher = new SnapshotOutboxPublisher(app.getBean(SnapshotOutbox.class), kafka);
        publisher.publish();
        publisher.publish();
        assertEquals(1, records.size(), "failed sends must wait for the retry interval");
        assertFalse(db.sql("SELECT sent_at IS NOT NULL FROM snapshot_outbox WHERE run_id = :run")
                .param("run", run.runId()).query(Boolean.class).single());

        db.sql("UPDATE snapshot_outbox SET available_at = now() WHERE run_id = :run")
                .param("run", run.runId()).update();
        publisher.publish();
        assertEquals(2, records.size());
        assertArrayEquals(records.getFirst(), records.getLast());
        assertTrue(db.sql("SELECT sent_at IS NOT NULL FROM snapshot_outbox WHERE run_id = :run")
                .param("run", run.runId()).query(Boolean.class).single());
    }

    private void enqueueFailure(RunIdentity run) {
        var snapshot = new SnapshotObservation(run, 0, TIME, BankOperation.LOGIN, PageRole.LOGIN_FORM,
                Outcome.FAILURE, "a".repeat(64), "b".repeat(64), 20);
        app.getBean(SnapshotRepository.class).insert(snapshot, true, null);
    }

    @Test void concurrentRetriesAndDistinctObservationsDeduplicateHtml() throws Exception {
        var evidence = evidence();
        var first = snapshot(run(), 0, TIME, evidence, true);
        var next = snapshot(run(), 0, TIME, evidence, true);
        var sameRun = first.deepCopy().put("observationNo", 1);
        var requests = List.of(first, first, next, sameRun).stream()
                .map(input -> http.sendAsync(post(input.toString(), token), HttpResponse.BodyHandlers.ofString())).toList();
        for (var request : requests) {
            assertStatus(200, request.get(12, TimeUnit.SECONDS));
        }
        assertEquals(2, count(first.get("run").get("runId").asString()));
        assertEquals(1, count(next.get("run").get("runId").asString()));
        assertEquals(1, objects.listObjectsV2(request -> request.bucket(bucket).prefix(evidence.key())).keyCount());
        assertStatus(200, send(post(first.toString(), token)));
    }

    @Test void rejectsConflictingRetriesIncludingDifferentNanosecondsAndConcurrentPayloads() throws Exception {
        var run = run();
        var first = snapshot(run, 0, TIME, evidence(), true);
        assertStatus(200, send(post(first.toString(), token)));
        assertStatus(409, send(post(first.deepCopy().put("observedAt", TIME.plusNanos(1).toString()).toString(), token)));
        assertStatus(409, send(post(snapshot(run, 0, TIME, evidence(), true).toString(), token)));

        var concurrent = run();
        var a = http.sendAsync(post(snapshot(concurrent, 0, TIME, evidence(), true).toString(), token),
                HttpResponse.BodyHandlers.ofString());
        var b = http.sendAsync(post(snapshot(concurrent, 0, TIME, evidence(), true).toString(), token),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(List.of(200, 409), Arrays.stream(new int[] {
                a.get(12, TimeUnit.SECONDS).statusCode(), b.get(12, TimeUnit.SECONDS).statusCode()
        }).sorted().boxed().toList());
    }

    @Test void rejectsUntrustedOrMalformedEvidenceBeforeWriting() throws Exception {
        var run = run();
        var evidence = evidence();
        var input = snapshot(run, 0, TIME, evidence, true);
        assertStatus(400, send(post(input.deepCopy().put("structuralSha256", "a".repeat(64)).toString(), token)));
        assertStatus(400, send(post(input.deepCopy().put("outcome", 0).toString(), token)));
        assertStatus(400, send(post(input.deepCopy().put("observedAt", 1770000000L).toString(), token)));
        assertStatus(400, send(post(input.deepCopy().put("pageRole", "ACCOUNTS").toString(), token)));
        assertStatus(400, send(post(input.deepCopy().put("projection",
                "0\tbody\t\t\t\n1\tform\tunknownSelector\t\t").toString(), token)));
        assertStatus(400, send(post(input.deepCopy().put("projection",
                "0\tbody\t\t\t\n1\tscript\t\t\t").toString(), token)));
        assertStatus(400, send(post(input.deepCopy().put("sanitizedHtml", "<form></form>").toString(), token)));
        assertStatus(400, send(post(input.toString() + "{}", token)));
        assertStatus(400, send(post("{\"observationNo\":4," + input.toString().substring(1), token)));
        byte[] oversized = new byte[512 * 1024 + 1];
        assertStatus(413, send(request("").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(oversized))).build()));
        assertEquals(0, count(run.runId().toString()));
        assertFalse(objectExists(evidence.key()));
    }

    @Test void existingObjectWithWrongBytesIsRejectedOnIngestAndDownload() throws Exception {
        var run = run();
        var evidence = evidence();
        var input = snapshot(run, 0, TIME, evidence, true);
        objects.putObject(request -> request.bucket(bucket).key(evidence.key()),
                RequestBody.fromString("x".repeat(evidence.html().length())));
        assertStatus(503, send(post(input.toString(), token)));
        assertEquals(0, count(run.runId().toString()));
        remove(evidence.key());
        assertStatus(200, send(post(input.toString(), token)));
        String path = "/" + run.runId() + "/0";
        var metadata = send(evidenceRequest(path));
        assertStatus(200, metadata);
        assertEquals(run.runId().toString(), JSON.readTree(metadata.body()).path("run").path("runId").asString());
        var verifiedHtml = send(evidenceRequest(path + "/html"));
        assertEquals(evidence.html(), verifiedHtml.body());
        assertEquals(List.of(DomSanitizer.SELECTOR_POLICY_V1),
                verifiedHtml.headers().allValues(DomSanitizer.SELECTOR_POLICY_HEADER));
        assertStatus(401, send(post(input.toString(), evidenceToken)));
        assertStatus(401, send(evidenceRequest("/orphans")));
        objects.putObject(request -> request.bucket(bucket).key(evidence.key()),
                RequestBody.fromString("x".repeat(evidence.html().length())));
        assertStatus(503, send(request("/" + run.runId() + "/0/html").GET().build()));
        assertStatus(422, send(evidenceRequest(path + "/html")));
        remove(evidence.key());
        assertStatus(404, send(evidenceRequest(path + "/html")));
        assertStatus(503, send(request("/" + run.runId() + "/0/html").GET().build()));
    }

    @Test void failedDatabaseCommitLeavesReportableObjectAndRetryRepairsMetadata() throws Exception {
        var run = run();
        var evidence = evidence();
        var input = snapshot(run, 0, TIME, evidence, true);
        String name = "reject_it_" + run.runId().toString().replace("-", "");
        db.sql("""
                CREATE FUNCTION %s() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'synthetic commit failure'; END
                $$
                """.formatted(name)).update();
        try {
            db.sql("""
                    CREATE CONSTRAINT TRIGGER %s AFTER INSERT ON snapshot_observation
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.run_id = '%s'::uuid)
                    EXECUTE FUNCTION %s()
                    """.formatted(name, run.runId(), name)).update();
            assertStatus(503, send(post(input.toString(), token)));
            assertEquals(0, count(run.runId().toString()));
            assertTrue(objectExists(evidence.key()));
            assertTrue(orphans().contains(evidence.key()));
        } finally {
            db.sql("DROP TRIGGER IF EXISTS " + name + " ON snapshot_observation").update();
            db.sql("DROP FUNCTION " + name + "()").update();
        }
        assertStatus(200, send(post(input.toString(), token)));
        assertEquals(1, count(run.runId().toString()));
        assertFalse(orphans().contains(evidence.key()));
    }

    @Test void acknowledgmentRequiresSynchronousCommitEvenWithAsynchronousSessionDefault() throws Exception {
        var run = run();
        String name = "durable_it_" + run.runId().toString().replace("-", "");
        assertEquals("off", db.sql("SHOW synchronous_commit").query(String.class).single());
        db.sql("""
                CREATE FUNCTION %s() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF current_setting('synchronous_commit') <> 'on' THEN
                        RAISE EXCEPTION 'snapshot must be committed synchronously';
                    END IF;
                    RETURN NEW;
                END
                $$
                """.formatted(name)).update();
        try {
            db.sql("""
                    CREATE CONSTRAINT TRIGGER %s AFTER INSERT ON snapshot_observation
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.run_id = '%s'::uuid)
                    EXECUTE FUNCTION %s()
                    """.formatted(name, run.runId(), name)).update();
            assertStatus(200, send(post(snapshot(run, 0, TIME, evidence(), true).toString(), token)));
            assertEquals(1, count(run.runId().toString()));
            assertEquals("off", db.sql("SHOW synchronous_commit").query(String.class).single());
        } finally {
            db.sql("DROP TRIGGER IF EXISTS " + name + " ON snapshot_observation").update();
            db.sql("DROP FUNCTION " + name + "()").update();
        }
    }

    @Test void missingObjectBucketReturnsNoAcknowledgmentOrMetadata() throws Exception {
        var run = run();
        var evidence = evidence();
        try (var failing = new SpringApplicationBuilder(SnapshotServiceApplication.class).run("--server.port=0",
                "--snapshot.s3.bucket=absent-" + UUID.randomUUID())) {
            int port = ((WebServerApplicationContext) failing).getWebServer().getPort();
            var body = snapshot(run, 0, TIME, evidence, true).toString();
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + API))
                    .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
            assertStatus(503, send(request));
        }
        assertEquals(0, count(run.runId().toString()));
    }

    @Test void baselineUsesExactScopeStrictTimeAndDeterministicTieBreakAndDownloadIsInert() throws Exception {
        var run = run();
        var html = evidence();
        assertStatus(200, send(post(snapshot(run, 0, TIME.minusNanos(1), html, true).toString(), token)));
        assertStatus(200, send(post(snapshot(run, 1, TIME, html, true).toString(), token)));
        assertStatus(200, send(post(snapshot(run, 2, TIME, html, true).toString(), token)));
        assertStatus(200, send(post(snapshot(run, 3, TIME.plusNanos(1), html, false).toString(), token)));
        var other = new RunIdentity(run().runId(), run.bankId(), run.scriptVersion(), run.artifactRevision(), "f".repeat(64));
        assertStatus(200, send(post(snapshot(other, 0, TIME.plusNanos(1), html, true).toString(), token)));
        assertEquals(0, baseline(run, TIME).get("observationNo").asInt());
        assertEquals(2, baseline(run, TIME.plusNanos(3)).get("observationNo").asInt());
        var response = send(request("/" + run.runId() + "/2/html").GET().build());
        assertStatus(200, response);
        assertEquals(html.html(), response.body());
        assertEquals("application/octet-stream", response.headers().firstValue("Content-Type").orElseThrow());
        assertTrue(response.headers().firstValue("Content-Disposition").orElseThrow().startsWith("attachment;"));
        assertEquals("nosniff", response.headers().firstValue("X-Content-Type-Options").orElseThrow());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        var sameBank = new RunIdentity(run().runId(), run.bankId(), run.scriptVersion(), run.artifactRevision(),
                run.artifactDigest());
        assertStatus(200, send(post(snapshot(sameBank, 0, TIME, html, true).toString(), token)));
        String latestRun = List.of(run.runId().toString(), sameBank.runId().toString()).stream().max(String::compareTo)
                .orElseThrow();
        assertEquals(latestRun, baseline(run, TIME.plusNanos(3)).get("run").get("runId").asString());
    }

    @Test void requiresAuthenticationForIngestBaselinesDownloadsAndOrphanReports() throws Exception {
        for (String path : List.of("/baseline", "/orphans", "/" + UUID.randomUUID() + "/0/html")) {
            assertStatus(401, send(HttpRequest.newBuilder(URI.create(base + path)).GET().build()));
        }
        var run = run();
        var input = snapshot(run, 0, TIME, evidence(), true);
        assertStatus(401, send(post(input.toString(), "wrong-token")));
        assertStatus(401, send(request("").header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(input.toString())).build()));
        assertEquals(0, count(run.runId().toString()));
    }

    private List<String> orphans() throws Exception {
        var keys = new ArrayList<String>();
        String cursor = null;
        for (int page = 0; page < 40; page++) {
            String suffix = "/orphans?limit=1" + (cursor == null ? "" : "&cursor=" + encode(cursor));
            var response = send(request(suffix).GET().build());
            assertStatus(200, response);
            var body = JSON.readTree(response.body());
            for (var object : body.get("objects")) keys.add(object.get("key").asString());
            var next = body.get("nextCursor");
            if (next == null || next.isNull()) return keys;
            cursor = next.asString();
        }
        throw new AssertionError("Orphan scan did not terminate");
    }

    private JsonNode baseline(RunIdentity run, Instant before) throws Exception {
        var response = send(request("/baseline?bankId=" + run.bankId() + "&scriptVersion=" + run.scriptVersion()
                + "&artifactDigest=" + run.artifactDigest() + "&operation=LOGIN&pageRole=LOGIN_FORM&before="
                + encode(before.toString())).GET().build());
        assertStatus(200, response);
        return JSON.readTree(response.body());
    }

    private RunIdentity run() {
        UUID id = UUID.randomUUID();
        runs.add(id);
        return new RunIdentity(id, "bank-" + id.toString().substring(0, 8), "v1", "r1", "a".repeat(64));
    }

    private static ObjectNode snapshot(RunIdentity run, int no, Instant time, Evidence evidence, boolean success) {
        var input = JSON.createObjectNode();
        input.set("run", JSON.valueToTree(run));
        return input.put("observationNo", no).put("observedAt", time.toString())
                .put("operation", "LOGIN").put("pageRole", "LOGIN_FORM").put("outcome", success ? "SUCCESS" : "FAILURE")
                .put("projection", evidence.projection()).put("structuralSha256", hash("ngwi-html-structure-v1\n" + evidence.html()));
    }

    private static Evidence evidence() {
        String alias = "ngwi-alias-" + UUID.randomUUID().toString().replace("-", "");
        return new Evidence("0\tbody\t\t\t\n1\tform\t\t" + alias + "\t",
                "<body><form class=\"" + alias + "\"></form></body>");
    }

    private record Evidence(String projection, String html) {
        String key() {
            String hash = hash(html);
            return "html/v1/sha256/" + hash.substring(0, 2) + "/" + hash + ".html";
        }
    }

    private static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new AssertionError(error);
        }
    }

    private int count(String run) {
        return db.sql("SELECT count(*) FROM snapshot_observation WHERE run_id = CAST(:run AS uuid)")
                .param("run", run).query(Integer.class).single();
    }

    private boolean objectExists(String key) {
        return objects.listObjectsV2(request -> request.bucket(bucket).prefix(key)).keyCount() == 1;
    }

    private void remove(String key) {
        objects.deleteObject(request -> request.bucket(bucket).key(key));
    }

    private HttpRequest post(String body, String bearer) {
        return HttpRequest.newBuilder(base).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + bearer).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private HttpRequest.Builder request(String suffix) {
        return HttpRequest.newBuilder(URI.create(base + suffix)).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + token);
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest evidenceRequest(String path) {
        return HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + evidenceToken).GET().build();
    }

    private static void assertStatus(int expected, HttpResponse<String> response) {
        assertEquals(expected, response.statusCode(), response::body);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String required(String key) {
        String value = System.getenv(key);
        assertNotNull(value, key);
        return value;
    }
}
