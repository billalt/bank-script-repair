package local.bankscriptrepair.ngwi.supervision;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeoutException;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.hintsdk.SnapshotKafkaEvents.Stored;

/** One reservation per versioned artifact and operation until delivery or release. */
public interface SnapshotSampler {
    record Key(String bankId, String scriptVersion, String artifactDigest, BankOperation operation) {}

    Optional<Reservation> reserve(Key key, Budget budget);

    /** One wait allowance shared by all sampling commands for an admitted run. */
    final class Budget {
        private static final long MAX_WAIT = Duration.ofMillis(150).toNanos();
        private final Deadline deadline;
        private final Duration cleanupTimeout;
        private final long headroom;
        private long waitLeft = MAX_WAIT;

        Budget(Deadline deadline, Duration cleanupTimeout, Duration headroom) {
            this.deadline = deadline;
            this.cleanupTimeout = cleanupTimeout;
            this.headroom = headroom.toNanos();
        }

        long waitNanos(Duration commandTimeout) throws TimeoutException {
            return Math.min(waitLeft, Math.min(commandTimeout.toNanos(), Math.max(0, deadline.remaining() - headroom)));
        }

        void charge(long elapsedNanos) {
            waitLeft = Math.max(0, waitLeft - elapsedNanos);
        }

        long leaseMillis() throws TimeoutException {
            deadline.remaining();
            return Math.ceilDiv(leaseEnd() - System.nanoTime(), 1_000_000);
        }

        long leaseEnd() {
            return deadline.expires() + cleanupTimeout.toNanos();
        }
    }

    interface Reservation extends AutoCloseable {
        void delivered();
        default void deliveredAfterStorage() { delivered(); }
        default void releaseAfterStorage() { close(); }
        default void bindReceipt(Stored receipt) {}
        default boolean expired() { return false; }
        @Override void close();
    }
}
