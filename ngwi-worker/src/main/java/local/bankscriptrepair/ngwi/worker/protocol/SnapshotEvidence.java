package local.bankscriptrepair.ngwi.worker.protocol;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Policy;
import local.bankscriptrepair.hintsdk.HtmlSnapshot;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector.Capture;
import local.bankscriptrepair.hintsdk.RunEvidence;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.ValueDeserializer;

/** Optional evidence is validated independently so it cannot invalidate the banking result. */
public final class SnapshotEvidence {
    private static final int MAX_ENCODED_CHARS = 512 * 1024;
    public static final Set<BankOperation> OPERATIONS = Set.of(
            BankOperation.LOGIN, BankOperation.GET_ACCOUNTS, BankOperation.GET_TRANSACTIONS);

    private SnapshotEvidence() {}

    private static final class TraceReader {
        private static final ObjectReader INSTANCE = WorkerProtocol.JSON.readerFor(RunEvidence.Trace.class)
                .with(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES);
    }

    public record Plan(Policy policy, Set<BankOperation> successes, Instant issuedAt, Duration remaining) {
        public Plan {
            Objects.requireNonNull(policy);
            Objects.requireNonNull(issuedAt);
            successes = Set.copyOf(successes);
            if (!OPERATIONS.containsAll(successes) || remaining.isNegative() || remaining.isZero()
                    || remaining.compareTo(Duration.ofMinutes(2)) > 0) {
                throw new IllegalArgumentException("Invalid evidence plan");
            }
        }

        public Instant expiresAt() {
            return issuedAt.plus(remaining);
        }

        /** Convert the wire cutoff once. The supervisor's monotonic deadline remains authoritative. */
        public LongSupplier workerTimeLeft() {
            long starting = System.nanoTime();
            Duration untilCutoff = Duration.between(Instant.now(), expiresAt());
            long budget = untilCutoff.isNegative() ? 0
                    : (untilCutoff.compareTo(remaining) > 0 ? remaining : untilCutoff).toNanos();
            return () -> budget - (System.nanoTime() - starting);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record Batch(HtmlSnapshot.RunIdentity run, List<Entry> snapshots,
                         @tools.jackson.databind.annotation.JsonDeserialize(using = OptionalField.class)
                         String timeline) {}

    private record Entry(Instant observedAt, BankOperation operation, PageRole role, Outcome outcome,
                         String projection, String hash) {
        static Entry from(Capture capture) {
            var snapshot = capture.snapshot();
            return new Entry(snapshot.observedAt(), snapshot.operation(), snapshot.pageRole(), snapshot.outcome(),
                    capture.projection(), snapshot.structuralSha256());
        }
    }

    public static HtmlSnapshot.RunIdentity identity(WorkerRequest request) {
        var script = request.script();
        return new HtmlSnapshot.RunIdentity(request.runId(), script.bankId(), script.scriptVersion(),
                script.artifactRevision(), script.artifactDigest());
    }

    public static String encode(WorkerRequest request, List<Capture> captures) {
        return encode(request, captures, null);
    }

    public static String encode(WorkerRequest request, List<Capture> captures, RunEvidence.Trace trace) {
        if (request.evidence() == null || (captures.isEmpty() && trace == null)) return null;
        try {
            var entries = captures.stream().sorted(Comparator.comparing(c -> c.snapshot().outcome() != Outcome.FAILURE))
                    .map(Entry::from).toList();
            String timeline = trace != null && request.protocolVersion() == WorkerRequest.TIMELINE_PROTOCOL_VERSION
                    ? WorkerProtocol.JSON.writeValueAsString(trace) : null;
            String encoded = WorkerProtocol.JSON.writeValueAsString(new Batch(identity(request), entries, timeline));
            if (encoded.length() <= MAX_ENCODED_CHARS) return encoded;
            String snapshots = WorkerProtocol.JSON.writeValueAsString(new Batch(identity(request), entries, null));
            return snapshots.length() <= MAX_ENCODED_CHARS ? snapshots : null;
        } catch (RuntimeException error) {
            return null;
        }
    }

    public static List<HtmlSnapshot> decode(WorkerRequest request, WorkerResult result) {
        return decodeCaptures(request, result).stream().map(Capture::snapshot).toList();
    }

    public static RunEvidence.Trace decodeTrace(WorkerRequest request, WorkerResult result) {
        if (result.protocolVersion() != WorkerRequest.TIMELINE_PROTOCOL_VERSION || result.evidence() == null
                || request.evidence() == null || !request.runId().equals(result.runId())
                || !request.script().equals(result.script()) || result.evidence().length() > MAX_ENCODED_CHARS) return null;
        try {
            var batch = WorkerProtocol.JSON.readValue(result.evidence(), Batch.class);
            var script = result.script();
            var run = new HtmlSnapshot.RunIdentity(result.runId(), script.bankId(), script.scriptVersion(),
                    script.artifactRevision(), script.artifactDigest());
            if (!run.equals(batch.run()) || batch.timeline() == null || batch.timeline().length() > RunEvidence.MAX_BYTES)
                return null;
            RunEvidence.Trace trace = TraceReader.INSTANCE.readValue(batch.timeline());
            if (trace == null || (result.status() == WorkerResult.Status.SUCCESS && trace.failureKind() != null)
                    || trace.events().stream().anyMatch(event -> event.at().isBefore(request.evidence().issuedAt())
                    || event.at().isAfter(request.evidence().expiresAt()))) return null;
            return trace;
        } catch (RuntimeException | LinkageError ignored) {
            return null;
        }
    }

    public static List<Capture> decodeCaptures(WorkerRequest request, WorkerResult result) {
        String encoded = result.evidence();
        var plan = request.evidence();
        if (plan == null || encoded == null || encoded.length() > MAX_ENCODED_CHARS
                || !request.runId().equals(result.runId()) || !request.script().equals(result.script())) return List.of();
        try {
            var batch = WorkerProtocol.JSON.readValue(encoded, Batch.class);
            var identity = identity(request);
            if (!identity.equals(batch.run()) || batch.snapshots().size() > HtmlSnapshotCollector.MAX_SNAPSHOTS) {
                return List.of();
            }
            var successSeen = EnumSet.noneOf(BankOperation.class);
            var snapshots = new ArrayList<Capture>();
            int available = plan.policy().maxRunBytes();
            for (var entry : batch.snapshots()) {
                if (entry.observedAt().isBefore(plan.issuedAt()) || entry.observedAt().isAfter(plan.expiresAt())
                        || (entry.outcome() == Outcome.FAILURE && (result.status() == WorkerResult.Status.SUCCESS
                            || (result.status() == WorkerResult.Status.SCRIPT_FAILURE
                                && result.scriptFailure().operation() != entry.operation())))
                        || (entry.outcome() == Outcome.SUCCESS && (!plan.successes().contains(entry.operation())
                            || !successSeen.add(entry.operation())))) return List.of();
                Optional<Capture> capture = HtmlSnapshotCollector.verify(identity, entry.observedAt(), entry.operation(),
                        entry.role(), entry.outcome(), entry.projection(), entry.hash(), plan.policy());
                if (capture.isEmpty()) return List.of();
                var accepted = capture.orElseThrow();
                available -= accepted.size();
                if (available < 0) return List.of();
                snapshots.add(accepted);
            }
            return List.copyOf(snapshots);
        } catch (RuntimeException | LinkageError error) {
            return List.of();
        }
    }

    /** Keep the failure subset if success evidence would cause an otherwise valid result to overflow. */
    static String failureOnly(String encoded) {
        if (encoded.length() > MAX_ENCODED_CHARS) return null;
        try {
            var batch = WorkerProtocol.JSON.readValue(encoded, Batch.class);
            var failures = batch.snapshots().stream().filter(entry -> entry.outcome() == Outcome.FAILURE).toList();
            if (failures.isEmpty() || failures.size() == batch.snapshots().size()) return null;
            String timeline = batch.timeline();
            if (timeline != null) {
                try {
                    timeline = WorkerProtocol.JSON.writeValueAsString(
                            TraceReader.INSTANCE.<RunEvidence.Trace>readValue(timeline).withoutSnapshots());
                } catch (RuntimeException ignored) {
                    timeline = null;
                }
            }
            return WorkerProtocol.JSON.writeValueAsString(new Batch(batch.run(), failures, timeline));
        } catch (RuntimeException error) {
            return null;
        }
    }

    /** Ignore invalid optional field shapes without coercing them or exposing their contents. */
    public static final class OptionalField extends ValueDeserializer<String> {
        @Override public String deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                parser.skipChildren();
                return null;
            }
            String value = parser.getString();
            return value.length() <= MAX_ENCODED_CHARS ? value : null;
        }
    }
}
