package local.bankscriptrepair.hintsdk;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.EvidenceKind;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.FrameRole;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;

/** Structural and typed evidence only. No browser strings are accepted. */
public record RunEvidence(int schemaVersion, int sanitizerVersion, HtmlSnapshot.RunIdentity run,
                          Terminal terminal, Trace trace, List<Observation> observations) {
    public static final String OBSERVED = "ngwi.run-evidence.observed.v1";
    public static final String STORED = "ngwi.run-evidence.stored.v1";
    public static final int MAX_BYTES = 32 * 1024;
    public static final int MAX_EVENTS = 64;
    private static final Instant LAST_TIME = Instant.parse("9999-12-31T23:59:59.999999999Z");

    public enum Terminal { SUCCESS, SCRIPT_FAILURE, WORKER_FAILURE }
    public enum FailureKind { BANK_SCRIPT, RUNTIME, LINKAGE, ASSERTION, OTHER }
    public enum CodeSite { SCRIPT_ENTRY, SDK, WORKER }

    public record Frame(CodeSite site, int line) {
        public Frame {
            Objects.requireNonNull(site);
            if (line < 1 || line > 65535) throw invalid();
        }
    }

    public record Event(int sequence, Instant at, BankOperation operation, PageRole pageRole, FrameRole frameRole,
                        int document, EvidenceKind kind, Integer count) {
        public Event {
            if (sequence < 0 || sequence >= MAX_EVENTS || !validTime(at) || operation == null || pageRole == null
                    || frameRole == null || document < 0 || document > 65535 || kind == null
                    || (kind == EvidenceKind.MATCH_COUNT) != (count != null)
                    || (count != null && (count < 0 || count > 10000))) throw invalid();
        }
    }

    public record Trace(List<Event> events, boolean truncated, boolean snapshotsOmitted, FailureKind failureKind,
                        List<Frame> frames) {
        public Trace {
            events = List.copyOf(events);
            frames = List.copyOf(frames);
            if (events.size() > MAX_EVENTS || frames.size() > 4 || (failureKind == null && !frames.isEmpty())) throw invalid();
            for (int i = 0; i < events.size(); i++) {
                if (events.get(i).sequence() != i) throw invalid();
            }
        }

        public boolean hasUnlinkedCaptures(List<Observation> observations) {
            var captured = events.stream().filter(event -> event.kind() == EvidenceKind.CAPTURED).toList();
            return captured.size() != observations.size()
                    || captured.stream().anyMatch(event -> observations.stream().filter(ref -> ref.matches(event)).count() != 1)
                    || observations.stream().anyMatch(ref -> captured.stream().filter(ref::matches).count() != 1);
        }

        public Trace withoutSnapshots() {
            return new Trace(events, truncated, true, failureKind, frames);
        }
    }

    public record Observation(int observationNo, Instant at, BankOperation operation, PageRole pageRole,
                              Outcome outcome, String structuralSha256) {
        public Observation {
            if (observationNo < 0 || observationNo >= HtmlSnapshotCollector.MAX_SNAPSHOTS || !validTime(at)
                    || operation == null || pageRole == null || outcome == null
                    || structuralSha256 == null || !structuralSha256.matches("[a-f0-9]{64}")) throw invalid();
        }

        public boolean matches(Event event) {
            return event.kind() == EvidenceKind.CAPTURED && event.frameRole() == FrameRole.MAIN
                    && at.equals(event.at()) && operation == event.operation() && pageRole == event.pageRole();
        }

        public static Observation from(int number, HtmlSnapshot snapshot) {
            return new Observation(number, snapshot.observedAt(), snapshot.operation(), snapshot.pageRole(),
                    snapshot.outcome(), snapshot.structuralSha256());
        }
    }

    public RunEvidence {
        observations = List.copyOf(observations);
        if (schemaVersion != 1 || sanitizerVersion != 1 || run == null || terminal == null || trace == null
                || observations.size() > HtmlSnapshotCollector.MAX_SNAPSHOTS
                || (terminal == Terminal.SUCCESS && trace.failureKind() != null)) throw invalid();
        var numbers = new HashSet<Integer>();
        for (var entry : observations) {
            if (!numbers.add(entry.observationNo()) || (terminal == Terminal.SUCCESS && entry.outcome() == Outcome.FAILURE))
                throw invalid();
        }
    }

    public String eventId() { return "run-evidence/" + run.runId(); }

    private static boolean validTime(Instant time) {
        return time != null && !time.isBefore(Instant.EPOCH) && !time.isAfter(LAST_TIME);
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid run evidence"); }
}
