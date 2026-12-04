package local.bankscriptrepair.ngwi.supervision;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.FileTime;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.HexFormat;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Policy;
import local.bankscriptrepair.hintsdk.HtmlSnapshot;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector.Capture;
import local.bankscriptrepair.hintsdk.SnapshotSubmission;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class SnapshotStorageDeliveryTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String TEST_TOKEN = "test-token-".repeat(4);
    private static final long CAPACITY = 256L * 1024 * 1024;
    @TempDir Path directory;

    @Test void lostAcknowledgmentRetriesTheSameIdBeforeFinalizing() throws Exception {
        var attempts = new CopyOnWriteArrayList<SnapshotSubmission>();
        var retryArrived = new CountDownLatch(1);
        var acknowledge = new CountDownLatch(1);
        try (var server = new Endpoint((exchange, observation) -> {
            attempts.add(observation);
            if (attempts.size() == 1) return; // Storage committed but the acknowledgment was lost.
            retryArrived.countDown();
            expect(acknowledge);
            ack(exchange, observation);
        }); var delivery = delivery(server, CAPACITY, 16)) {
            var claim = new Claim();
            assertTrue(delivery.offer(List.of(capture()), Map.of(BankOperation.LOGIN, claim)));
            expect(retryArrived);
            assertEquals(0, claim.delivered.get());
            assertEquals(1, files(".json"));
            assertEquals(attempts.get(0), attempts.get(1));
            acknowledge.countDown();
            await(() -> claim.delivered.get() == 1 && files(".json") == 0);
            assertEquals(0, claim.released.get());
        } finally {
            acknowledge.countDown();
        }
    }

    @Test void replaysAMatchingObservationAfterPublisherProcessIsKilled() throws Exception {
        var attempts = new CopyOnWriteArrayList<SnapshotSubmission>();
        var ready = new CountDownLatch(1);
        var disconnected = new CountDownLatch(1);
        var first = new AtomicInteger();
        try (var server = new Endpoint((exchange, observation) -> {
            attempts.add(observation);
            if (first.getAndIncrement() == 0) {
                ready.countDown();
                expect(disconnected);
                return;
            }
            ack(exchange, observation);
        })) {
            var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                    CrashPublisher.class.getName(), spoolPath().toString(), server.uri().toString())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            try {
                expect(ready);
                assertEquals(1, files(".json"));
            } finally {
                process.destroyForcibly();
                disconnected.countDown();
                assertTrue(process.waitFor(3, TimeUnit.SECONDS));
            }
            try (var replay = delivery(server, CAPACITY, 16)) {
                await(() -> attempts.size() == 2 && files(".json") == 0);
                assertEquals(attempts.getFirst(), attempts.getLast());
                assertEquals(0, replay.droppedSnapshots());
            }
        }
    }

    @Test void capacityAndQueuePressureDropEvidenceWithoutWaitingForSpool() throws Exception {
        var onSpoolWriter = new CountDownLatch(1);
        var unblockWriter = new CountDownLatch(1);
        try (var server = new Endpoint((exchange, observation) -> fail("Full spool must not send"));
             var delivery = delivery(server, 1, 1)) {
            var claim = new Claim() {
                @Override public void releaseAfterStorage() {
                    onSpoolWriter.countDown();
                    expect(unblockWriter);
                    super.releaseAfterStorage();
                }
            };
            assertTrue(delivery.offer(List.of(capture()), Map.of(BankOperation.LOGIN, claim)));
            expect(onSpoolWriter);
            try {
                assertTrue(delivery.offer(List.of(capture()), Map.of()));
                assertTimeout(Duration.ofMillis(100), () -> assertFalse(delivery.offer(List.of(capture()), Map.of())));
            } finally {
                unblockWriter.countDown();
            }
            await(() -> delivery.droppedSnapshots() == 3 && claim.released.get() == 1);
            assertEquals(0, files(".json"));
        }
    }

    @Test void permitsTwoConcurrentSendsAndQuarantinesPermanentRejections() throws Exception {
        var sending = new CountDownLatch(2);
        var releaseSenders = new CountDownLatch(1);
        var requests = new AtomicInteger();
        try (var server = new Endpoint((exchange, observation) -> {
            requests.incrementAndGet();
            sending.countDown();
            expect(releaseSenders);
            exchange.sendResponseHeaders(409, -1);
        }); var delivery = delivery(server, CAPACITY, 16)) {
            var a = new Claim();
            var b = new Claim();
            assertTrue(delivery.offer(List.of(capture()), Map.of(BankOperation.LOGIN, a)));
            assertTrue(delivery.offer(List.of(capture()), Map.of(BankOperation.LOGIN, b)));
            try {
                expect(sending);
                assertEquals(2, files(".json"));
            } finally {
                releaseSenders.countDown();
            }
            await(() -> files(".rejected") == 2 && a.released.get() == 1 && b.released.get() == 1);
            assertEquals(0, a.delivered.get() + b.delivered.get());
        }
        try (var server = new Endpoint((exchange, observation) -> requests.incrementAndGet());
             var replay = delivery(server, CAPACITY, 16)) {
            assertEquals(2, files(".rejected"));
        }
        assertEquals(2, requests.get());
    }

    @Test void expiredClaimDoesNotPreventSendingOrStartCooldown() throws Exception {
        var claim = new Claim();
        var sent = new CountDownLatch(1);
        var unblock = new CountDownLatch(1);
        try (var server = new Endpoint((exchange, observation) -> {
            sent.countDown();
            expect(unblock);
            ack(exchange, observation);
        }); var delivery = delivery(server, CAPACITY, 16)) {
            assertTrue(delivery.offer(List.of(capture()), Map.of(BankOperation.LOGIN, claim)));
            expect(sent);
            claim.expired = true;
            unblock.countDown();
            await(() -> files(".json") == 0);
            assertEquals(0, claim.delivered.get());
        } finally {
            unblock.countDown();
        }
    }

    @Test void storageOutageRetainsDurableEvidenceForReplay() throws Exception {
        var attempts = new CountDownLatch(1);
        try (var server = new Endpoint((exchange, observation) -> {
            attempts.countDown();
            exchange.sendResponseHeaders(503, -1);
        }); var delivery = delivery(server, CAPACITY, 16)) {
            assertTrue(delivery.offer(List.of(capture()), Map.of()));
            expect(attempts);
            assertEquals(1, files(".json"));
        }
        try (var server = new Endpoint(SnapshotStorageDeliveryTest::ack);
             var delivery = delivery(server, CAPACITY, 16)) {
            await(() -> files(".json") == 0);
            assertEquals(0, delivery.droppedSnapshots());
        }
    }

    @Test void stalledReceiptBodyDoesNotTieUpASenderIndefinitely() throws Exception {
        var attempts = new AtomicInteger();
        var unblock = new CountDownLatch(1);
        try (var server = new Endpoint((exchange, observation) -> {
            if (attempts.incrementAndGet() == 1) {
                exchange.sendResponseHeaders(200, 16);
                expect(unblock);
                return;
            }
            ack(exchange, observation);
        }); var delivery = new SnapshotStorageDelivery(new SnapshotStorageDelivery.Settings(spoolPath(), server.uri(),
                TEST_TOKEN, CAPACITY, Duration.ofMinutes(10), 16, 1, Duration.ofMillis(300)), Set.of())) {
            var claim = new Claim();
            try {
                assertTrue(delivery.offer(List.of(capture()), Map.of(BankOperation.LOGIN, claim)));
                await(() -> claim.delivered.get() == 1 && files(".json") == 0);
                assertTrue(attempts.get() >= 2);
            } finally {
                unblock.countDown();
            }
        }
    }

    @Test void duplicateRecoveredIdsFailClosedWithoutReplacingTheOriginal() throws Exception {
        Files.createDirectory(spoolPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        String id = UUID.randomUUID() + "-0";
        var mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
        Files.createFile(spoolPath().resolve(id + ".json"), mode);
        Files.createFile(spoolPath().resolve(id + ".rejected"), mode);
        try (var server = new Endpoint((exchange, observation) -> fail("Unsafe recovery must not send"));
             var delivery = delivery(server, CAPACITY, 16)) {
            await(() -> !delivery.accepting());
            assertFalse(delivery.offer(List.of(capture()), Map.of()));
            assertEquals(1, files(".json"));
            assertEquals(1, files(".rejected"));
        }
    }

    @Test void replayExpiresOldEntriesWithoutSendingThem() throws Exception {
        var input = SnapshotSubmission.from(capture(), 0);
        String id = input.run().runId() + "-0";
        try (var spool = new SnapshotSpool(spoolPath())) {
            spool.publish(id, JSON.writeValueAsBytes(input));
            Files.setLastModifiedTime(spoolPath().resolve(id + ".json"), FileTime.from(Instant.now().minusSeconds(3600)));
        }
        try (var server = new Endpoint((exchange, observation) -> fail("Expired evidence must not be sent"));
             var delivery = delivery(server, CAPACITY, 16)) {
            await(() -> files(".json") == 0 && delivery.droppedSnapshots() == 1);
        }
    }

    @Test void spoolIsExclusivePrivateAndDoesNotReplayParts() throws Exception {
        var privateFile = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
        try (var spool = new SnapshotSpool(spoolPath())) {
            Files.createTempFile(spoolPath(), "snapshot-", ".part", privateFile);
            assertThrows(IOException.class, () -> new SnapshotSpool(spoolPath()));
            var probe = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                    LockProbe.class.getName(), spoolPath().toString())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            try {
                assertTrue(probe.waitFor(3, TimeUnit.SECONDS));
                assertEquals(0, probe.exitValue(), "A rejected opener must not release the original process lock");
            } finally {
                if (probe.isAlive()) probe.destroyForcibly();
            }
            assertTrue(spool.recover().isEmpty());
            assertEquals(0, files(".part"));
        }
        Path link = spoolPath().resolve(UUID.randomUUID() + "-0.json");
        Files.createSymbolicLink(link, spoolPath().resolve("lock"));
        try (var spool = new SnapshotSpool(spoolPath())) {
            assertThrows(IOException.class, spool::recover);
        }
        assertTrue(Files.isSymbolicLink(link));
    }

    @Test void receiptWithSameIdentityAndStructuralHashButDifferentBytesOrTimeIsRetried() throws Exception {
        var attempts = new AtomicInteger();
        var claim = new Claim();
        var thirdAttempt = new CountDownLatch(1);
        var sendCorrectReceipt = new CountDownLatch(1);
        try (var server = new Endpoint((exchange, observation) -> {
            var response = receipt(observation);
            switch (attempts.incrementAndGet()) {
                case 1 -> response.put("contentSha256", "f".repeat(64));
                case 2 -> response.put("observedAt", Instant.parse(observation.observedAt()).plusNanos(1).toString());
                default -> {
                    thirdAttempt.countDown();
                    expect(sendCorrectReceipt);
                }
            }
            sendReceipt(exchange, response);
        }); var delivery = delivery(server, CAPACITY, 16)) {
            assertTrue(delivery.offer(List.of(capture()), Map.of(BankOperation.LOGIN, claim)));
            expect(thirdAttempt);
            assertEquals(0, claim.delivered.get());
            assertEquals(1, files(".json"));
            sendCorrectReceipt.countDown();
            await(() -> claim.delivered.get() == 1 && files(".json") == 0);
        } finally {
            sendCorrectReceipt.countDown();
        }
    }

    private SnapshotStorageDelivery delivery(Endpoint server, long bytes, int queue) {
        return new SnapshotStorageDelivery(settings(spoolPath(), server.uri(), bytes, queue), Set.of());
    }

    private static SnapshotStorageDelivery.Settings settings(Path path, URI uri, long bytes, int queue) {
        return new SnapshotStorageDelivery.Settings(path, uri, TEST_TOKEN, bytes,
                Duration.ofMinutes(10), queue, 2, Duration.ofSeconds(8));
    }

    private Path spoolPath() { return directory.resolve("spool"); }

    private long files(String suffix) {
        try (var files = Files.list(spoolPath())) {
            return files.filter(file -> file.getFileName().toString().endsWith(suffix)).count();
        } catch (IOException error) {
            throw new AssertionError(error);
        }
    }

    private static Capture capture() {
        var run = new HtmlSnapshot.RunIdentity(UUID.randomUUID(), "bank", "v1", "r1", "a".repeat(64));
        var collector = new HtmlSnapshotCollector(run, Policy.defaults(Set.of(), new byte[32]), () -> Long.MAX_VALUE);
        collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM,
                budget -> Optional.of("0\tbody\t\t\t")).complete(Outcome.SUCCESS);
        return collector.captures().getFirst();
    }

    private static void ack(HttpExchange exchange, SnapshotSubmission observation) throws IOException {
        sendReceipt(exchange, receipt(observation));
    }

    private static tools.jackson.databind.node.ObjectNode receipt(SnapshotSubmission observation) {
        var snapshot = HtmlSnapshotCollector.verifyForStorage(observation.run(), Instant.parse(observation.observedAt()),
                observation.operation(), observation.pageRole(), observation.outcome(), observation.projection(),
                observation.structuralSha256(), Set.of()).orElseThrow();
        byte[] html = snapshot.sanitizedHtml().getBytes(StandardCharsets.UTF_8);
        var receipt = JSON.createObjectNode();
        receipt.set("run", JSON.valueToTree(observation.run()));
        try {
            return receipt.put("observationNo", observation.observationNo()).put("observedAt", observation.observedAt())
                    .put("operation", observation.operation().name()).put("pageRole", observation.pageRole().name())
                    .put("outcome", observation.outcome().name()).put("structuralSha256", observation.structuralSha256())
                    .put("contentSha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(html)))
                    .put("byteLength", html.length);
        } catch (NoSuchAlgorithmException error) {
            throw new AssertionError(error);
        }
    }

    private static void sendReceipt(HttpExchange exchange, tools.jackson.databind.node.ObjectNode receipt) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(receipt);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static void expect(CountDownLatch latch) { assertTrue(expect(latch, 8), "operation did not reach its gate"); }

    private static boolean expect(CountDownLatch latch, int seconds) {
        try {
            return latch.await(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        var deadline = Deadline.after(Duration.ofSeconds(8));
        while (!condition.getAsBoolean()) {
            assertFalse(deadline.expired(), "delivery condition did not become true");
            Thread.sleep(20);
        }
    }

    private static class Claim implements SnapshotSampler.Reservation {
        final AtomicInteger delivered = new AtomicInteger();
        final AtomicInteger released = new AtomicInteger();
        volatile boolean expired;
        @Override public void delivered() { if (!expired) delivered.incrementAndGet(); }
        @Override public void close() { released.incrementAndGet(); }
        @Override public boolean expired() { return expired; }
    }

    @FunctionalInterface
    private interface Handler {
        void handle(HttpExchange exchange, SnapshotSubmission observation) throws IOException;
    }

    private static final class Endpoint implements AutoCloseable {
        private final HttpServer server;
        private final java.util.concurrent.ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

        Endpoint(Handler handler) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
            server.setExecutor(executor);
            server.createContext("/internal/v1/snapshots", exchange -> {
                try (exchange) {
                    assertEquals("Bearer " + TEST_TOKEN, exchange.getRequestHeaders().getFirst("Authorization"));
                    var observation = JSON.readValue(exchange.getRequestBody().readNBytes(SnapshotSpool.MAX_PAYLOAD),
                            SnapshotSubmission.class);
                    handler.handle(exchange, observation);
                }
            });
            server.start();
        }

        URI uri() { return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/internal/v1/snapshots"); }

        @Override public void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    public static final class CrashPublisher {
        public static void main(String[] args) throws Exception {
            try (var delivery = new SnapshotStorageDelivery(settings(Path.of(args[0]), URI.create(args[1]), CAPACITY, 16),
                    Set.of())) {
                if (!delivery.offer(List.of(capture()), Map.of())) throw new IllegalStateException("queue rejected");
                new CountDownLatch(1).await();
            }
        }
    }

    public static final class LockProbe {
        public static void main(String[] args) {
            try (var spool = new SnapshotSpool(Path.of(args[0]))) {
                throw new AssertionError("Another process owns the spool");
            } catch (IOException expected) {
                // A different process still holds the original lock.
            }
        }
    }
}
