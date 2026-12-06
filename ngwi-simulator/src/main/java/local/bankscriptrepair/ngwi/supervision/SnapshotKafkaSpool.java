package local.bankscriptrepair.ngwi.supervision;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents.Observed;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents.ObservationEvent;

/** Accessed by Kafka delivery workers. The private spool owns files across process restarts. */
final class SnapshotKafkaSpool implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(SnapshotKafkaSpool.class);
    private static final Comparator<Entry> OLDEST = Comparator.comparing((Entry entry) -> entry.file.publishedAt())
            .thenComparing(entry -> entry.file.id());
    private static final Comparator<Entry> REPLAY_ORDER = Comparator.comparing((Entry entry) -> !entry.failure)
            .thenComparing(OLDEST);

    private final SnapshotKafkaDelivery.SpoolSettings settings;
    private final Set<String> trustedSelectors;
    private final LongConsumer dropped;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final Map<DropReason, Long> recentDrops = new EnumMap<>(DropReason.class);
    private long nextDropReport = System.nanoTime();
    private SnapshotSpool disk;
    private boolean openAttempted;
    private long bytes;
    private long successBytes;
    private int successes;
    private long retryAfter = System.nanoTime();

    SnapshotKafkaSpool(SnapshotKafkaDelivery.SpoolSettings settings, Set<String> trustedSelectors,
                       LongConsumer dropped) {
        this.settings = settings;
        this.trustedSelectors = Set.copyOf(trustedSelectors);
        this.dropped = dropped;
    }

    synchronized boolean hasPending() {
        return open() && !entries.isEmpty();
    }

    synchronized boolean append(ObservationEvent event, byte[] payload) {
        if (!open()) return recordDrop(DropReason.UNAVAILABLE);
        String id = fileId(event);
        boolean failure = event.observation().outcome() == Outcome.FAILURE;
        try {
            expire();
            if (entries.containsKey(id)) return recordDrop(DropReason.DUPLICATE);
            if (payload.length > settings.maxBytes()) return recordDrop(DropReason.CAPACITY);
            if (!failure && (successes >= settings.maxFiles() - Math.ceilDiv(settings.maxFiles(), 4)
                    || successBytes + payload.length > settings.maxBytes() - Math.ceilDiv(settings.maxBytes(), 4))) {
                return recordDrop(DropReason.CAPACITY);
            }
            if (failure) {
                // Avoid evicting useful evidence if eligible successes cannot free enough capacity.
                var evictable = entries.values().stream().filter(entry -> !entry.failure && !entry.inFlight)
                        .sorted(OLDEST).toList();
                long extraBytes = bytes + payload.length - settings.maxBytes();
                int extraFiles = entries.size() + 1 - settings.maxFiles();
                if (extraFiles > evictable.size() || extraBytes > evictable.stream()
                        .mapToLong(entry -> entry.file.size()).sum()) return recordDrop(DropReason.CAPACITY);
                for (Entry entry : evictable) {
                    if (fits(payload.length)) break;
                    drop(entry, DropReason.EVICTED_SUCCESS);
                }
            }
            if (!fits(payload.length)) return recordDrop(DropReason.CAPACITY);
            add(new Entry(disk.publish(id, payload), failure));
            return true;
        } catch (IOException | RuntimeException error) {
            disable();
            return recordDrop(DropReason.UNAVAILABLE);
        }
    }

    synchronized Replay take() {
        if (!open()) return null;
        try {
            expire();
            if (System.nanoTime() - retryAfter < 0) return null;
            while (true) {
                var next = entries.values().stream().filter(entry -> !entry.inFlight).min(REPLAY_ORDER);
                if (next.isEmpty()) return null;
                Entry entry = next.get();
                byte[] payload = disk.read(entry.file);
                var event = decode(entry.file, payload);
                if (event != null && entry.failure == (event.observation().outcome() == Outcome.FAILURE)) {
                    entry.inFlight = true;
                    return new Replay(entry.file.id(), event.topic(), event.observation().run().bankId(), payload);
                }
                drop(entry, DropReason.INVALID_ENTRY);
            }
        } catch (IOException | RuntimeException error) {
            disable();
            return null;
        }
    }

    synchronized void defer() {
        retryAfter = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    }

    synchronized void complete(Replay replay, boolean acknowledged) {
        Entry entry = entries.get(replay.id());
        if (disk == null || entry == null) return;
        try {
            if (acknowledged) remove(entry);
            else {
                entry.inFlight = false;
                defer();
            }
        } catch (IOException | RuntimeException error) {
            disable();
        }
    }

    private boolean open() {
        if (openAttempted) return disk != null;
        openAttempted = true;
        try {
            disk = new SnapshotSpool(settings.directory(), "kafka-");
            var files = disk.recover().stream().sorted(Comparator.comparing(SnapshotSpool.FileEntry::publishedAt)
                    .thenComparing(SnapshotSpool.FileEntry::id)).toList();
            for (var file : files) {
                boolean expired = expired(file, Instant.now());
                var event = file.rejected() || expired ? null : decode(file, disk.read(file));
                if (event == null) {
                    disk.remove(file);
                    recordDrop(expired ? DropReason.EXPIRED : DropReason.INVALID_ENTRY);
                } else {
                    add(new Entry(file, event.observation().outcome() == Outcome.FAILURE));
                }
            }
            trimRecovered();
        } catch (IOException | RuntimeException error) {
            disable();
        }
        return disk != null;
    }

    private void trimRecovered() throws IOException {
        // A restart can lower limits. Evict oldest successes before touching failures.
        for (Entry entry : entries.values().stream().sorted(Comparator.comparing((Entry entry) -> entry.failure).thenComparing(OLDEST)).toList()) {
            boolean overSuccessLimit = successes > settings.maxFiles() - Math.ceilDiv(settings.maxFiles(), 4)
                    || successBytes > settings.maxBytes() - Math.ceilDiv(settings.maxBytes(), 4);
            if (entries.size() <= settings.maxFiles() && bytes <= settings.maxBytes() && !overSuccessLimit) break;
            drop(entry, DropReason.CAPACITY);
        }
    }

    private ObservationEvent decode(SnapshotSpool.FileEntry file, byte[] payload) {
        if (payload.length != file.size() || payload.length > SnapshotSpool.MAX_PAYLOAD) return null;
        try {
            var json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(payload)).toString();
            var tree = SnapshotReceipts.JSON.readTree(json);
            if (tree == null || !tree.isObject()) return null;
            ObservationEvent event = tree.path("schemaVersion").asInt() == 2
                    ? SnapshotReceipts.JSON.treeToValue(tree, SnapshotKafkaEvents.ClassifiedObservation.class)
                    : SnapshotReceipts.JSON.treeToValue(tree, Observed.class);
            if (event == null || event.observation() == null || event.observation().run() == null) return null;
            var input = event.observation();
            if (!event.matchesIdentity(input.run().bankId()) || input.observationNo() < 0
                    || input.observationNo() >= HtmlSnapshotCollector.MAX_SNAPSHOTS || !file.id().equals(fileId(event))
                    || input.observedAt() == null) return null;
            return HtmlSnapshotCollector.verifyForStorage(input.run(), Instant.parse(input.observedAt()),
                    input.operation(), input.pageRole(), input.outcome(), input.projection(),
                    input.structuralSha256(), trustedSelectors).isPresent() ? event : null;
        } catch (IOException | IllegalArgumentException | java.time.DateTimeException
                 | tools.jackson.core.JacksonException error) {
            return null;
        }
    }

    private static String fileId(ObservationEvent event) {
        return event.observation().run().runId() + "-" + event.observation().observationNo();
    }

    private boolean fits(int size) {
        return entries.size() < settings.maxFiles() && bytes + size <= settings.maxBytes();
    }

    private void expire() throws IOException {
        Instant now = Instant.now();
        for (Entry entry : entries.values().stream().filter(candidate -> !candidate.inFlight
                && expired(candidate.file, now)).toList()) {
            drop(entry, DropReason.EXPIRED);
        }
    }

    private boolean expired(SnapshotSpool.FileEntry file, Instant now) {
        return Duration.between(file.publishedAt(), now).compareTo(settings.retention()) >= 0;
    }

    private void add(Entry entry) {
        entries.put(entry.file.id(), entry);
        bytes += entry.file.size();
        if (!entry.failure) {
            successes++;
            successBytes += entry.file.size();
        }
    }

    private void remove(Entry entry) throws IOException {
        disk.remove(entry.file);
        entries.remove(entry.file.id());
        bytes -= entry.file.size();
        if (!entry.failure) {
            successes--;
            successBytes -= entry.file.size();
        }
    }

    private void drop(Entry entry, DropReason reason) throws IOException {
        remove(entry);
        recordDrop(reason);
    }

    private boolean recordDrop(DropReason reason) {
        dropped.accept(1);
        recentDrops.merge(reason, 1L, Long::sum);
        if (System.nanoTime() - nextDropReport >= 0) reportDrops();
        return false;
    }

    private void reportDrops() {
        if (recentDrops.isEmpty()) return;
        LOG.warn("Snapshot Kafka spool discards {}", recentDrops);
        recentDrops.clear();
        nextDropReport = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
    }

    private void disable() {
        LOG.warn("Snapshot Kafka disk fallback disabled because the spool could not be used safely");
        close();
    }

    @Override public synchronized void close() {
        openAttempted = true;
        reportDrops();
        if (disk == null) return;
        try {
            disk.close();
        } catch (IOException error) {
            LOG.warn("Snapshot Kafka spool lock could not be closed cleanly");
        } finally {
            disk = null;
            entries.clear();
        }
    }

    private enum DropReason { CAPACITY, EVICTED_SUCCESS, EXPIRED, INVALID_ENTRY, UNAVAILABLE, DUPLICATE }

    private static final class Entry {
        final SnapshotSpool.FileEntry file;
        final boolean failure;
        boolean inFlight;

        Entry(SnapshotSpool.FileEntry file, boolean failure) {
            this.file = file;
            this.failure = failure;
        }
    }

    record Replay(String id, String topic, String key, byte[] payload) {}
}
