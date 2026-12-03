package local.bankscriptrepair.ngwi.supervision;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;

/** Expired successes are reclaimed on reservation. A full table declines new keys. */
final class InMemorySnapshotSampler implements SnapshotSampler {
    private final long intervalNanos;
    private final int capacity;
    private final LongSupplier nanoTime;
    private final Map<Key, Entry> entries = new HashMap<>();

    InMemorySnapshotSampler(Duration interval, int capacity, LongSupplier nanoTime) {
        if (interval.isZero() || interval.isNegative() || interval.compareTo(Duration.ofDays(30)) > 0 || capacity < 1) {
            throw new IllegalArgumentException("Invalid success sampling interval or capacity");
        }
        intervalNanos = interval.toNanos();
        this.capacity = capacity;
        this.nanoTime = Objects.requireNonNull(nanoTime);
    }

    @Override public Optional<Reservation> reserve(Key key, Budget budget) {
        return reserve(key);
    }

    synchronized Optional<Reservation> reserve(Key key) {
        Objects.requireNonNull(key);
        long now = nanoTime.getAsLong();
        entries.values().removeIf(entry -> entry.delivered && now - entry.deliveredAt >= intervalNanos);
        if (entries.containsKey(key) || entries.size() >= capacity) return Optional.empty();
        var entry = new Entry();
        entries.put(key, entry);
        return Optional.of(new Reservation() {
            @Override public void delivered() {
                synchronized (InMemorySnapshotSampler.this) {
                    if (entries.get(key) == entry && !entry.delivered) {
                        entry.deliveredAt = nanoTime.getAsLong();
                        entry.delivered = true;
                    }
                }
            }

            @Override public void close() {
                synchronized (InMemorySnapshotSampler.this) {
                    if (!entry.delivered) entries.remove(key, entry);
                }
            }
        });
    }

    private static final class Entry {
        private boolean delivered;
        private long deliveredAt;
    }
}
