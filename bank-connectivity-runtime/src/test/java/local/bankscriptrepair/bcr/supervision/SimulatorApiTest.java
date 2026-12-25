package local.bankscriptrepair.bcr.supervision;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Currency;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.BankSnapshot;
import local.bankscriptrepair.bankscript.api.FailureReason;
import local.bankscriptrepair.bcr.BankConnectivityRuntimeApplication;
import local.bankscriptrepair.bcr.execution.ExecutionJson;
import local.bankscriptrepair.bcr.execution.RunStatus;
import local.bankscriptrepair.bcr.registry.BankScriptRegistry;
import local.bankscriptrepair.bcr.worker.protocol.WorkerProtocol;
import local.bankscriptrepair.bcr.worker.protocol.WorkerResult;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(classes = {BankConnectivityRuntimeApplication.class, SimulatorApiTest.TestWorker.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SimulatorApiTest {
    private static final String REQUEST = "{\"bankId\":\"mock-bank\"}";
    private static final String DIGEST = "0".repeat(64);
    private static final String SECRET = "synthetic-password-marker";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir static Path root;
    @LocalServerPort int port;
    @Autowired TestEngine engine;

    @BeforeAll
    static void setUpCatalog() throws IOException {
        Files.createDirectories(root.resolve("bundles/bundle"));
        Files.writeString(root.resolve("catalog.json"), """
                {"banks":[{"bankId":"mock-bank","defaultVersion":"v2","scripts":[
                {"scriptVersion":"v1","implementationClass":"bank.Script","artifactRevision":"r1",
                 "bundleLocation":"bundle","artifactDigest":"%s"},
                {"scriptVersion":"v2","implementationClass":"bank.Script","artifactRevision":"r2",
                 "bundleLocation":"bundle","artifactDigest":"%s"}]}]}
                """.formatted(DIGEST, DIGEST));
    }

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry config) {
        config.add("bcr.catalog-path", () -> root.resolve("catalog.json").toString());
        config.add("bcr.artifact-root", () -> root.resolve("bundles").toString());
        config.add("bcr.banks.mock-bank.base-uri", () -> "https://bank.test");
        config.add("bcr.banks.mock-bank.username", () -> "synthetic-user");
        config.add("bcr.banks.mock-bank.password", () -> SECRET);
        config.add("bcr.banks.mock-bank.launch-timeout", () -> "1s");
        config.add("bcr.banks.mock-bank.navigation-timeout", () -> "1s");
        config.add("bcr.banks.mock-bank.selector-timeout", () -> "1s");
    }

    @Test
    void listsOnlyPublicScriptMetadataInStableOrder() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(get("/api/v1/scripts"), HttpResponse.BodyHandlers.ofString());
            assertResponse(response, 200);
            var scripts = JSON.readTree(response.body());
            assertEquals(2, scripts.size());
            assertEquals("mock-bank", scripts.get(0).get("bankId").asString());
            assertEquals("v1", scripts.get(0).get("scriptVersion").asString());
            assertFalse(scripts.get(0).get("isDefault").asBoolean());
            assertTrue(scripts.get(1).get("isDefault").asBoolean());
            assertEquals("r2", scripts.get(1).get("artifactRevision").asString());
            assertEquals(DIGEST, scripts.get(1).get("artifactDigest").asString());
            assertFalse(response.body().contains("bundleLocation"));
            assertFalse(response.body().contains("implementationClass"));
        }
    }

    @Test
    void mapsCompletedRunsAndKeepsPinnedIdentity() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            engine.result = RunStatus.SUCCESS;
            assertOutcome(client, REQUEST, 200, RunStatus.SUCCESS, "v2");
            assertOutcome(client, "{\"bankId\":\"mock-bank\",\"scriptVersion\":null}", 200, RunStatus.SUCCESS, "v2");
            engine.result = RunStatus.SCRIPT_FAILURE;
            assertOutcome(client, "{\"bankId\":\"mock-bank\",\"scriptVersion\":\"v1\"}", 200,
                    RunStatus.SCRIPT_FAILURE, "v1");
            engine.result = RunStatus.TIMEOUT;
            assertOutcome(client, REQUEST, 504, RunStatus.TIMEOUT, "v2");
            engine.result = RunStatus.INFRASTRUCTURE_FAILURE;
            assertOutcome(client, REQUEST, 502, RunStatus.INFRASTRUCTURE_FAILURE, "v2");
        } finally {
            engine.result = RunStatus.SUCCESS;
        }
    }

    @Test
    void rejectsMalformedAndExtraFieldsWithoutEchoingValues() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            for (String invalid : List.of(
                    "", "null", "[]", "{}", "{\"bankId\":null}", "{\"bankId\":1}",
                    "{\"bankId\":\"mock-bank\",\"scriptVersion\":false}",
                    "{\"bankId\":\"mock-bank\",\"bankId\":\"mock-bank\"}",
                    "{\"bankId\":\"mock-bank\",\"scriptVersion\":\"v2\",\"scriptVersion\":\"v1\"}",
                    "{\"bankId\":\"mock-bank\",\"password\":\"" + SECRET + "\"}",
                    "{\"bankId\":\"mock-bank\",\"baseUri\":\"https://unexpected.test\"}",
                    REQUEST + "{}", " ".repeat(4096) + REQUEST)) {
                var response = client.send(post(HttpRequest.BodyPublishers.ofString(invalid)),
                        HttpResponse.BodyHandlers.ofString());
                assertResponse(response, 400);
                assertEquals("INVALID_RUN_REQUEST", JSON.readTree(response.body()).get("code").asString());
            }
            var invalidUtf8 = client.send(post(HttpRequest.BodyPublishers.ofByteArray(new byte[] {(byte) 0xff})),
                    HttpResponse.BodyHandlers.ofString());
            assertResponse(invalidUtf8, 400);
            for (String media : List.of("application/" + SECRET, "application/json; charset=UTF-16")) {
                var wrongType = client.send(HttpRequest.newBuilder(uri("/api/v1/runs")).header("Content-Type", media)
                        .POST(HttpRequest.BodyPublishers.ofString(REQUEST)).build(), HttpResponse.BodyHandlers.ofString());
                assertResponse(wrongType, 400);
                assertEquals("INVALID_RUN_REQUEST", JSON.readTree(wrongType.body()).get("code").asString());
            }
            var query = client.send(HttpRequest.newBuilder(uri("/api/v1/runs?password=" + SECRET))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(REQUEST)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertResponse(query, 400);
        }
    }

    @Test
    void returnsNotFoundForUnknownBankOrVersion() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            for (String missing : List.of("{\"bankId\":\"unknown\"}",
                    "{\"bankId\":\"mock-bank\",\"scriptVersion\":\"v9\"}")) {
                var response = client.send(post(HttpRequest.BodyPublishers.ofString(missing)),
                        HttpResponse.BodyHandlers.ofString());
                assertResponse(response, 404);
                assertEquals("SCRIPT_NOT_FOUND", JSON.readTree(response.body()).get("code").asString());
            }
        }
    }

    @Test
    void rejectsExcessRequestsWhileAnAdmittedRequestIsSynchronous() throws Exception {
        var block = new Block();
        engine.block = block;
        try (var client = HttpClient.newHttpClient()) {
            var pending = client.sendAsync(post(HttpRequest.BodyPublishers.ofString(REQUEST)),
                    HttpResponse.BodyHandlers.ofString());
            try {
                assertTrue(block.entered.await(4, TimeUnit.SECONDS));
                assertFalse(pending.isDone());
                var overloaded = HttpRequest.newBuilder(uri("/api/v1/runs")).header("Content-Type", "application/json")
                        .timeout(Duration.ofSeconds(2)).POST(HttpRequest.BodyPublishers.ofString(REQUEST)).build();
                var response = client.send(overloaded, HttpResponse.BodyHandlers.ofString());
                assertResponse(response, 503);
                assertEquals("CAPACITY_UNAVAILABLE", JSON.readTree(response.body()).get("code").asString());
            } finally {
                block.release.countDown();
            }
            assertResponse(pending.get(5, TimeUnit.SECONDS), 200);
            assertOutcome(client, REQUEST, 200, RunStatus.SUCCESS, "v2");
        } finally {
            engine.block = null;
        }
    }

    @Test
    void rejectsNonLocalHostsEvenWithAnEncodedApiPath() throws IOException {
        for (String path : List.of("/api/v1/scripts", "/api/%76%31/scripts")) {
            try (var socket = new Socket("127.0.0.1", port)) {
                socket.setSoTimeout(2000);
                socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: rejected.test\r\n"
                        + "Forwarded: for=127.0.0.1;host=localhost\r\nX-Forwarded-Host: localhost\r\n"
                        + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
                assertTrue(response.startsWith("HTTP/1.1 403"), response);
                assertTrue(response.toLowerCase(java.util.Locale.ROOT).contains("cache-control: no-store"));
            }
        }
    }

    private void assertOutcome(HttpClient client, String body, int status, RunStatus state, String version)
            throws Exception {
        var response = client.send(post(HttpRequest.BodyPublishers.ofString(body)), HttpResponse.BodyHandlers.ofString());
        assertResponse(response, status);
        var outcome = ExecutionJson.decodeOutcome(response.body());
        assertEquals(state, outcome.status());
        assertEquals(version, outcome.scriptVersion());
        assertEquals(DIGEST, outcome.artifactDigest());
        assertEquals(state == RunStatus.SUCCESS, outcome.snapshot() != null);
    }

    private static void assertResponse(HttpResponse<String> response, int status) {
        assertEquals(status, response.statusCode(), response::body);
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        assertFalse(response.body().contains(SECRET));
        assertFalse(response.body().contains("synthetic-user"));
    }

    private HttpRequest get(String path) {
        return HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(10)).GET().build();
    }

    private HttpRequest post(HttpRequest.BodyPublisher body) {
        return HttpRequest.newBuilder(uri("/api/v1/runs")).header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(10)).POST(body).build();
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestWorker {
        @Bean TestEngine engine() {
            return new TestEngine();
        }

        @Bean RunSupervisor supervisor(BankScriptRegistry registry, TestEngine engine) throws IOException {
            return new RunSupervisor(registry, engine, "sha256:" + DIGEST, root.resolve("journal"), 1,
                    Duration.ofSeconds(8), Duration.ofSeconds(3));
        }
    }

    private static final class Block {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
    }

    static final class TestEngine implements DockerEngine {
        private final WorkerProtocol protocol = new WorkerProtocol();
        private final ConcurrentHashMap<String, String> states = new ConcurrentHashMap<>();
        private volatile RunStatus result = RunStatus.SUCCESS;
        private volatile Block block;

        @Override public String identity(Deadline deadline) {
            return "test-engine";
        }
        @Override public void verifyImage(String image, Deadline deadline) {}

        @Override public String create(RunJournal.Entry entry, Path bundle, Deadline deadline) {
            String id = entry.run().toString().replace("-", "").repeat(2);
            states.put(id, "created");
            return id;
        }

        @Override public Optional<Container> find(RunJournal.Entry entry, Deadline deadline) {
            return Optional.ofNullable(states.get(entry.containerId()))
                    .map(state -> new Container(entry.containerId(), state, false));
        }

        @Override public byte[] exchange(String id, byte[] frame, Deadline deadline)
                throws IOException, InterruptedException, TimeoutException {
            var request = protocol.readRequest(new ByteArrayInputStream(frame));
            assertEquals(SECRET, request.config().password());
            assertEquals(URI.create("https://bank.test"), request.config().baseUri());
            states.put(id, "running");
            var currentBlock = block;
            if (currentBlock != null) {
                currentBlock.entered.countDown();
                if (!currentBlock.release.await(5, TimeUnit.SECONDS)) {
                    throw new TimeoutException();
                }
            }
            if (result == RunStatus.TIMEOUT) throw new TimeoutException();
            states.put(id, "exited");
            var outcome = switch (result) {
                case SUCCESS -> WorkerResult.success(request,
                        new BankSnapshot(BigDecimal.ZERO, Currency.getInstance("USD"), List.of()));
                case SCRIPT_FAILURE -> WorkerResult.scriptFailure(request,
                        new BankScriptException("mock-bank", request.script().scriptVersion(), BankOperation.LOGIN,
                                "#loginForm", FailureReason.SELECTOR_MISMATCH, "/login"));
                case INFRASTRUCTURE_FAILURE -> WorkerResult.workerFailure(request,
                        WorkerResult.WorkerFailureCode.ARTIFACT_VERIFICATION_FAILED);
                default -> throw new AssertionError();
            };
            var bytes = new ByteArrayOutputStream();
            protocol.writeResult(bytes, outcome);
            return bytes.toByteArray();
        }

        @Override public void stop(String id, Deadline deadline) {
            states.put(id, "exited");
        }
        @Override public void kill(String id, Deadline deadline) {
            states.put(id, "exited");
        }
        @Override public void remove(String id, Deadline deadline) {
            states.remove(id);
        }
    }
}
