package local.bankscriptrepair.ngwi.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.JarURLConnection;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Currency;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.sun.net.httpserver.HttpServer;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankScript;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.FailureReason;
import local.bankscriptrepair.ngwi.worker.protocol.ScriptIdentity;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerProtocol;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerRequest;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerResult;
import local.bankscriptrepair.ngwi.worker.transport.WorkerSocket;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.json.JsonMapper;

@EnabledOnOs(OS.MAC)
@EnabledIfEnvironmentVariable(named = "MOCK_BANK_IT_BASE_URL", matches = ".+")
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class WorkerExecutionIT {
    private static final URI BANK = URI.create(System.getenv().getOrDefault("MOCK_BANK_IT_BASE_URL",
            "http://127.0.0.1:8081"));
    private static final String SCRIPT_CLASS = "local.bankscriptrepair.mockbank.v1.MockBankV1Script";
    private static final String DRIVER_DIRECTORY = System.getProperty("playwright.cli.dir",
            System.getenv("PLAYWRIGHT_DRIVER_DIR"));
    private static final String USERNAME = "demo_user";
    private static final String PASSWORD = "demo_password";
    private static final Duration CONNECTION = Duration.ofSeconds(10);
    private static final Duration EXECUTION = Duration.ofSeconds(30);
    private static final WorkerSocket.Timeouts TRANSPORT_TIMEOUTS =
            new WorkerSocket.Timeouts(CONNECTION, EXECUTION, CONNECTION);
    private static final WorkerProtocol PROTOCOL = new WorkerProtocol();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(CONNECTION).build();

    @TempDir
    static Path fixtures;
    private static Path bundle;
    private static String digest;
    private static Path chromium;
    private static Path browserCache;

    @BeforeAll
    static void assembleRealBundle() throws Exception {
        String platform = System.getProperty("os.arch").equals("aarch64") ? "mac-arm64" : "mac-x64";
        browserCache = PlaywrightChromium.cacheDirectory(System.getenv(), Path.of(System.getProperty("user.home")),
                Path.of("").toAbsolutePath(), DRIVER_DIRECTORY);
        chromium = PlaywrightChromium.requireExecutable(platform, browserCache);
        bundle = Files.createDirectory(fixtures.toRealPath().resolve("bundle"));
        var manifest = new StringBuilder();
        ClassLoader tests = WorkerExecutionIT.class.getClassLoader();
        var jars = new ArrayList<Path>();
        for (String name : List.of(SCRIPT_CLASS, "local.bankscriptrepair.hintsdk.DomSanitizer", "com.microsoft.playwright.Playwright",
                "com.microsoft.playwright.impl.driver.Driver", "com.google.gson.Gson",
                "org.jspecify.annotations.Nullable")) {
            jars.add(location(Class.forName(name, false, tests)));
        }
        String driverPlatform = platform.equals("mac-x64") ? "mac" : platform;
        var node = (JarURLConnection) tests.getResource("driver/" + driverPlatform + "/node").openConnection();
        jars.add(Path.of(node.getJarFileURL().toURI()));
        for (Path jar : jars) {
            Path copy = Files.copy(jar, bundle.resolve(jar.getFileName()));
            manifest.append(sha256(copy)).append("  ").append(copy.getFileName()).append('\n');
        }
        digest = sha256(Files.writeString(bundle.resolve("bundle.sha256"), manifest));
    }

    @Test
    void returnsCompleteV1SnapshotWithAnEffectivelySandboxedRenderer() throws Exception {
        switchLayout("v1");
        try (var checkpoint = new LoginCheckpoint(); var worker = startWorker()) {
            var exchange = new FutureTask<>(() -> worker.exchange(
                    request(checkpoint.origin(), digest, Duration.ofSeconds(3))));
            Thread.startVirtualThread(exchange);
            try {
                assertTrue(checkpoint.login.await(15, TimeUnit.SECONDS), "Worker browser did not reach Mock Bank");
                worker.assertPrivateProcessLaunch();
                List<ProcessHandle> descendants = worker.process.descendants().toList();
                assertTrue(descendants.stream().anyMatch(process ->
                        process.info().command().orElse("").endsWith("/node")), "Playwright driver missing");
                long group = worker.registeredGroup();
                assertTrue(descendants.stream().anyMatch(process -> process.pid() == group));
                verifySandbox(group, worker.directory);
                checkpoint.release.countDown();

                var outcome = exchange.get(25, TimeUnit.SECONDS);
                assertEquals(WorkerResult.Status.SUCCESS, outcome.status(),
                        () -> outcome.scriptFailure() == null ? outcome.toString() : outcome.scriptFailure().toString());
                var snapshot = outcome.snapshot();
                assertEquals(2, snapshot.accounts().size());
                assertEquals(10, snapshot.accounts().stream().mapToInt(account -> account.transactions().size()).sum());
                assertEquals(new BigDecimal("32950.50"), snapshot.totalBalance());
                assertEquals(Currency.getInstance("USD"), snapshot.currency());
                assertNotNull(checkpoint.cookie.get(), "No session cookie was issued");
                worker.assertFinished(checkpoint.cookie.get());
                for (ProcessHandle process : descendants) {
                    process.onExit().get(5, TimeUnit.SECONDS);
                }
                assertTrue(WorkerTestTeardown.groupMembers(worker.directory, group).isEmpty(), "Chromium group survived worker exit");
            } finally {
                checkpoint.release.countDown();
                exchange.cancel(true);
            }
        }
    }

    @Test
    void tearsDownRunningWorkerAfterTestFailure() throws Exception {
        switchLayout("v1");
        try (var checkpoint = new LoginCheckpoint()) {
            var worker = startWorker();
            var intended = new AssertionError("synthetic failure with an active browser");
            var descendants = new ArrayList<ProcessHandle>();
            var group = new AtomicLong();
            var exchange = new FutureTask<>(() -> worker.exchange(request(checkpoint.origin(), digest)));
            Thread exchangeThread = Thread.startVirtualThread(exchange);
            try (AutoCloseable stopExchange = () -> {
                checkpoint.release.countDown();
                exchange.cancel(true);
                assertTrue(exchangeThread.join(Duration.ofSeconds(5)), "Worker exchange did not stop");
            }) {
                AssertionError failure = assertThrows(AssertionError.class, () -> {
                    try (worker) {
                        assertTrue(checkpoint.login.await(15, TimeUnit.SECONDS), "Worker browser did not reach Mock Bank");
                        descendants.addAll(worker.process.descendants().toList());
                        assertTrue(descendants.stream().anyMatch(process ->
                                process.info().command().orElse("").endsWith("/node")), "Playwright driver missing");
                        group.set(worker.registeredGroup());
                        assertTrue(descendants.stream().anyMatch(process -> process.pid() == group.get()));
                        throw intended;
                    }
                });
                assertSame(intended, failure);
                assertEquals(0, failure.getSuppressed().length, "Worker teardown added a failure");
                assertFalse(worker.process.isAlive());
                assertTrue(descendants.stream().noneMatch(ProcessHandle::isAlive));
                assertTrue(WorkerTestTeardown.groupMembers(fixtures, group.get()).isEmpty());
                assertFalse(Files.exists(worker.directory));
                assertFalse(Files.exists(worker.socket.endpoint().socketPath().getParent()));
            }
        }
    }

    @Test
    void preservesStructuredV2FailureAndRestoresV1() throws Exception {
        try (AutoCloseable restoreLayout = () -> switchLayout("v1")) {
            switchLayout("v2");
            try (var worker = startWorker()) {
                var result = worker.exchange(request(BANK, digest));
                assertEquals(WorkerResult.Status.SCRIPT_FAILURE, result.status(), result::toString);
                assertEquals(BankOperation.LOGIN, result.scriptFailure().operation());
                assertEquals(FailureReason.SELECTOR_MISMATCH, result.scriptFailure().failureReason());
                assertEquals("#loginForm", result.scriptFailure().selector());
                assertEquals("/login", result.scriptFailure().safePagePath());
                assertNull(result.snapshot());
                worker.assertFinished(null);
                assertTrue(WorkerTestTeardown.groupMembers(worker.directory, worker.registeredGroup()).isEmpty());
            }
        }
    }

    @Test
    void rejectsInvalidArtifactBeforeBrowserStartup() throws Exception {
        try (var worker = startWorker()) {
            var result = worker.exchange(request(BANK, "0".repeat(64)));
            assertEquals(WorkerResult.Status.WORKER_FAILURE, result.status());
            assertEquals(WorkerResult.WorkerFailureCode.ARTIFACT_VERIFICATION_FAILED, result.workerFailureCode());
            assertNull(result.snapshot());
            worker.assertFinished(null);
            assertFalse(Files.exists(worker.directory.resolve("chromium.pgid")));
        }
    }

    private static void verifySandbox(long browserGroup, Path directory) throws Exception {
        // sandbox_check verifies policy without attempting an actual filesystem write from Chromium.
        String probe = """
                import ctypes, os, subprocess, sys
                group = int(sys.argv[1])
                check = ctypes.CDLL("/usr/lib/libsandbox.1.dylib").sandbox_check
                check.argtypes = (ctypes.c_int, ctypes.c_char_p, ctypes.c_int)
                check.restype = ctypes.c_int
                rows = subprocess.check_output(["/bin/ps", "-ax", "-o", "pid=,pgid=,command="], text=True).splitlines()
                renderers = []
                for row in rows:
                    pid, pgid, command = row.split(None, 2)
                    if int(pgid) == group and "--type=renderer" in command.split():
                        renderers.append(int(pid))
                path = os.fsencode(sys.argv[2])
                browser_writes = check(group, b"file-write-data", 1, ctypes.c_char_p(path)) == 0
                if not renderers or not browser_writes or not all(
                    check(pid, None, 0) == 1 and
                    check(pid, b"file-write-data", 1, ctypes.c_char_p(path)) == 1 for pid in renderers
                ):
                    sys.exit(1)
                """;
        Path target = Files.createFile(directory.resolve("sandbox-probe"));
        try {
            Process process = new ProcessBuilder("/usr/bin/python3", "-c", probe, Long.toString(browserGroup),
                    target.toString()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try {
                assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Seatbelt policy check stalled");
                assertEquals(0, process.exitValue(), "Seatbelt did not deny the renderer write");
            } finally {
                stop(process);
            }
        } finally {
            Files.deleteIfExists(target);
        }
    }

    private static WorkerRequest request(URI origin, String artifactDigest) {
        return request(origin, artifactDigest, Duration.ofMillis(350));
    }

    private static WorkerRequest request(URI origin, String artifactDigest, Duration selectorTimeout) {
        var identity = new ScriptIdentity("mock-bank", "v1", "r1", artifactDigest);
        var config = new BankScriptConfig(origin, USERNAME, PASSWORD, CONNECTION, CONNECTION, selectorTimeout);
        return new WorkerRequest(WorkerRequest.PROTOCOL_VERSION, UUID.randomUUID(), identity,
                SCRIPT_CLASS, bundle.toString(), config);
    }

    private static void switchLayout(String layout) throws Exception {
        var httpRequest = HttpRequest.newBuilder(BANK.resolve("/admin/layout")).timeout(CONNECTION)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("{\"version\":\"" + layout + "\"}")).build();
        assertEquals(200, HTTP.send(httpRequest, HttpResponse.BodyHandlers.discarding()).statusCode());
    }

    private static WorkerProcess startWorker() throws Exception {
        Path directory = Files.createTempDirectory(fixtures.toRealPath(), "run-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        WorkerSocket socket = null;
        Process process = null;
        try {
            socket = WorkerSocket.open();
            String classpath = Arrays.stream(new Class<?>[]{WorkerMain.class, BankScript.class,
                            local.bankscriptrepair.hintsdk.HtmlSnapshotCollector.class, JsonMapper.class,
                            JsonParser.class, JsonInclude.class})
                    .map(WorkerExecutionIT::location).distinct().map(Path::toString)
                    .collect(Collectors.joining(java.io.File.pathSeparator));
            var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(),
                    "-cp", classpath, WorkerMain.class.getName()).redirectErrorStream(true);
            builder.environment().keySet().removeAll(List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS",
                    "MOCK_BANK_USERNAME", "MOCK_BANK_PASSWORD", "MOCK_BANK_SESSION_SECRET"));
            builder.environment().put("DEBUG", "pw:browser*");
            builder.environment().put("NODE_DEBUG", "http,net");
            builder.environment().put("PWDEBUG", "1");
            // The worker must load its driver from the verified bundle in every cache mode.
            builder.environment().remove("PLAYWRIGHT_DRIVER_DIR");
            builder.environment().put("PLAYWRIGHT_BROWSERS_PATH", browserCache.toAbsolutePath().toString());
            process = builder.start();
            try (var input = new DataOutputStream(process.getOutputStream())) {
                input.writeByte(1);
                input.writeUTF(socket.endpoint().socketPath().toString());
                input.writeUTF(socket.endpoint().token());
                input.writeUTF(directory.toString());
                input.writeUTF(chromium.toString());
            }
            return new WorkerProcess(directory, socket, process);
        } catch (Exception | Error error) {
            try {
                WorkerTestTeardown.close(directory, chromium, socket, process);
            } catch (Exception cleanup) {
                error.addSuppressed(cleanup);
            }
            throw error;
        }
    }

    private static Path location(Class<?> type) {
        try {
            return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (Exception error) {
            throw new IllegalStateException("Missing test dependency");
        }
    }

    private static String sha256(Path file) throws Exception {
        var md = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(file)) {
            byte[] bytes = new byte[64 * 1024];
            for (int length; (length = input.read(bytes)) != -1;) {
                md.update(bytes, 0, length);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static void stop(Process process) throws InterruptedException {
        if (process.isAlive()) {
            process.destroyForcibly();
            assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Test subprocess did not stop");
        }
    }

    private record WorkerProcess(Path directory, WorkerSocket socket, Process process) implements AutoCloseable {
        WorkerResult exchange(WorkerRequest request) throws IOException {
            return socket.exchange(request, PROTOCOL, TRANSPORT_TIMEOUTS);
        }

        long registeredGroup() throws IOException {
            long group = Long.parseLong(Files.readString(directory.resolve("chromium.pgid")).strip());
            assertTrue(group > 1);
            return group;
        }

        void assertPrivateProcessLaunch() throws Exception {
            var ps = new ProcessBuilder("/bin/ps", "eww", "-p", Long.toString(process.pid()),
                    "-o", "command=").start();
            try {
                assertTrue(ps.waitFor(5, TimeUnit.SECONDS));
                assertEquals(0, ps.exitValue());
                String launch = new String(ps.getInputStream().readNBytes(64 * 1024), StandardCharsets.UTF_8);
                assertTrue(launch.contains(WorkerMain.class.getName()));
                assertFalse(launch.contains(USERNAME));
                assertFalse(launch.contains(PASSWORD));
                assertFalse(launch.contains(socket.endpoint().token()));
            } finally {
                stop(ps);
            }
        }

        void assertFinished(String cookie) throws Exception {
            assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Worker did not exit");
            assertEquals(0, process.exitValue());
            String output = new String(process.getInputStream().readNBytes(64 * 1024), StandardCharsets.UTF_8);
            assertFalse(output.contains(USERNAME));
            assertFalse(output.contains(PASSWORD));
            assertFalse(output.contains(socket.endpoint().token()));
            assertTrue(cookie == null || !output.contains(cookie));
            assertTrue(output.isEmpty(), "Unexpected worker stdout or stderr");
            assertFalse(Files.exists(socket.endpoint().socketPath().getParent()));
            try (var files = Files.list(directory)) {
                assertTrue(files.allMatch(file -> file.getFileName().toString().equals("chromium.pgid")));
            }
        }

        @Override
        public void close() throws Exception {
            WorkerTestTeardown.close(directory, chromium, socket, process);
        }
    }

    private static final class LoginCheckpoint implements AutoCloseable {
        private final HttpServer gateway;
        private final CountDownLatch login = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicReference<String> cookie = new AtomicReference<>();

        LoginCheckpoint() throws IOException {
            gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            gateway.createContext("/", client -> {
                try (client) {
                    if (client.getRequestURI().getPath().equals("/login") && client.getRequestMethod().equals("GET")) {
                        login.countDown();
                        if (!release.await(10, TimeUnit.SECONDS)) {
                            client.sendResponseHeaders(503, -1);
                            return;
                        }
                    }
                    var target = HttpRequest.newBuilder(BANK.resolve(client.getRequestURI())).timeout(CONNECTION);
                    for (String name : List.of("Content-Type", "Cookie")) {
                        String value = client.getRequestHeaders().getFirst(name);
                        if (value != null) {
                            target.header(name, value);
                        }
                    }
                    byte[] form = client.getRequestBody().readNBytes(4097);
                    if (form.length > 4096) {
                        client.sendResponseHeaders(413, -1);
                        return;
                    }
                    var response = HTTP.send(target.method(client.getRequestMethod(),
                            HttpRequest.BodyPublishers.ofByteArray(form)).build(), HttpResponse.BodyHandlers.ofByteArray());
                    response.headers().firstValue("Set-Cookie").ifPresent(value -> cookie.set(value.split(";", 2)[0]));
                    for (String name : List.of("Content-Type", "Location", "Set-Cookie")) {
                        response.headers().firstValue(name).ifPresent(value -> client.getResponseHeaders().set(name, value));
                    }
                    byte[] body = response.body();
                    client.sendResponseHeaders(response.statusCode(), body.length == 0 ? -1 : body.length);
                    client.getResponseBody().write(body);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            });
            gateway.start();
        }

        URI origin() {
            return URI.create("http://127.0.0.1:" + gateway.getAddress().getPort());
        }

        @Override
        public void close() {
            release.countDown();
            gateway.stop(0);
        }
    }
}
