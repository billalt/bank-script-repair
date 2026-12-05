package local.bankscriptrepair.ngwi.supervision;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Currency;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import com.sun.net.httpserver.HttpServer;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.FailureReason;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector;
import local.bankscriptrepair.mockbank.v1.HintSnapshotProbeScript;
import local.bankscriptrepair.mockbank.v1.MockBankV1Script;
import local.bankscriptrepair.ngwi.NgwiSimulatorApplication;
import local.bankscriptrepair.ngwi.execution.ExecutionJson;
import local.bankscriptrepair.ngwi.execution.RunOutcome;
import local.bankscriptrepair.ngwi.execution.RunStatus;
import local.bankscriptrepair.ngwi.registry.BankScriptRegistry;

import static local.bankscriptrepair.ngwi.execution.InfrastructureFailureCode.ARTIFACT_VERIFICATION_FAILED;
import static local.bankscriptrepair.ngwi.execution.InfrastructureFailureCode.WORKER_RESOURCE_EXHAUSTED;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "NGWI_DOCKER_IT_IMAGE", matches = "sha256:[0-9a-f]{64}")
class SupervisorDockerIT {
    private static final String BANK_USER = "demo_user";
    private static final String BANK_PASSWORD = "demo_password";
    private static final String RUN_REQUEST = "{\"bankId\":\"mock-bank\"}";
    private static final String V1_SCRIPT = "local.bankscriptrepair.mockbank.v1.MockBankV1Script";
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(50);
    @TempDir Path temporary;
    private RunSupervisor.Configuration settings;
    private Path bankBundle;
    private BankScriptRegistry registry;

    @BeforeEach void setup() throws Exception {
        bankBundle = Path.of(required("NGWI_DOCKER_IT_BUNDLE")).toRealPath();
        registry = registryFor(bankBundle, V1_SCRIPT);
        settings = new RunSupervisor.Configuration(Path.of(required("NGWI_DOCKER_IT_CLI")),
                Path.of(required("NGWI_DOCKER_IT_SOCKET")), Path.of(required("NGWI_DOCKER_IT_SECCOMP")),
                required("NGWI_DOCKER_IT_NETWORK"), required("NGWI_DOCKER_IT_IMAGE"), temporary.resolve("journal"),
                Duration.ofSeconds(35), Duration.ofSeconds(8));
    }

    @AfterEach void removeLeftoverTestContainers() throws Exception {
        Path scopeFile = temporary.resolve("journal/scope");
        if (Files.isRegularFile(scopeFile)) {
            var leftovers = scopeContainers(scope());
            for (String id : leftovers) {
                assertTrue(id.matches("[0-9a-f]{64}"));
                command("container", "rm", "--force", "--volumes", id);
            }
            assertTrue(leftovers.isEmpty(), "Test scope leaked containers");
        }
    }

    private ConfigurableApplicationContext startApi(Path artifactRoot, RunSupervisor.Configuration config) {
        return startApi(artifactRoot, config, false);
    }

    private ConfigurableApplicationContext startApi(Path artifactRoot, RunSupervisor.Configuration config,
                                                    boolean evidence, String... additionalProperties) {
        var builder = new SpringApplicationBuilder(NgwiSimulatorApplication.class).properties(Map.ofEntries(
                Map.entry("ngwi.catalog-path", temporary.resolve("catalog.json").toString()),
                Map.entry("ngwi.artifact-root", artifactRoot.toString()),
                Map.entry("ngwi.runtime.docker-executable", config.dockerExecutable().toString()),
                Map.entry("ngwi.runtime.docker-socket", config.dockerSocket().toString()),
                Map.entry("ngwi.runtime.seccomp-profile", config.seccompProfile().toString()),
                Map.entry("ngwi.runtime.network", config.network()),
                Map.entry("ngwi.runtime.image-id", config.imageId()),
                Map.entry("ngwi.runtime.journal-directory", config.journalDirectory().toString()),
                Map.entry("ngwi.runtime.capacity", config.capacity()),
                Map.entry("ngwi.runtime.execution-timeout", config.executionTimeout().toString()),
                Map.entry("ngwi.runtime.cleanup-timeout", config.cleanupTimeout().toString()),
                Map.entry("ngwi.runtime.resources.memory-mi-b", config.resources().memoryMiB()),
                Map.entry("ngwi.runtime.resources.cpus", config.resources().cpus()),
                Map.entry("ngwi.runtime.resources.pids", config.resources().pids()),
                Map.entry("ngwi.runtime.resources.shared-memory-mi-b", config.resources().sharedMemoryMiB()),
                Map.entry("ngwi.banks.mock-bank.base-uri", required("NGWI_DOCKER_IT_BANK_URL")),
                Map.entry("ngwi.banks.mock-bank.username", BANK_USER),
                Map.entry("ngwi.banks.mock-bank.password", BANK_PASSWORD),
                Map.entry("ngwi.banks.mock-bank.launch-timeout", "15s"),
                Map.entry("ngwi.banks.mock-bank.navigation-timeout", "15s"),
                Map.entry("ngwi.banks.mock-bank.selector-timeout", "5s")));
        if (evidence) {
            builder.properties("ngwi.runtime.evidence.enabled=true",
                    "ngwi.runtime.evidence.alias-key=" + "1".repeat(64),
                    "ngwi.runtime.evidence.trusted-selectors=loginForm,sign-in-form,accountsList,transactionsTable");
        }
        return builder.properties(additionalProperties).run("--server.port=0");
    }

    @Test void runsV1ThenReportsV2LoginFailureAndRecoversAfterRestoringV1() throws Exception {
        try (var app = startApi(bankBundle.getParent(), settings);
             var client = HttpClient.newHttpClient();
             var admin = adminClient()) {
            URI base = apiBase(app);
            try {
                setLayout(admin, "v1");
                var scripts = client.send(HttpRequest.newBuilder(base.resolve("scripts")).timeout(REQUEST_TIMEOUT)
                        .GET().build(), HttpResponse.BodyHandlers.ofString());
                assertResponse(scripts, 200);
                assertTrue(scripts.body().contains("\"scriptVersion\":\"v1\""));
                var override = client.send(runRequest(base, "{\"bankId\":\"mock-bank\",\"password\":\""
                        + BANK_PASSWORD + "\"}", REQUEST_TIMEOUT), HttpResponse.BodyHandlers.ofString());
                assertResponse(override, 400);
                assertTrue(scopeContainers(scope()).isEmpty());

                assertSnapshot(run(client, base, 200));
                assertTrue(scopeContainers(scope()).isEmpty());
                setLayout(admin, "v2");
                RunOutcome failure = run(client, base, 200);
                assertEquals(RunStatus.SCRIPT_FAILURE, failure.status());
                assertEquals(BankOperation.LOGIN, failure.scriptFailure().operation());
                assertEquals(FailureReason.SELECTOR_MISMATCH, failure.scriptFailure().failureReason());
                assertTrue(scopeContainers(scope()).isEmpty());
            } finally {
                setLayout(admin, "v1");
            }
            assertSnapshot(run(client, base, 200));
            assertTrue(scopeContainers(scope()).isEmpty());
        }
    }

    @Test void collectsSanitizedEvidenceInsidePinnedWorkerWithoutChangingRunOutcome() throws Exception {
        Path bundle = fixtureBundle(HintSnapshotProbeScript.class, true);
        try (var app = startApi(bundle.getParent(), settings);
             var client = HttpClient.newHttpClient();
             var admin = adminClient()) {
            URI base = apiBase(app);
            try {
                setLayout(admin, "v1");
                assertSnapshot(run(client, base, 200));
                setLayout(admin, "v2");
                var result = run(client, base, 200);
                assertEquals(RunStatus.SCRIPT_FAILURE, result.status(), result::toString);
                assertEquals(BankOperation.LOGIN, result.scriptFailure().operation());
                assertEquals(FailureReason.SELECTOR_MISMATCH, result.scriptFailure().failureReason());
                assertTrue(scopeContainers(scope()).isEmpty());
            } finally {
                setLayout(admin, "v1");
            }
        }
    }

    @Test void deliversSampledSuccessesAndUnsampledFailuresThroughWorkerIpc() throws Exception {
        Path bundle = fixtureBundle(HintSnapshotProbeScript.class, true);
        registryFor(bundle, V1_SCRIPT);
        try (var app = startApi(bundle.getParent(), settings, true);
             var client = HttpClient.newHttpClient();
             var admin = adminClient()) {
            var supervisor = app.getBean(RunSupervisor.class);
            URI base = apiBase(app);
            try {
                setLayout(admin, "v1");
                var request = runRequest(base, RUN_REQUEST, REQUEST_TIMEOUT);
                var first = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
                var second = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
                String scope = scope();
                await(() -> scopeContainers(scope).size() == 2 ? Boolean.TRUE : null);
                assertSnapshot(outcome(first.get(45, TimeUnit.SECONDS), 200));
                assertSnapshot(outcome(second.get(45, TimeUnit.SECONDS), 200));
                var success = supervisor.drainSnapshots();
                assertEquals(3, success.size());
                assertTrue(success.stream().allMatch(snapshot -> snapshot.outcome() == Outcome.SUCCESS));
                assertEquals(Set.of(BankOperation.LOGIN, BankOperation.GET_ACCOUNTS, BankOperation.GET_TRANSACTIONS),
                        Set.copyOf(success.stream().map(snapshot -> snapshot.operation()).toList()));
                assertTrue(success.stream().anyMatch(snapshot -> snapshot.operation() == BankOperation.LOGIN
                        && snapshot.sanitizedHtml().contains("loginForm")));
                assertSnapshot(run(client, base, 200));
                assertTrue(supervisor.drainSnapshots().isEmpty());
                setLayout(admin, "v2");
                var result = run(client, base, 200);
                assertEquals(RunStatus.SCRIPT_FAILURE, result.status());
                assertEquals(FailureReason.SELECTOR_MISMATCH, result.scriptFailure().failureReason());
                var failure = supervisor.drainSnapshots();
                assertEquals(1, failure.size());
                assertEquals(Outcome.FAILURE, failure.getFirst().outcome());
                assertTrue(failure.getFirst().sanitizedHtml().contains("sign-in-form"));
                assertTrue(scopeContainers(scope()).isEmpty());
            } finally {
                setLayout(admin, "v1");
            }
        }
    }

    @Test void deliversFailureEvidenceDuringRedisOutageWithUnchangedRestResults() throws Exception {
        Path bundle = fixtureBundle(HintSnapshotProbeScript.class, true);
        registryFor(bundle, V1_SCRIPT);
        // The socket accepts TCP handshakes but no Redis commands receive a reply.
        try (var redisOutage = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
             var app = startApi(bundle.getParent(), settings, true, "ngwi.runtime.evidence.sampler=redis",
                     "ngwi.runtime.evidence.redis.port=" + redisOutage.getLocalPort());
             var client = HttpClient.newHttpClient();
             var admin = adminClient()) {
            var supervisor = app.getBean(RunSupervisor.class);
            URI base = apiBase(app);
            try {
                setLayout(admin, "v1");
                assertSnapshot(run(client, base, 200));
                assertTrue(supervisor.drainSnapshots().isEmpty());

                setLayout(admin, "v2");
                var result = run(client, base, 200);
                assertEquals(RunStatus.SCRIPT_FAILURE, result.status());
                assertEquals(BankOperation.LOGIN, result.scriptFailure().operation());
                assertEquals(FailureReason.SELECTOR_MISMATCH, result.scriptFailure().failureReason());
                var evidence = supervisor.drainSnapshots();
                assertEquals(1, evidence.size());
                assertEquals(Outcome.FAILURE, evidence.getFirst().outcome());
                assertTrue(evidence.getFirst().sanitizedHtml().contains("sign-in-form"));
                assertTrue(scopeContainers(scope()).isEmpty());
            } finally {
                setLayout(admin, "v1");
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "NGWI_STORAGE_IT_ENDPOINT", matches = "http://127\\.0\\.0\\.1:.*")
    void storesSnapshotsThroughRealWorkerDuringStorageAndRedisOutages() throws Exception {
        Path bundle = fixtureBundle(HintSnapshotProbeScript.class, true);
        registryFor(bundle, V1_SCRIPT);
        URI store = URI.create(required("NGWI_STORAGE_IT_ENDPOINT"));
        String token = required("SNAPSHOT_API_TOKEN");
        Path spool = temporary.resolve("snapshot-spool");
        var online = new AtomicBoolean();
        var lostReply = new AtomicBoolean();
        try (var browser = HttpClient.newHttpClient(); var admin = adminClient();
             var proxyThreads = Executors.newVirtualThreadPerTaskExecutor();
             var redisOutage = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            var proxy = HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 8);
            proxy.setExecutor(proxyThreads);
            proxy.createContext(store.getPath(), exchange -> {
                try (exchange) {
                    byte[] payload = exchange.getRequestBody().readNBytes(SnapshotSpool.MAX_PAYLOAD + 1);
                    if (!online.get()) {
                        exchange.sendResponseHeaders(503, -1);
                        return;
                    }
                    var post = HttpRequest.newBuilder(store).timeout(Duration.ofSeconds(6))
                            .header("Content-Type", "application/json").header("Authorization", "Bearer " + token)
                            .POST(HttpRequest.BodyPublishers.ofByteArray(payload)).build();
                    var reply = browser.send(post, HttpResponse.BodyHandlers.ofByteArray());
                    if (reply.statusCode() == 200 && lostReply.compareAndSet(false, true)) return;
                    exchange.sendResponseHeaders(reply.statusCode(), reply.body().length);
                    exchange.getResponseBody().write(reply.body());
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            });
            proxy.start();
            URI proxyEndpoint = URI.create("http://127.0.0.1:" + proxy.getAddress().getPort() + store.getPath());
            int redisPort = Integer.parseInt(System.getenv().getOrDefault("NGWI_STORAGE_IT_REDIS_PORT", "6380"));
            var redis = RedisClient.create(RedisURI.Builder.redis("127.0.0.1", redisPort)
                    .withTimeout(Duration.ofSeconds(2)).build());
            try (var monitor = redis.connect();
                 var app = storageApi(bundle, spool, proxyEndpoint, token, redisPort)) {
                setLayout(admin, "v1");
                var success = run(browser, apiBase(app), 200);
                assertSnapshot(success);
                assertTrue(app.getBean(RunSupervisor.class).drainSnapshots().isEmpty());
                await(() -> countSpoolFiles(spool) == 3 ? Boolean.TRUE : null);
                var sampler = app.getBean(RedisSnapshotSampler.class);
                var keys = List.of(BankOperation.LOGIN, BankOperation.GET_ACCOUNTS, BankOperation.GET_TRANSACTIONS)
                        .stream().map(operation -> sampler.redisKey(new SnapshotSampler.Key(success.bankId(),
                                success.scriptVersion(), success.artifactDigest(), operation))).toList();
                try {
                    for (String key : keys) assertTrue(monitor.sync().get(key).startsWith("pending:"));
                    assertEquals(404, storedHtml(browser, store, token, success.runId(), 0).statusCode());
                    online.set(true);
                    await(() -> countSpoolFiles(spool) == 0 ? Boolean.TRUE : null);
                    assertTrue(lostReply.get());
                    for (String key : keys) assertEquals("delivered", monitor.sync().get(key));
                    for (int i = 0; i < 3; i++) {
                        var stored = storedHtml(browser, store, token, success.runId(), i);
                        assertEquals(200, stored.statusCode());
                        assertNoCredentials(stored.body());
                    }
                    assertTrue(scopeContainers(scope()).isEmpty());
                } finally {
                    monitor.sync().del(keys.toArray(String[]::new));
                }
            } finally {
                redis.shutdown();
                proxy.stop(0);
                setLayout(admin, "v1");
            }
            try (var app = storageApi(bundle, spool, store, token, redisOutage.getLocalPort())) {
                try {
                    setLayout(admin, "v2");
                    var failure = run(browser, apiBase(app), 200);
                    assertEquals(RunStatus.SCRIPT_FAILURE, failure.status());
                    assertEquals(FailureReason.SELECTOR_MISMATCH, failure.scriptFailure().failureReason());
                    var stored = await(() -> {
                        var reply = storedHtml(browser, store, token, failure.runId(), 0);
                        return reply.statusCode() == 200 ? reply : null;
                    });
                    assertTrue(stored.body().contains("sign-in-form"));
                    assertNoCredentials(stored.body());
                    assertTrue(scopeContainers(scope()).isEmpty());
                } finally {
                    setLayout(admin, "v1");
                }
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "NGWI_STORAGE_IT_ENDPOINT", matches = "http://127[.]0[.]0[.]1:.*")
    @EnabledIfSystemProperty(named = "ngwi.kafka.worker.it.bootstrap", matches = ".+")
    void workerKafkaSpoolSurvivesRestartAndStorageReceiptFinalizesRedis() throws Exception {
        Path bundle = fixtureBundle(HintSnapshotProbeScript.class, true);
        registryFor(bundle, V1_SCRIPT);
        URI store = URI.create(required("NGWI_STORAGE_IT_ENDPOINT"));
        String token = required("SNAPSHOT_API_TOKEN");
        int port = Integer.getInteger("ngwi.redis.it.port", 6380);
        Path spool = temporary.resolve("kafka-spool");
        String namespace = "kafka-it-" + UUID.randomUUID();
        var redis = RedisClient.create(RedisURI.Builder.redis("127.0.0.1", port)
                .withTimeout(Duration.ofSeconds(2)).build());
        try (var browser = HttpClient.newHttpClient(); var admin = adminClient(); var monitor = redis.connect();
             var absent = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
            RunOutcome success;
            RunOutcome failure;
            List<String> keys;
            try (var app = kafkaApi(bundle, spool, namespace, port, "127.0.0.1:" + absent.getLocalPort())) {
                setLayout(admin, "v1");
                success = run(browser, apiBase(app), 200);
                assertSnapshot(success);
                var sampler = app.getBean(RedisSnapshotSampler.class);
                keys = List.of(BankOperation.LOGIN, BankOperation.GET_ACCOUNTS, BankOperation.GET_TRANSACTIONS)
                        .stream().map(operation -> sampler.redisKey(new SnapshotSampler.Key(success.bankId(),
                                success.scriptVersion(), success.artifactDigest(), operation))).toList();
                setLayout(admin, "v2");
                failure = run(browser, apiBase(app), 200);
                assertEquals(RunStatus.SCRIPT_FAILURE, failure.status());
                assertEquals(FailureReason.SELECTOR_MISMATCH, failure.scriptFailure().failureReason());
                await(() -> Files.isDirectory(spool) && countSpoolFiles(spool) == 4 ? Boolean.TRUE : null);
                for (String key : keys) assertTrue(monitor.sync().get(key).startsWith("pending:"));
                assertEquals(404, storedHtml(browser, store, token, failure.runId(), 0).statusCode());
            }
            try (var app = kafkaApi(bundle, spool, namespace, port, System.getProperty("ngwi.kafka.worker.it.bootstrap"))) {
                var metrics = app.getBean(io.micrometer.core.instrument.MeterRegistry.class);
                assertEquals(0, metrics.get("ngwi.snapshot.kafka.queue.depth").gauge().value());
                assertEquals(0, metrics.get("ngwi.snapshot.kafka.dropped").functionCounter().count());
                assertNotNull(metrics.get("ngwi.snapshot.kafka.unconfirmed").functionCounter());
                await(() -> countSpoolFiles(spool) == 0 ? Boolean.TRUE : null);
                await(() -> keys.stream().allMatch(key -> "delivered".equals(monitor.sync().get(key)))
                        ? Boolean.TRUE : null);
                for (int i = 0; i < 3; i++) {
                    var stored = storedHtml(browser, store, token, success.runId(), i);
                    assertEquals(200, stored.statusCode());
                    assertNoCredentials(stored.body());
                }
                var stored = await(() -> {
                    var response = storedHtml(browser, store, token, failure.runId(), 0);
                    return response.statusCode() == 200 ? response : null;
                });
                assertTrue(stored.body().contains("sign-in-form"));
                assertNoCredentials(stored.body());
            } finally {
                monitor.sync().del(keys.toArray(String[]::new));
            }
        } finally {
            try (var admin = adminClient()) {
                setLayout(admin, "v1");
            }
            redis.shutdown();
        }
    }

    private ConfigurableApplicationContext kafkaApi(Path bundle, Path spool, String namespace, int redisPort,
                                                      String bootstrap) {
        return startApi(bundle.getParent(), settings, true, "ngwi.runtime.evidence.sampler=redis",
                "ngwi.runtime.evidence.redis.namespace=" + namespace, "ngwi.runtime.evidence.redis.port=" + redisPort,
                "ngwi.runtime.evidence.redis.command-timeout=150ms", "ngwi.runtime.evidence.delivery=kafka",
                "ngwi.runtime.evidence.kafka.bootstrap-servers=" + bootstrap,
                "ngwi.runtime.evidence.kafka.receipt-group=" + namespace,
                "ngwi.runtime.evidence.kafka.delivery-timeout=2s",
                "ngwi.runtime.evidence.kafka.spool.directory=" + spool);
    }

    private ConfigurableApplicationContext storageApi(Path bundle, Path spool, URI endpoint, String token, int port) {
        return startApi(bundle.getParent(), settings, true, "ngwi.runtime.evidence.sampler=redis",
                "ngwi.runtime.evidence.redis.namespace=storage-it-" + UUID.randomUUID(),
                "ngwi.runtime.evidence.redis.port=" + port,
                "ngwi.runtime.evidence.redis.command-timeout=150ms",
                "ngwi.runtime.evidence.delivery=storage", "ngwi.runtime.evidence.storage.directory=" + spool,
                "ngwi.runtime.evidence.storage.endpoint=" + endpoint, "ngwi.runtime.evidence.storage.token=" + token);
    }

    private static long countSpoolFiles(Path directory) throws IOException {
        try (var files = Files.list(directory)) {
            return files.filter(path -> path.getFileName().toString().endsWith(".json")).count();
        }
    }

    private static HttpResponse<String> storedHtml(HttpClient client, URI store, String token, UUID run, int number)
            throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create(store + "/" + run + "/" + number + "/html"))
                .timeout(Duration.ofSeconds(4)).header("Authorization", "Bearer " + token).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private BankScriptRegistry registryFor(Path bundle, String implementationClass) throws Exception {
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(Files.readAllBytes(bundle.resolve("bundle.sha256"))));
        Path catalog = Files.writeString(temporary.resolve("catalog.json"), """
                {"banks":[{"bankId":"mock-bank","defaultVersion":"v1","scripts":[{
                "scriptVersion":"v1","implementationClass":"%s",
                "artifactRevision":"integration","bundleLocation":"%s","artifactDigest":"%s"}]}]}
                """.formatted(implementationClass, bundle.getFileName(), digest));
        return new BankScriptRegistry(catalog, bundle.getParent());
    }

    @Test void concurrentSandboxedWorkersReturnSnapshotsAndRemoveTheirContainers() throws Exception {
        try (var app = startApi(bankBundle.getParent(), settings);
             var client = HttpClient.newHttpClient()) {
            URI base = apiBase(app);
            var first = client.sendAsync(runRequest(base, RUN_REQUEST, REQUEST_TIMEOUT), HttpResponse.BodyHandlers.ofString());
            var second = client.sendAsync(runRequest(base, "{\"bankId\":\"mock-bank\",\"scriptVersion\":\"v1\"}",
                    REQUEST_TIMEOUT), HttpResponse.BodyHandlers.ofString());
            String scope = scope();
            List<String> containers = await(() -> {
                var observed = scopeContainers(scope);
                return observed.size() == 2 ? observed : null;
            });
            for (String id : containers) {
                String inspect = command("container", "inspect", id);
                assertNoCredentials(inspect);
                assertEquals("1001:1001 private none false", command("container", "inspect", "--format",
                        "{{.Config.User}} {{.HostConfig.IpcMode}} {{.HostConfig.LogConfig.Type}} {{.HostConfig.Privileged}}", id));
                assertEquals("1610612736 1610612736 2000000000 256 134217728",
                        command("container", "inspect", "--format", "{{.HostConfig.Memory}} {{.HostConfig.MemorySwap}} "
                                + "{{.HostConfig.NanoCpus}} {{.HostConfig.PidsLimit}} {{.HostConfig.ShmSize}}", id));
                await(() -> sandboxed(id) ? Boolean.TRUE : null);
            }
            var a = outcome(first.get(45, TimeUnit.SECONDS), 200);
            var b = outcome(second.get(45, TimeUnit.SECONDS), 200);
            assertSnapshot(a);
            assertSnapshot(b);
            assertNotEquals(a.runId(), b.runId());
            assertTrue(scopeContainers(scope).isEmpty());
            assertSnapshot(run(client, base, 200));
            assertTrue(scopeContainers(scope).isEmpty());
        }
    }

    @Test void dockerOomReturnsResourceFailureAndRemovesTheContainer() throws Exception {
        Path bundle = fixtureBundle(MemoryExhaustionScript.class);
        var limited = new RunSupervisor.Configuration(settings.dockerExecutable(), settings.dockerSocket(),
                settings.seccompProfile(), settings.network(), settings.imageId(), settings.journalDirectory(),
                1, settings.executionTimeout(), settings.cleanupTimeout(),
                new RunSupervisor.ResourceLimits(192, new BigDecimal("1.5"), 96, 32));
        try (var app = startApi(bundle.getParent(), limited);
             var client = HttpClient.newHttpClient()) {
            var result = run(client, apiBase(app), 502);
            assertEquals(RunStatus.INFRASTRUCTURE_FAILURE, result.status());
            assertEquals(WORKER_RESOURCE_EXHAUSTED, result.infrastructureFailure(), result::toString);
            assertTrue(scopeContainers(scope()).isEmpty());
        }
    }

    @Test void workerRejectsTamperedArtifactAndRestReturnsBadGateway() throws Exception {
        Path bundle = fixtureBundle(DeadlineScript.class);
        Files.writeString(bundle.resolve("fixture.jar"), "tampered after publication");
        try (var app = startApi(bundle.getParent(), settings);
             var client = HttpClient.newHttpClient()) {
            var result = run(client, apiBase(app), 502);
            assertEquals(RunStatus.INFRASTRUCTURE_FAILURE, result.status());
            assertEquals(ARTIFACT_VERIFICATION_FAILED, result.infrastructureFailure());
            assertTrue(scopeContainers(scope()).isEmpty());
        }
    }

    @Test void concurrentDeadlinesRejectExcessRequestsAndReopenAdmissionAfterCleanup() throws Exception {
        Path bundle = fixtureBundle(DeadlineScript.class);
        var limited = new RunSupervisor.Configuration(settings.dockerExecutable(), settings.dockerSocket(),
                settings.seccompProfile(), settings.network(), settings.imageId(), settings.journalDirectory(),
                2, Duration.ofSeconds(15), settings.cleanupTimeout());
        try (var app = startApi(bundle.getParent(), limited);
             var client = HttpClient.newHttpClient()) {
            URI base = apiBase(app);
            String scope = scope();
            var request = runRequest(base, RUN_REQUEST, REQUEST_TIMEOUT);
            var first = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            var second = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            await(() -> {
                var ids = scopeContainers(scope);
                if (ids.size() != 2) return null;
                for (String id : ids) {
                    if (unchecked("exec", id, "test", "-f", DeadlineScript.READY_FILE).exit() != 0) return null;
                }
                return ids;
            });
            var rejected = client.send(runRequest(base, RUN_REQUEST, Duration.ofSeconds(1)),
                    HttpResponse.BodyHandlers.ofString());
            assertResponse(rejected, 503);
            assertEquals("{\"code\":\"CAPACITY_UNAVAILABLE\"}", rejected.body());
            assertFalse(first.isDone());
            assertFalse(second.isDone());

            var a = outcome(first.get(25, TimeUnit.SECONDS), 504);
            var b = outcome(second.get(25, TimeUnit.SECONDS), 504);
            assertEquals(RunStatus.TIMEOUT, a.status());
            assertEquals(RunStatus.TIMEOUT, b.status());
            assertNotEquals(a.runId(), b.runId());
            assertTrue(scopeContainers(scope).isEmpty());
            // Admission precedes registry resolution, so 404 proves a slot became available again.
            var next = client.send(runRequest(base, "{\"bankId\":\"unknown\"}", REQUEST_TIMEOUT),
                    HttpResponse.BodyHandlers.ofString());
            assertResponse(next, 404);
        }
    }

    @Test void applicationShutdownInterruptsAnAdmittedHttpRunBeforeGracefulDrain() throws Exception {
        Path bundle = fixtureBundle(DeadlineScript.class);
        try (var app = startApi(bundle.getParent(), settings);
             var client = HttpClient.newHttpClient()) {
            String scope = scope();
            var pending = client.sendAsync(runRequest(apiBase(app), RUN_REQUEST, REQUEST_TIMEOUT),
                    HttpResponse.BodyHandlers.ofString());
            await(() -> {
                for (String id : scopeContainers(scope)) {
                    if (unchecked("exec", id, "test", "-f", DeadlineScript.READY_FILE).exit() == 0) return id;
                }
                return null;
            });
            assertTimeout(Duration.ofSeconds(12), app::close);
            var outcome = outcome(pending.get(5, TimeUnit.SECONDS), 502);
            assertEquals(RunStatus.INFRASTRUCTURE_FAILURE, outcome.status());
            assertTrue(scopeContainers(scope).isEmpty());
        }
    }

    private Path fixtureBundle(Class<?> script) throws Exception {
        return fixtureBundle(script, false);
    }

    private Path fixtureBundle(Class<?> script, boolean includeMockBank) throws Exception {
        Path bundle = Files.createDirectory(temporary.resolve("fixture"));
        String implementation = script.getName();
        String classFile = implementation.replace('.', '/') + ".class";
        Path jar = bundle.resolve("fixture.jar");
        try (var archive = new JarOutputStream(Files.newOutputStream(jar));
             var contents = script.getResourceAsStream("/" + classFile)) {
            archive.putNextEntry(new JarEntry(classFile));
            contents.transferTo(archive);
            archive.closeEntry();
        }
        if (includeMockBank) {
            Path mockBankJar = moduleJar(MockBankV1Script.class);
            Path sdkJar = moduleJar(HtmlSnapshotCollector.class);
            try (var paths = Files.walk(bankBundle)) {
                for (Path dependency : paths.filter(path -> path.getFileName().toString().endsWith(".jar")).toList()) {
                    if (!dependency.getFileName().equals(mockBankJar.getFileName())
                            && !dependency.getFileName().equals(sdkJar.getFileName())) {
                        Files.copy(dependency, bundle.resolve(dependency.getFileName()));
                    }
                }
            }
            Files.copy(mockBankJar, bundle.resolve(mockBankJar.getFileName()));
            Files.copy(sdkJar, bundle.resolve(sdkJar.getFileName()));
        }
        var manifest = new StringBuilder();
        try (var paths = Files.list(bundle)) {
            for (var entry : paths.sorted().toList()) {
                var digest = MessageDigest.getInstance("SHA-256");
                try (var data = new java.security.DigestInputStream(Files.newInputStream(entry), digest)) {
                    data.transferTo(java.io.OutputStream.nullOutputStream());
                }
                manifest.append(HexFormat.of().formatHex(digest.digest())).append("  ")
                        .append(entry.getFileName()).append('\n');
            }
        }
        Files.writeString(bundle.resolve("bundle.sha256"), manifest);
        registryFor(bundle, implementation);
        return bundle;
    }

    private static Path moduleJar(Class<?> type) throws Exception {
        Path jar = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
        assertTrue(Files.isRegularFile(jar), "Run the Docker acceptance profile via Maven verify");
        return jar;
    }

    @Test void recoveryRemovesDetachedTermResistantDescendantsAndPreservesUnrelatedContainer() throws Exception {
        Path evidence = Files.createDirectory(temporary.resolve("evidence"));
        Files.setPosixFilePermissions(evidence, PosixFilePermissions.fromString("rwxrwxrwx"));
        String unrelated = command("container", "run", "-d", "--init", "--network", "none", "--ipc", "private",
                "--user", "1001:1001", "--cap-drop", "ALL", "--entrypoint", "/bin/sleep", settings.imageId(), "45");
        String target = null;
        String volume = null;
        try {
            try (var journal = new RunJournal(settings.journalDirectory())) {
                var intent = journal.intent(UUID.randomUUID(), command("info", "--format", "{{.ID}}"), settings.imageId());
                journal.write(intent);
                target = command("container", "create", "--name", intent.name(), "--label",
                        "local.ngwi.isolation.run=" + intent.label(), "--init", "--ipc", "private", "--network", "none",
                        "--user", "1001:1001", "--cap-drop", "ALL", "--entrypoint", "/bin/sh", "--mount",
                        "type=bind,src=" + evidence.toRealPath() + ",dst=/evidence",
                        "--volume", "/anonymous-test", settings.imageId(), "-c", """
                        trap '' TERM
                        setsid sh -c 'trap "" TERM; echo "$$" > /evidence/pid;
                            while :; do echo alive >> /evidence/heartbeat; sleep 0.1; done' &
                        wait
                        """);
                volume = command("container", "inspect", "--format",
                        "{{range .Mounts}}{{if eq .Destination \"/anonymous-test\"}}{{.Name}}{{end}}{{end}}", target);
                assertTrue(volume.matches("[0-9a-f]{64}"));
                journal.write(intent.identified(target));
                command("container", "start", target);
            }
            String pid = await(() -> Files.exists(evidence.resolve("heartbeat"))
                    ? Files.readString(evidence.resolve("pid")).strip() : null);
            String dimensions = command("exec", target, "ps", "-o", "pid=,pgid=,sid=", "-p", pid);
            assertEquals(List.of(pid, pid, pid), List.of(dimensions.split("\\s+")));
            assertNotEquals(command("exec", target, "readlink", "/proc/1/ns/pid"),
                    command("exec", unrelated, "readlink", "/proc/1/ns/pid"));
            assertNotEquals(command("exec", target, "readlink", "/proc/1/ns/ipc"),
                    command("exec", unrelated, "readlink", "/proc/1/ns/ipc"));
            try (var ignored = new RunSupervisor(registry, settings)) {
                assertFalse(command("container", "ls", "-aq", "--no-trunc").lines().toList().contains(target));
                assertFalse(command("volume", "ls", "-q").lines().toList().contains(volume));
                long stopped = Files.size(evidence.resolve("heartbeat"));
                Thread.sleep(300);
                assertEquals(stopped, Files.size(evidence.resolve("heartbeat")));
                assertEquals("running", command("container", "inspect", "--format", "{{.State.Status}}", unrelated));
            }
        } finally {
            if (target != null) {
                unchecked("container", "rm", "--force", "--volumes", target);
            }
            if (volume != null && volume.matches("[0-9a-f]{64}")) {
                unchecked("volume", "rm", volume);
            }
            unchecked("container", "rm", "--force", unrelated);
        }
    }

    private static HttpClient adminClient() throws Exception {
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5));
        String ca = System.getenv("NGWI_DOCKER_IT_BANK_CA");
        if (ca != null) {
            var store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            try (var input = Files.newInputStream(Path.of(ca))) {
                store.setCertificateEntry("mock-bank", CertificateFactory.getInstance("X.509").generateCertificate(input));
            }
            var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            var tls = SSLContext.getInstance("TLS");
            tls.init(null, trust.getTrustManagers(), null);
            client.sslContext(tls);
        }
        return client.build();
    }

    private static void setLayout(HttpClient client, String version) throws Exception {
        URI admin = URI.create(required("NGWI_DOCKER_IT_BANK_ADMIN_URL"));
        assertTrue(List.of("localhost", "127.0.0.1", "[::1]").contains(admin.getHost()),
                "Mock Bank layout administration must be on loopback");
        String body = "{\"version\":\"" + version + "\"}";
        var request = HttpRequest.newBuilder(admin.resolve("/admin/layout")).timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json").PUT(HttpRequest.BodyPublishers.ofString(body)).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertResponse(response, 200);
        assertEquals(body, response.body());
    }

    private static URI apiBase(ConfigurableApplicationContext app) {
        int port = ((WebServerApplicationContext) app).getWebServer().getPort();
        return URI.create("http://127.0.0.1:" + port + "/api/v1/");
    }

    private static HttpRequest runRequest(URI base, String body, Duration timeout) {
        return HttpRequest.newBuilder(base.resolve("runs")).header("Content-Type", "application/json").timeout(timeout)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private static RunOutcome run(HttpClient client, URI base, int status) throws Exception {
        return outcome(client.send(runRequest(base, RUN_REQUEST, REQUEST_TIMEOUT), HttpResponse.BodyHandlers.ofString()),
                status);
    }

    private static RunOutcome outcome(HttpResponse<String> response, int status) {
        assertResponse(response, status);
        return ExecutionJson.decodeOutcome(response.body());
    }

    private static void assertResponse(HttpResponse<String> response, int status) {
        assertNoCredentials(response.body());
        assertEquals(status, response.statusCode(), response::body);
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
    }

    private static void assertNoCredentials(String text) {
        assertFalse(text.contains(BANK_USER) || text.contains(BANK_PASSWORD), "Synthetic credentials were exposed");
    }

    private static void assertSnapshot(RunOutcome outcome) {
        assertEquals(RunStatus.SUCCESS, outcome.status(), outcome::toString);
        var snapshot = outcome.snapshot();
        assertEquals(new BigDecimal("32950.50"), snapshot.totalBalance());
        assertEquals(Currency.getInstance("USD"), snapshot.currency());
        assertEquals(2, snapshot.accounts().size());
        assertEquals(10, snapshot.accounts().stream().mapToInt(account -> account.transactions().size()).sum());
    }

    private String scope() throws IOException {
        return UUID.fromString(Files.readString(settings.journalDirectory().resolve("scope")).strip()).toString();
    }

    private List<String> scopeContainers(String scope) throws Exception {
        return command("container", "ls", "-aq", "--no-trunc", "--filter",
                "name=^/ngwi-" + scope + "-").lines().filter(line -> !line.isBlank()).toList();
    }

    private boolean sandboxed(String id) throws Exception {
        var sample = unchecked("exec", id, "sh", "-c", """
                test "$(id -u)" = 1001 || exit 2
                if chroot / /bin/true 2>/dev/null; then exit 2; fi
                baseline=$(awk '$1 == "Seccomp_filters:" {print $2}' /proc/self/status)
                test -n "$baseline" || exit 2
                for p in /proc/[0-9]*; do
                    cmd=$(tr '\\000' ' ' < "$p/cmdline" 2>/dev/null) || continue
                    case "$cmd" in
                        /ms-playwright/*chrome-headless-shell*--type=renderer*)
                            grep -Eq '^Uid:[[:space:]]+1001[[:space:]]' "$p/status" &&
                            grep -Eq '^NoNewPrivs:[[:space:]]+1$' "$p/status" &&
                            grep -Eq '^Seccomp:[[:space:]]+2$' "$p/status" &&
                            grep -Eq '^CapEff:[[:space:]]+0+$' "$p/status" &&
                            filters=$(awk '$1 == "Seccomp_filters:" {print $2}' "$p/status") &&
                            test "$filters" -gt "$baseline" && exit 0;;
                    esac
                done
                exit 1
                """);
        return sample.exit() == 0;
    }

    private String command(String... arguments) throws Exception {
        var result = unchecked(arguments);
        assertEquals(0, result.exit(), "Docker test command failed: " + arguments[0]);
        return result.output();
    }

    private CommandResult unchecked(String... arguments) throws Exception {
        var args = new ArrayList<>(List.of(settings.dockerExecutable().toString(), "--host", "unix://" + settings.dockerSocket()));
        args.addAll(List.of(arguments));
        var builder = new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().remove("DOCKER_CONTEXT");
        var process = builder.start();
        try {
            var output = runAsync(() -> new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            return new CommandResult(process.exitValue(), output.get(2, TimeUnit.SECONDS).strip());
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static String required(String name) {
        String value = System.getenv(name);
        assertNotNull(value, name + " is required");
        return value;
    }

    private static <T> FutureTask<T> runAsync(Callable<T> operation) {
        var task = new FutureTask<>(operation);
        Thread.startVirtualThread(task);
        return task;
    }

    private static <T> T await(Callable<T> operation) throws Exception {
        long limit = System.nanoTime() + Duration.ofSeconds(12).toNanos();
        while (System.nanoTime() < limit) {
            T value = operation.call();
            if (value != null) return value;
            Thread.sleep(50);
        }
        return fail("Docker acceptance observation expired");
    }

    private record CommandResult(int exit, String output) {}
}
