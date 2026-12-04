package local.bankscriptrepair.ngwi.supervision;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;

/** Pending leases and delivered cooldowns expire independently. */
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

    synchronized Optional<Reservation> reserve(Key key) {
        return reserve(key, null);
    }

    @Override public synchronized Optional<Reservation> reserve(Key key, Budget budget) {
        Objects.requireNonNull(key);
        long now = nanoTime.getAsLong();
        entries.values().removeIf(entry -> entry.delivered ? now - entry.deliveredAt >= intervalNanos
                : entry.expired(now));
        if (entries.containsKey(key) || entries.size() >= capacity) return Optional.empty();
        var entry = new Entry(budget == null ? null : budget.leaseEnd());
        if (entry.expired(now)) return Optional.empty();
        entries.put(key, entry);
        return Optional.of(new Reservation() {
            @Override public void delivered() {
                synchronized (InMemorySnapshotSampler.this) {
                    long deliveredAt = nanoTime.getAsLong();
                    if (entries.get(key) == entry && !entry.delivered && !entry.expired(deliveredAt)) {
                        entry.deliveredAt = deliveredAt;
                        entry.delivered = true;
                    }
                }
            }

            @Override public boolean expired() {
                return entry.expired(nanoTime.getAsLong());
            }

            @Override public void close() {
                synchronized (InMemorySnapshotSampler.this) {
                    if (!entry.delivered) entries.remove(key, entry);
                }
            }
        });
    }

    private static final class Entry {
        private final Long leaseEnd;
        private boolean delivered;
        private long deliveredAt;

        private Entry(Long leaseEnd) {
            this.leaseEnd = leaseEnd;
        }

        private boolean expired(long now) {
            return leaseEnd != null && now - leaseEnd >= 0;
        }
    }
}
