package local.bankscriptrepair.hintsdk;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver;

/** One run's evidence. Use on the same thread as the bank operation. */
public final class HtmlSnapshotCollector implements BankOperationObserver {
    public static final int MAX_SNAPSHOTS = 16;
    public static final int MAX_STORED_HTML_BYTES = 128 * 1024;
    private final HtmlSnapshot.RunIdentity run;
    private final Policy policy;
    private final LongSupplier remainingExecutionNanos;
    private final LongSupplier nanoTime;
    private final Set<BankOperation> sampledSuccesses;
    private final List<Capture> captures = new ArrayList<>();
    private int capturedBytes;
    private int capturedCount;

    /** The caller supplies remaining time from its existing deadline in this process. */
    public HtmlSnapshotCollector(HtmlSnapshot.RunIdentity run, Policy policy, LongSupplier remainingExecutionNanos) {
        this(run, policy, remainingExecutionNanos, System::nanoTime, null);
    }

    HtmlSnapshotCollector(HtmlSnapshot.RunIdentity run, Policy policy, LongSupplier remainingExecutionNanos,
                          LongSupplier nanoTime) {
        this(run, policy, remainingExecutionNanos, nanoTime, null);
    }

    public HtmlSnapshotCollector(HtmlSnapshot.RunIdentity run, Policy policy, LongSupplier remainingExecutionNanos,
                                 Set<BankOperation> sampledSuccesses) {
        this(run, policy, remainingExecutionNanos, System::nanoTime, Set.copyOf(sampledSuccesses));
    }

    private HtmlSnapshotCollector(HtmlSnapshot.RunIdentity run, Policy policy, LongSupplier remainingExecutionNanos,
                                  LongSupplier nanoTime, Set<BankOperation> sampledSuccesses) {
        this.run = Objects.requireNonNull(run);
        this.policy = Objects.requireNonNull(policy);
        this.remainingExecutionNanos = Objects.requireNonNull(remainingExecutionNanos);
        this.nanoTime = Objects.requireNonNull(nanoTime);
        this.sampledSuccesses = sampledSuccesses;
    }

    @Override public Optional<Policy> policy() {
        return Optional.of(policy);
    }

    public List<HtmlSnapshot> snapshots() {
        return captures.stream().map(Capture::snapshot).toList();
    }

    /** Only the sanitized structural projection is needed on the wire. */
    public List<Capture> captures() {
        return List.copyOf(captures);
    }

    @Override public Pending capture(BankOperation operation, PageRole pageRole, Source source) {
        return capture(operation, pageRole, Outcome.SUCCESS, source);
    }

    @Override public Pending capture(BankOperation operation, PageRole pageRole, Outcome intended, Source source) {
        if (!matches(operation, pageRole) || (intended == Outcome.SUCCESS
                && (!fits(1) || (sampledSuccesses != null && (!sampledSuccesses.contains(operation)
                || captures.stream().anyMatch(capture -> capture.snapshot().operation() == operation
                        && capture.snapshot().outcome() == Outcome.SUCCESS)))))) {
            return Pending.NONE;
        }
        try {
            long timeout = policy.captureTimeout().toNanos();
            if (remainingExecutionNanos.getAsLong() <= timeout + policy.headroom().toNanos()) {
                return Pending.NONE;
            }
            long started = nanoTime.getAsLong();
            var projection = source.read(Duration.ofNanos(timeout));
            if (projection.isEmpty() || expired(started, timeout)) {
                return Pending.NONE;
            }
            String structure = projection.orElseThrow();
            String html = DomSanitizer.render(structure, policy);
            if (html == null) {
                return Pending.NONE;
            }
            String hash = structuralHash(html);
            int size = Math.max(html.length(), structure.length());
            if (expired(started, timeout) || !reserve(size, intended)) {
                return Pending.NONE;
            }
            Instant observedAt = Instant.now();
            return new Pending() {
                private boolean completed;

                @Override public void complete(Outcome outcome) {
                    if (!completed) {
                        completed = true;
                        var snapshot = new HtmlSnapshot(run, observedAt, operation, pageRole, outcome, html, hash);
                        captures.add(new Capture(snapshot, structure));
                    }
                }
            };
        } catch (RuntimeException | LinkageError failure) {
            return Pending.NONE;
        }
    }

    private boolean reserve(int size, Outcome outcome) {
        if (outcome == Outcome.FAILURE && !fits(size)) {
            int reclaimable = captures.stream().filter(capture -> capture.snapshot().outcome() == Outcome.SUCCESS)
                    .mapToInt(Capture::size).sum();
            if (reclaimable == 0 || size > policy.maxRunBytes() - capturedBytes + reclaimable) return false;
            for (int i = captures.size() - 1; i >= 0 && !fits(size); i--) {
                var existing = captures.get(i);
                if (existing.snapshot().outcome() == Outcome.SUCCESS) {
                    captures.remove(i);
                    capturedCount--;
                    capturedBytes -= existing.size();
                }
            }
        }
        if (!fits(size)) return false;
        capturedCount++;
        capturedBytes += size;
        return true;
    }

    private boolean fits(int bytes) {
        return capturedCount < MAX_SNAPSHOTS && bytes <= policy.maxRunBytes() - capturedBytes;
    }

    public record Capture(HtmlSnapshot snapshot, String projection) {
        public int size() {
            return Math.max(snapshot.sanitizedHtml().length(), projection.length());
        }

        @Override public String toString() {
            return "Capture[" + snapshot + "]";
        }
    }

    public static Optional<Capture> verify(HtmlSnapshot.RunIdentity run, Instant observedAt, BankOperation operation,
            PageRole role, Outcome outcome, String projection, String hash, Policy policy) {
        return verify(run, observedAt, operation, role, outcome, projection, hash, policy.trustedSelectors(),
                policy.maxNodes(), policy.maxDepth(), policy.maxSnapshotBytes());
    }

    /** Revalidates an exported projection without access to the capture alias key. */
    public static Optional<HtmlSnapshot> verifyForStorage(HtmlSnapshot.RunIdentity run, Instant observedAt,
            BankOperation operation, PageRole role, Outcome outcome, String projection, String hash,
            Set<String> trustedSelectors) {
        return verify(run, observedAt, operation, role, outcome, projection, hash, trustedSelectors,
                10_000, 64, MAX_STORED_HTML_BYTES).map(Capture::snapshot);
    }

    private static Optional<Capture> verify(HtmlSnapshot.RunIdentity run, Instant observedAt, BankOperation operation,
            PageRole role, Outcome outcome, String projection, String hash, Set<String> trustedSelectors,
            int maxNodes, int maxDepth, int maxBytes) {
        if (!matches(operation, role) || observedAt == null || outcome == null || projection == null) {
            return Optional.empty();
        }
        String html = DomSanitizer.render(projection, trustedSelectors, maxNodes, maxDepth, maxBytes);
        if (html == null || !structuralHash(html).equals(hash)) {
            return Optional.empty();
        }
        return Optional.of(new Capture(new HtmlSnapshot(run, observedAt, operation, role, outcome, html, hash), projection));
    }

    private static boolean matches(BankOperation operation, PageRole pageRole) {
        return (operation == BankOperation.LOGIN && pageRole == PageRole.LOGIN_FORM)
                || (operation == BankOperation.GET_ACCOUNTS && pageRole == PageRole.ACCOUNTS)
                || (operation == BankOperation.GET_TRANSACTIONS && pageRole == PageRole.TRANSACTIONS);
    }

    private boolean expired(long started, long timeout) {
        return nanoTime.getAsLong() - started >= timeout || remainingExecutionNanos.getAsLong() <= 0;
    }

    private static String structuralHash(String html) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(("ngwi-html-structure-v1\n" + html).getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }
}
