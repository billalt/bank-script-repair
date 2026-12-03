package local.bankscriptrepair.ngwi.supervision;

import java.io.IOException;
import java.math.BigDecimal;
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
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.FailureReason;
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
        return new SpringApplicationBuilder(NgwiSimulatorApplication.class).properties(Map.ofEntries(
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
                Map.entry("ngwi.banks.mock-bank.selector-timeout", "5s"))).run("--server.port=0");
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
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar)));
        Files.writeString(bundle.resolve("bundle.sha256"), digest + "  fixture.jar\n");
        registryFor(bundle, implementation);
        return bundle;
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
