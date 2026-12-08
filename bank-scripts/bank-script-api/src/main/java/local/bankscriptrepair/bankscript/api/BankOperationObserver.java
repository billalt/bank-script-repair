package local.bankscriptrepair.bankscript.api;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Optional, synchronous evidence hook. Implementations receive only a sanitized DOM projection. */
public interface BankOperationObserver {
    BankOperationObserver DISABLED = new BankOperationObserver() {};

    default Optional<Policy> policy() {
        return Optional.empty();
    }

    default Pending capture(BankOperation operation, PageRole pageRole, Source source) {
        return Pending.NONE;
    }

    /** A success can be skipped before accessing the page. A staged success can still finish as a failure. */
    default Pending capture(BankOperation operation, PageRole pageRole, Outcome intended, Source source) {
        return capture(operation, pageRole, source);
    }

    default Pending capture(BankOperation operation, PageRole role, Outcome intended, int document, Source source) {
        return capture(operation, role, intended, source);
    }

    default boolean telemetryEnabled() { return false; }

    default void telemetry(BankOperation operation, PageRole role, FrameRole frame, int document,
                           EvidenceKind kind, Integer count) {}

    enum PageRole { LOGIN_FORM, ACCOUNTS, TRANSACTIONS }
    enum Outcome { SUCCESS, FAILURE }
    enum FrameRole { MAIN, CHILD, UNKNOWN }
    enum EvidenceKind {
        NAVIGATION_STARTED, NAVIGATION_OK, NAVIGATION_FAILED, NAVIGATION_TIMEOUT, DOCUMENT_CHANGED,
        LOCATOR_READ, MATCH_COUNT, FILL, WAIT_STARTED, WAIT_OK, WAIT_TIMEOUT, WAIT_FAILED,
        CAPTURE_PENDING, CAPTURED, CAPTURE_SKIPPED, CAPTURE_UNAVAILABLE, CAPTURE_BUDGET,
        CAPTURE_NOT_RESERVED, CAPTURE_ALREADY_RETAINED
    }

    @FunctionalInterface
    interface Source {
        Optional<String> read(Duration budget);
    }

    @FunctionalInterface
    interface Pending {
        Pending NONE = outcome -> {};
        void complete(Outcome outcome);
    }

    /** Enable explicitly with independently trusted selector literals and a stable, private key. */
    record Policy(Duration captureTimeout, Duration headroom, int maxNodes, int maxDepth,
                  int maxSnapshotBytes, int maxRunBytes, Set<String> trustedSelectors, byte[] aliasKey) {
        private static final Pattern SELECTOR = Pattern.compile("[A-Za-z_][A-Za-z0-9_-]{0,63}");

        public Policy {
            Objects.requireNonNull(captureTimeout, "captureTimeout");
            Objects.requireNonNull(headroom, "headroom");
            trustedSelectors = Set.copyOf(trustedSelectors);
            if (captureTimeout.compareTo(Duration.ofMillis(1)) < 0
                    || captureTimeout.compareTo(Duration.ofSeconds(1)) > 0
                    || headroom.isNegative() || headroom.compareTo(Duration.ofSeconds(5)) > 0
                    || maxNodes < 1 || maxNodes > 10_000 || maxDepth < 1 || maxDepth > 64
                    || maxSnapshotBytes < 1 || maxSnapshotBytes > 128 * 1024
                    || maxRunBytes < maxSnapshotBytes || maxRunBytes > 512 * 1024
                    || aliasKey == null || aliasKey.length != 32 || trustedSelectors.size() > 512
                    || trustedSelectors.stream().anyMatch(token -> !SELECTOR.matcher(token).matches()
                            || token.startsWith("ngwi-alias-"))) {
                throw new IllegalArgumentException("Invalid snapshot policy");
            }
            aliasKey = aliasKey.clone();
        }

        public static Policy defaults(Set<String> trustedSelectors, byte[] aliasKey) {
            return new Policy(Duration.ofMillis(100), Duration.ofMillis(25), 2000, 48,
                    64 * 1024, 128 * 1024, trustedSelectors, aliasKey);
        }

        @Override public byte[] aliasKey() {
            return aliasKey.clone();
        }

        @Override public String toString() {
            return "SnapshotPolicy[captureTimeout=" + captureTimeout + ", headroom=" + headroom + "]";
        }
    }
}
