package local.bankscriptrepair.ngwi.supervision;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.hintsdk.HtmlSnapshot;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector.Capture;
import local.bankscriptrepair.hintsdk.SnapshotSubmission;

/** Optional nonblocking handoff. One writer owns the spool and schedules at most the configured senders. */
public final class SnapshotStorageDelivery implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(SnapshotStorageDelivery.class);
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    public record Settings(Path directory, URI endpoint, String token, Long maxBytes, Duration retention,
                           Integer queueCapacity, Integer senders, Duration requestTimeout) {
        public Settings {
            endpoint = endpoint == null ? URI.create("http://127.0.0.1:8082/internal/v1/snapshots") : endpoint;
            maxBytes = maxBytes == null ? 256L * 1024 * 1024 : maxBytes;
            retention = retention == null ? Duration.ofHours(24) : retention;
            queueCapacity = queueCapacity == null ? 16 : queueCapacity;
            senders = senders == null ? 2 : senders;
            requestTimeout = requestTimeout == null ? Duration.ofSeconds(12) : requestTimeout;
            if (directory == null || token == null || !token.matches("[A-Za-z0-9_-]{32,256}")
                    || !("127.0.0.1".equals(endpoint.getHost()) || "[::1]".equals(endpoint.getHost()))
                    || !("http".equals(endpoint.getScheme()) || "https".equals(endpoint.getScheme()))
                    || !"/internal/v1/snapshots".equals(endpoint.getRawPath()) || endpoint.getRawUserInfo() != null
                    || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null
                    || endpoint.getPort() == 0 || endpoint.getPort() > 65535
                    || maxBytes < 1 || maxBytes > 1024L * 1024 * 1024
                    || !inRange(retention, Duration.ofMillis(100), Duration.ofDays(30))
                    || queueCapacity < 1 || queueCapacity > 64 || senders < 1 || senders > 8
                    || !inRange(requestTimeout, Duration.ofMillis(100), Duration.ofSeconds(20))) {
                throw new IllegalArgumentException("Invalid snapshot delivery configuration");
            }
        }

        private static boolean inRange(Duration value, Duration min, Duration max) {
            return value.compareTo(min) >= 0 && value.compareTo(max) <= 0;
        }

        @Override public String toString() { return "SnapshotStorageDelivery.Settings"; }
    }

    private final Settings settings;
    private final Set<String> trustedSelectors;
    private final SnapshotStorageClient client;
    private final ArrayBlockingQueue<Batch> inbox;
    private final ExecutorService senders;
    private final ExecutorCompletionService<Sent> completion;
    private final Map<String, Task> entries = new LinkedHashMap<>();
    private final LongAdder dropped = new LongAdder();
    private final Object intake = new Object();
    private final Thread writer;
    private volatile boolean accepting = true;
    private long usedBytes;
    private int inFlight;
    private long reportedDrops;
    private long nextReport = System.nanoTime();
    private SnapshotSpool spool;

    public SnapshotStorageDelivery(Settings settings, Set<String> trustedSelectors) {
        this.settings = settings;
        this.trustedSelectors = Set.copyOf(trustedSelectors);
        inbox = new ArrayBlockingQueue<>(settings.queueCapacity());
        client = new SnapshotStorageClient(settings);
        senders = Executors.newFixedThreadPool(settings.senders(),
                Thread.ofPlatform().daemon().name("ngwi-snapshot-send-", 0).factory());
        completion = new ExecutorCompletionService<>(senders);
        writer = Thread.ofPlatform().daemon().name("ngwi-snapshot-spool").start(this::work);
    }

    boolean offer(List<Capture> captures, Map<BankOperation, SnapshotSampler.Reservation> reservations) {
        synchronized (intake) {
            if (accepting && inbox.offer(new Batch(captures, Map.copyOf(reservations)))) return true;
        }
        dropped.add(captures.size());
        return false;
    }

    public long droppedSnapshots() {
        return dropped.sum();
    }

    boolean accepting() {
        return accepting;
    }

    private void work() {
        try (var directory = new SnapshotSpool(settings.directory())) {
            spool = directory;
            for (var file : spool.recover()) {
                if (entries.putIfAbsent(file.id(), new Task(file, null)) != null) {
                    throw new IOException("Duplicate recovered snapshot spool entry");
                }
                usedBytes += file.size();
            }
            while (accepting || !inbox.isEmpty()) {
                finishSends();
                expireEntries();
                if (accepting) dispatch();
                Batch batch = inbox.poll(50, TimeUnit.MILLISECONDS);
                if (batch != null) publish(batch);
                if (System.nanoTime() - nextReport >= 0) reportDrops();
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException error) {
            LOG.error("Snapshot spool stopped after a storage error");
        } finally {
            stopIntake();
            Batch unsaved;
            while ((unsaved = inbox.poll()) != null) dropped.add(unsaved.captures().size());
            senders.shutdownNow();
            client.close();
            entries.clear();
            reportDrops();
        }
    }

    private void publish(Batch batch) throws IOException {
        int index = 0;
        try {
            for (; index < batch.captures().size(); index++) {
                var submission = SnapshotSubmission.from(batch.captures().get(index), index);
                var reservation = submission.outcome() == Outcome.SUCCESS ? batch.reservations().get(submission.operation()) : null;
                byte[] payload = JSON.writeValueAsBytes(submission);
                String id = id(submission);
                if (entries.size() >= SnapshotSpool.MAX_FILES || payload.length > SnapshotSpool.MAX_PAYLOAD
                        || payload.length > settings.maxBytes() - usedBytes || entries.containsKey(id)) {
                    dropped.increment();
                    release(reservation);
                    continue;
                }
                var file = spool.publish(id, payload);
                entries.put(id, new Task(file, reservation));
                usedBytes += file.size();
            }
        } catch (IOException | RuntimeException error) {
            dropped.add(batch.captures().size() - index);
            throw error;
        }
    }

    private void finishSends() throws IOException, InterruptedException {
        for (var future = completion.poll(); future != null; future = completion.poll()) {
            Sent sent;
            try {
                sent = future.get();
            } catch (java.util.concurrent.ExecutionException error) {
                throw new IOException("Snapshot sender stopped");
            }
            inFlight--;
            var task = sent.task();
            task.inFlight = false;
            switch (sent.result()) {
                case ACKNOWLEDGED -> {
                    finalizeSuccess(task.claim);
                    remove(task);
                }
                case REJECTED -> reject(task);
                case RETRY -> task.retry();
            }
        }
    }

    private void expireEntries() throws IOException {
        var cutoff = Instant.now().minus(settings.retention());
        var pending = entries.values().iterator();
        while (pending.hasNext()) {
            var task = pending.next();
            if (task.claim != null && task.claim.expired()) task.claim = null;
            if (!task.inFlight && !task.file.publishedAt().isAfter(cutoff)) {
                release(task.claim);
                spool.remove(task.file);
                usedBytes -= task.file.size();
                pending.remove();
                if (!task.file.rejected()) dropped.increment();
            }
        }
    }

    private void dispatch() throws IOException {
        for (var task : entries.values()) {
            if (inFlight >= settings.senders()) return;
            if (task.file.rejected() || task.inFlight || System.nanoTime() - task.nextAttempt < 0) continue;
            byte[] payload = spool.read(task.file);
            var submission = validate(task.file.id(), payload);
            if (submission == null) {
                reject(task);
                continue;
            }
            task.inFlight = true;
            inFlight++;
            completion.submit(() -> new Sent(task, client.send(submission.snapshot(), submission.observationNo(), payload)));
        }
    }

    private VerifiedSubmission validate(String id, byte[] payload) {
        if (payload.length > SnapshotSpool.MAX_PAYLOAD) return null;
        try {
            var info = JSON.readValue(payload, SnapshotSubmission.class);
            if (!id.equals(id(info)) || info.observationNo() < 0
                    || info.observationNo() >= HtmlSnapshotCollector.MAX_SNAPSHOTS) return null;
            return HtmlSnapshotCollector.verifyForStorage(info.run(), Instant.parse(info.observedAt()), info.operation(),
                    info.pageRole(), info.outcome(), info.projection(), info.structuralSha256(), trustedSelectors)
                    .map(snapshot -> new VerifiedSubmission(snapshot, info.observationNo())).orElse(null);
        } catch (RuntimeException error) {
            return null;
        }
    }

    private void reject(Task task) throws IOException {
        release(task.claim);
        task.claim = null;
        task.file = spool.reject(task.file);
        dropped.increment();
    }

    private void remove(Task task) throws IOException {
        spool.remove(task.file);
        entries.remove(task.file.id());
        usedBytes -= task.file.size();
    }

    private static String id(SnapshotSubmission submission) {
        return submission.run().runId() + "-" + submission.observationNo();
    }

    private static void release(SnapshotSampler.Reservation claim) {
        if (claim == null) return;
        try {
            claim.releaseAfterStorage();
        } catch (RuntimeException ignored) {
            // Reservation leases expire independently of delivery.
        }
    }

    private static void finalizeSuccess(SnapshotSampler.Reservation claim) {
        if (claim == null || claim.expired()) return;
        try {
            claim.deliveredAfterStorage();
        } catch (RuntimeException ignored) {
            // A sampling backend error does not change a durable storage acknowledgment.
        }
    }

    private void reportDrops() {
        nextReport = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        long count = dropped.sum();
        if (count != reportedDrops) {
            LOG.warn("Snapshot evidence dropped or quarantined count={}", count - reportedDrops);
            reportedDrops = count;
        }
    }

    private void stopIntake() {
        synchronized (intake) {
            accepting = false;
        }
    }

    @Override public void close() {
        stopIntake();
        try {
            if (!writer.join(Duration.ofSeconds(4))) LOG.warn("Snapshot spool shutdown exceeded its wait limit");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private record Batch(List<Capture> captures, Map<BankOperation, SnapshotSampler.Reservation> reservations) {}
    private record Sent(Task task, SnapshotStorageClient.Result result) {}
    private record VerifiedSubmission(HtmlSnapshot snapshot, int observationNo) {}

    private static final class Task {
        private SnapshotSpool.FileEntry file;
        private SnapshotSampler.Reservation claim;
        private long nextAttempt = System.nanoTime();
        private int attempts;
        private boolean inFlight;

        private Task(SnapshotSpool.FileEntry file, SnapshotSampler.Reservation claim) {
            this.file = file;
            this.claim = claim;
        }

        private void retry() {
            long capMillis = Math.min(60_000, 500L << Math.min(attempts++, 7));
            long delayMillis = ThreadLocalRandom.current().nextLong(capMillis / 2, capMillis + 1);
            nextAttempt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMillis);
        }
    }
}
