package local.bankscriptrepair.mockbank.v1;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import local.bankscriptrepair.bankscript.api.BankScript;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The gateway's body deadline starts after the HTTP server parses the request headers.
 * Workers that ignore interruption can outlive the shutdown deadline. Run workers are
 * daemon threads, so they do not keep the test JVM alive.
 */
@EnabledIfEnvironmentVariable(named = "MOCK_BANK_IT_BASE_URL", matches = ".+")
@Execution(ExecutionMode.SAME_THREAD)
@Isolated("Observes Playwright child processes and controls the shared bank layout")
class MockBankV1EndToEndIT {
    private static final String ACCOUNTS = "/accounts";
    private static final String CHECKING = "/accounts/acc-001/transactions";
    private static final String SAVINGS = "/accounts/acc-002/transactions";
    private static final List<String> COMPLETE_REQUESTS = List.of(ACCOUNTS, ACCOUNTS, CHECKING, SAVINGS);
    private static final String USERNAME = "demo_user";
    private static final String PASSWORD = "demo_password";
    private static final String SESSION_COOKIE = "mock_bank_session=";
    private static final String RUN_COOKIE = "integration_run=";
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(8);
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(2);
    private static final int MAX_REQUEST_BODY = 4096;

    private final URI bank = URI.create(System.getenv("MOCK_BANK_IT_BASE_URL"));
    private final BankScript script = new MockBankV1Script();

    @BeforeEach
    @AfterEach
    void restoreV1() throws Exception {
        MockBankTestLayout.set(bank, "v1");
    }

    @Test
    void recoversAfterSwitchingFromV1ToV2AndBackOnTheSameBank() throws Exception {
        try (var gateway = new Gateway(bank, (path, count) -> {})) {
            String baseline = assertComplete(run(gateway));
            MockBankTestLayout.set(bank, "v2");
            assertFailure(run(gateway), "LOGIN", "#loginForm", "/login");
            MockBankTestLayout.set(bank, "v1");
            assertEquals(baseline, assertComplete(run(gateway)));

            gateway.assertIndependentSessions(2);
            gateway.assertBrowsersReleased(3);
        }
    }

    @ParameterizedTest
    @CsvSource({
            "/accounts, GET_ACCOUNTS, #accountsList, /accounts, 2",
            "/accounts/acc-001/transactions, GET_TRANSACTIONS, #transactionsTable, /accounts/acc-002/transactions, 4"
    })
    void detectsMidRunLayoutSwitchesWithoutPublishingPartialSnapshots(String switchAfter, String operation,
                                                                       String selector, String failurePath,
                                                                       int requests) throws Exception {
        var switched = new AtomicBoolean();
        try (var gateway = new Gateway(bank, (path, requestCount) -> {
            if (path.equals(switchAfter) && switched.compareAndSet(false, true)) {
                MockBankTestLayout.set(bank, "v2");
            }
        })) {
            assertFailure(run(gateway), operation, selector, failurePath);

            assertTrue(switched.get());
            assertEquals(List.of(COMPLETE_REQUESTS.subList(0, requests)), gateway.requestSequences());
            gateway.assertBrowsersReleased(1);
        }
    }

    @Test
    void repeatedAndConcurrentExecutionsUseIndependentSessions() throws Exception {
        var concurrent = new AtomicBoolean();
        var firstAccountRequests = new CountDownLatch(2);
        try (var workers = new Workers(SHUTDOWN_TIMEOUT); var gateway = new Gateway(bank, (path, count) -> {
            if (concurrent.get() && count == 1 && path.equals(ACCOUNTS)) {
                firstAccountRequests.countDown();
                if (!firstAccountRequests.await(HTTP_TIMEOUT.toSeconds(), SECONDS)) {
                    throw new IOException("Concurrent sessions did not reach the checkpoint");
                }
            }
        })) {
            String baseline = assertComplete(run(gateway));
            assertEquals(baseline, assertComplete(run(gateway)));

            concurrent.set(true);
            var first = workers.submit(() -> run(gateway));
            var second = workers.submit(() -> run(gateway));
            assertEquals(baseline, assertComplete(first.get(45, SECONDS)));
            assertEquals(baseline, assertComplete(second.get(45, SECONDS)));
            assertEquals(0, firstAccountRequests.getCount());

            gateway.assertIndependentSessions(4);
            gateway.assertBrowsersReleased(4);
        }
    }

    @Test
    void gatewayClosesWhenAnAssertionFailsAndAWorkerIgnoresCancellation() throws Exception {
        var workerStarted = new CountDownLatch(1);
        var workerInterrupted = new CountDownLatch(1);
        var releaseWorker = new CountDownLatch(1);
        var workerExited = new CountDownLatch(1);
        var task = new AtomicReference<Future<Void>>();
        var gatewayClosed = new AtomicBoolean();
        try {
            var failure = assertThrows(AssertionError.class, () -> {
                try (var workers = new Workers(Duration.ofMillis(100));
                     var gateway = new Gateway(bank, (path, count) -> {})) {
                    URI origin = gateway.uri();
                    task.set(workers.submit(() -> {
                        try {
                            workerStarted.countDown();
                            long deadline = System.nanoTime() + SECONDS.toNanos(8);
                            while (releaseWorker.getCount() > 0 && System.nanoTime() < deadline) {
                                try {
                                    releaseWorker.await(deadline - System.nanoTime(), NANOSECONDS);
                                } catch (InterruptedException ignored) {
                                    if (workerInterrupted.getCount() > 0) {
                                        try (Socket socket = connect(origin)) {
                                            gatewayClosed.set(false);
                                        } catch (ConnectException closed) {
                                            gatewayClosed.set(true);
                                        } finally {
                                            workerInterrupted.countDown();
                                        }
                                    }
                                }
                            }
                            return null;
                        } finally {
                            workerExited.countDown();
                        }
                    }));
                    assertTrue(workerStarted.await(5, SECONDS));
                    throw new AssertionError("Simulated test failure");
                }
            });
            assertEquals("Simulated test failure", failure.getMessage());
            assertEquals(1, failure.getSuppressed().length);
            assertInstanceOf(TimeoutException.class, failure.getSuppressed()[0]);
            assertTrue(task.get().isCancelled());
            assertTrue(workerInterrupted.await(5, SECONDS));
            assertTrue(gatewayClosed.get(), "Gateway must be closed before worker cleanup");
            assertEquals(1, workerExited.getCount(), "The worker must still be blocked when teardown returns");
        } finally {
            releaseWorker.countDown();
        }
        assertTrue(workerExited.await(5, SECONDS));
    }

    @ParameterizedTest
    @CsvSource({"16, 1", "4097, 4097"})
    void gatewayInterruptsIncompleteReadsAndRejectsOversizedBodies(int declaredLength, int sentLength) throws Exception {
        try (var gateway = new Gateway(bank, (path, count) -> {}, Duration.ofMillis(250));
             Socket socket = connect(gateway.uri())) {
            String headers = "POST /login HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: " + declaredLength + "\r\n\r\n";
            socket.getOutputStream().write(headers.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().write(new byte[sentLength]);
            socket.getOutputStream().flush();

            try {
                assertEquals(-1, socket.getInputStream().read(), "Gateway should close the rejected connection");
            } catch (SocketException reset) {
                // Some platforms reset rather than close a socket with an unread request body.
            }
            assertTrue(gateway.rejectedBodyRead.await(5, SECONDS), "The handler must exit its body read");
            var request = HttpRequest.newBuilder(gateway.uri().resolve("/login")).timeout(HTTP_TIMEOUT).build();
            assertEquals(200, gateway.client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
        }
    }

    private static Socket connect(URI uri) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(uri.getHost(), uri.getPort()), 1000);
            socket.setSoTimeout(5000);
            return socket;
        } catch (IOException error) {
            socket.close();
            throw error;
        }
    }

    private static boolean stopExecutor(ExecutorService executor, Duration timeout) {
        executor.shutdownNow();
        try {
            return executor.awaitTermination(timeout.toNanos(), NANOSECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static final class Workers implements AutoCloseable {
        private final ExecutorService executor = Executors.newFixedThreadPool(2, Thread.ofPlatform().daemon().factory());
        private final List<Future<?>> tasks = new ArrayList<>();
        private final Duration timeout;

        Workers(Duration timeout) {
            this.timeout = timeout;
        }

        <T> Future<T> submit(Callable<T> task) {
            Future<T> future = executor.submit(task);
            tasks.add(future);
            return future;
        }

        @Override
        public void close() throws TimeoutException {
            tasks.forEach(task -> task.cancel(true));
            if (!stopExecutor(executor, timeout)) {
                throw new TimeoutException("Integration workers did not terminate before the deadline");
            }
        }
    }

    private Output run(Gateway gateway) {
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        int exit = MockBankV1Main.run(Map.of("MOCK_BANK_BASE_URL", gateway.uri().toString(),
                        "MOCK_BANK_USERNAME", USERNAME, "MOCK_BANK_PASSWORD", PASSWORD),
                script, new PrintStream(stdout, true, StandardCharsets.UTF_8),
                new PrintStream(stderr, true, StandardCharsets.UTF_8));
        String data = stdout.toString(StandardCharsets.UTF_8);
        String diagnostic = stderr.toString(StandardCharsets.UTF_8);
        String combined = data + diagnostic;
        assertFalse(combined.contains(USERNAME));
        assertFalse(combined.contains(PASSWORD));
        assertFalse(combined.contains(SESSION_COOKIE));
        assertFalse(combined.contains(RUN_COOKIE));
        gateway.assertCookieValuesOmitted(combined);
        return new Output(exit, data, diagnostic);
    }

    private static String assertComplete(Output result) {
        assertEquals(0, result.exit());
        assertEquals("", result.stderr());
        var snapshot = JsonParser.parseString(result.stdout()).getAsJsonObject();
        assertEquals(new BigDecimal("32950.50"), snapshot.get("totalBalance").getAsBigDecimal());
        assertEquals("USD", snapshot.get("currency").getAsString());
        var accounts = snapshot.getAsJsonArray("accounts");
        assertEquals(2, accounts.size());
        for (int i = 0; i < accounts.size(); i++) {
            assertEquals(5, accounts.get(i).getAsJsonObject().getAsJsonArray("transactions").size());
        }
        return result.stdout();
    }

    private static void assertFailure(Output result, String operation, String selector, String path) {
        assertEquals(1, result.exit());
        assertEquals("", result.stdout());
        var diagnostic = JsonParser.parseString(result.stderr()).getAsJsonObject();
        assertEquals("mock-bank", diagnostic.get("bankId").getAsString());
        assertEquals("v1", diagnostic.get("scriptVersion").getAsString());
        assertEquals(operation, diagnostic.get("operation").getAsString());
        assertEquals("SELECTOR_MISMATCH", diagnostic.get("failureReason").getAsString());
        assertEquals(selector, diagnostic.get("selector").getAsString());
        assertEquals(path, diagnostic.get("safePagePath").getAsString());
    }

    private record Output(int exit, String stdout, String stderr) {
    }

    @FunctionalInterface
    private interface Checkpoint {
        void afterProtectedResponse(String path, int count) throws IOException, InterruptedException;
    }

    // Forward to the real bank and act only at response boundaries. The marker is independent of bank session tokens.
    private static final class Gateway implements AutoCloseable {
        private final URI bank;
        private final Checkpoint checkpoint;
        private final HttpServer server;
        private final HttpClient client;
        private final ExecutorService handlers;
        private final ScheduledExecutorService bodyTimers;
        private final Duration bodyTimeout;
        private final CountDownLatch rejectedBodyRead = new CountDownLatch(1);
        private final Set<ProcessHandle> existingChildren = ProcessHandle.current().children().collect(Collectors.toSet());
        private final Map<ProcessHandle, Set<ProcessHandle>> browsersByDriver = new ConcurrentHashMap<>();
        private final Set<String> issuedSessionValues = ConcurrentHashMap.newKeySet();
        private final AtomicInteger nextSession = new AtomicInteger();
        private final AtomicBoolean cookiesStayedIsolated = new AtomicBoolean(true);
        private final Map<String, List<String>> sessions = new ConcurrentHashMap<>();

        Gateway(URI bank, Checkpoint checkpoint) throws IOException {
            this(bank, checkpoint, HTTP_TIMEOUT);
        }

        Gateway(URI bank, Checkpoint checkpoint, Duration bodyTimeout) throws IOException {
            this.bank = bank;
            this.checkpoint = checkpoint;
            this.bodyTimeout = bodyTimeout;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            client = HttpClient.newBuilder().connectTimeout(HTTP_TIMEOUT).build();
            handlers = Executors.newVirtualThreadPerTaskExecutor();
            bodyTimers = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().factory());
            server.setExecutor(handlers);
            server.createContext("/", this::forward);
            server.start();
        }

        URI uri() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        }

        List<List<String>> requestSequences() {
            return sessions.values().stream().map(List::copyOf).toList();
        }

        void assertIndependentSessions(int count) {
            assertTrue(cookiesStayedIsolated.get(), "A login reused cookies or a protected request lacked its session");
            assertEquals(count, nextSession.get());
            assertFalse(issuedSessionValues.isEmpty(), "Observe a signed bank session cookie");
            assertEquals(Collections.nCopies(count, COMPLETE_REQUESTS), requestSequences());
        }

        void assertCookieValuesOmitted(String output) {
            assertTrue(issuedSessionValues.stream().noneMatch(output::contains),
                    "A signed session cookie value appeared in runner output");
        }

        void assertBrowsersReleased(int count) {
            assertEquals(count, browsersByDriver.size(), "Observe a separate Playwright driver for every run");
            browsersByDriver.forEach((driver, browsers) -> {
                assertFalse(browsers.isEmpty(), "Observe a browser launched by each driver");
                assertFalse(driver.isAlive(), "Playwright driver still running");
                assertTrue(browsers.stream().noneMatch(ProcessHandle::isAlive), "Chromium process still running");
            });
        }

        private void forward(HttpExchange exchange) throws IOException {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                if (!path.equals("/login") && !COMPLETE_REQUESTS.contains(path)) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                String method = exchange.getRequestMethod();
                String cookie = exchange.getRequestHeaders().getFirst("Cookie");
                if (path.equals("/login")) {
                    observeBrowsers();
                    if (cookie != null && (cookie.contains(SESSION_COOKIE) || cookie.contains(RUN_COOKIE))) {
                        cookiesStayedIsolated.set(false);
                    }
                }
                var request = HttpRequest.newBuilder(bank.resolve(path)).timeout(HTTP_TIMEOUT)
                        .method(method, "POST".equals(method)
                                ? HttpRequest.BodyPublishers.ofByteArray(readRequestBody(exchange))
                                : HttpRequest.BodyPublishers.noBody());
                for (String header : List.of("Content-Type", "Cookie")) {
                    String value = exchange.getRequestHeaders().getFirst(header);
                    if (value != null) {
                        request.header(header, value);
                    }
                }
                var response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                for (String header : List.of("Cache-Control", "Content-Type", "Location", "Set-Cookie")) {
                    response.headers().allValues(header).forEach(value -> exchange.getResponseHeaders().add(header, value));
                }
                if (path.equals("/login") && "POST".equals(method) && response.statusCode() == 303) {
                    response.headers().allValues("Set-Cookie").stream()
                            .filter(value -> value.startsWith(SESSION_COOKIE))
                            .map(value -> value.substring(SESSION_COOKIE.length()).split(";", 2)[0])
                            .forEach(issuedSessionValues::add);
                    String marker = Integer.toString(nextSession.incrementAndGet());
                    sessions.put(marker, new CopyOnWriteArrayList<>());
                    exchange.getResponseHeaders().add("Set-Cookie", RUN_COOKIE + marker + "; Path=/; HttpOnly");
                }
                if (COMPLETE_REQUESTS.contains(path) && response.statusCode() == 200) {
                    observeProtectedRequest(path, cookie);
                }
                byte[] body = response.body();
                exchange.sendResponseHeaders(response.statusCode(), body.length == 0 ? -1 : body.length);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IOException("Integration gateway interrupted", error);
            }
        }

        private byte[] readRequestBody(HttpExchange exchange) throws IOException {
            long start = System.nanoTime();
            // No response headers have been sent. Closing the exchange closes the socket and interrupts the read.
            var abort = bodyTimers.schedule(exchange::close, bodyTimeout.toNanos(), NANOSECONDS);
            try {
                byte[] bytes = exchange.getRequestBody().readNBytes(MAX_REQUEST_BODY + 1);
                if (!abort.cancel(false) || System.nanoTime() - start >= bodyTimeout.toNanos()) {
                    throw new IOException("Integration request body deadline exceeded");
                }
                if (bytes.length > MAX_REQUEST_BODY) {
                    throw new IOException("Integration request body too large");
                }
                return bytes;
            } catch (IOException error) {
                rejectedBodyRead.countDown();
                throw error;
            } finally {
                abort.cancel(false);
            }
        }

        private void observeProtectedRequest(String path, String cookie) throws IOException, InterruptedException {
            String marker = cookie == null ? null : Arrays.stream(cookie.split(";"))
                    .map(String::strip)
                    .filter(item -> item.startsWith(RUN_COOKIE))
                    .map(item -> item.substring(RUN_COOKIE.length()))
                    .findFirst().orElse(null);
            if (marker == null || !cookie.contains(SESSION_COOKIE) || !sessions.containsKey(marker)) {
                cookiesStayedIsolated.set(false);
                return;
            }
            List<String> requests = sessions.get(marker);
            requests.add(path);
            checkpoint.afterProtectedResponse(path, requests.size());
        }

        private void observeBrowsers() {
            ProcessHandle.current().children().filter(child -> !existingChildren.contains(child)).forEach(driver -> {
                Set<ProcessHandle> children = browsersByDriver.computeIfAbsent(driver, ignored -> ConcurrentHashMap.newKeySet());
                driver.children().forEach(children::add);
            });
        }

        @Override
        public void close() {
            server.stop(0);
            client.shutdownNow();
            boolean timersStopped = stopExecutor(bodyTimers, SHUTDOWN_TIMEOUT);
            boolean handlersStopped = stopExecutor(handlers, SHUTDOWN_TIMEOUT);
            boolean clientStopped;
            try {
                clientStopped = client.awaitTermination(SHUTDOWN_TIMEOUT);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                clientStopped = false;
            }
            assertTrue(timersStopped && handlersStopped && clientStopped, "Integration gateway teardown timed out");
        }
    }
}
