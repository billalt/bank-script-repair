package local.bankscriptrepair.incident;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import local.bankscriptrepair.hintsdk.DomSanitizer;
import local.bankscriptrepair.hintsdk.FailureContext;
import local.bankscriptrepair.hintsdk.ReleaseEvidence;
import local.bankscriptrepair.hintsdk.RunEvidence;

import static local.bankscriptrepair.incident.InvestigationContract.*;

@Component
@ConditionalOnProperty(name = "incident.investigation.enabled", havingValue = "true")
class InvestigationEvidence {
    private static final int MAX_SOURCE_BYTES = 256 * 1024;
    private final Set<String> scope;
    private final ReleaseEvidence releases;
    private final Path manifests;
    private final Path blobs;
    private final SnapshotEvidenceClient snapshots;

    record Entry(String id, String path, String digest, int bytes, boolean sdk) {}
    record SourceFile(String id, String path, boolean sdk) {}
    record Observation(String id, String status, RunEvidence.Observation metadata) {}

    InvestigationEvidence(@Value("${incident.investigation.synthetic-scope:}") String scope,
                          @Value("${incident.investigation.blobs:}") String blobs,
                          @Value("${failure.release-catalog:}") String catalog,
                          @Value("${failure.source-manifests:}") String manifests,
                          SnapshotEvidenceClient snapshots) {
        this.scope = Set.of(scope.split(",", -1));
        require(this.scope.size() <= 32 && this.scope.stream().allMatch(
                value -> value.matches("[a-z0-9][a-z0-9._-]{0,63}:[a-f0-9]{64}")));
        require(!blobs.isBlank() && !catalog.isBlank() && !manifests.isBlank());
        this.releases = ReleaseEvidence.load(catalog);
        this.manifests = Path.of(manifests);
        this.blobs = Path.of(blobs);
        this.snapshots = snapshots;
    }

    ReleaseEvidence.Source authorizedSource(String bank, String artifact) {
        var source = releases.source(artifact);
        if (!authorizes(bank, artifact, source)) throw RepairQueue.conflict();
        try {
            inventory(source);
        } catch (IOException | IllegalArgumentException error) {
            throw RepairQueue.conflict();
        }
        return source;
    }

    boolean authorizes(String bank, String artifact, ReleaseEvidence.Source source) {
        return scope.contains(bank + ":" + artifact) && source != null && source.equals(releases.source(artifact));
    }

    FailureContext trustedContext(String artifact, FailureContext context) {
        return releases.trusts(artifact, context) ? context : null;
    }

    Receipt execute(InvestigationQueue.Work work) throws InterruptedException {
        var pin = work.pin();
        var action = work.turn().action();
        String id = "e" + work.turn().step();
        try {
            return switch (action.tool()) {
                case INCIDENT -> ok(id, incident(pin));
                case RUN_EVIDENCE -> run(id, pin, action.args(Page.class).offset());
                case OBSERVATIONS -> observations(id, pin);
                case SNAPSHOT -> snapshot(id, pin, action.args(Snapshot.class), work.repair());
                case COMPARE -> compare(id, pin);
                case SEARCH_SOURCE -> search(id, pin, action.args(Search.class));
                case READ_SOURCE, READ_SDK -> read(id, pin, action.args(Read.class), action.tool() == Tool.READ_SDK);
                case REQUEST_EVIDENCE -> receipt(id, "REQUESTED", Map.of("requestId", work.turn().ticket()), List.of());
                case SUBMIT_FINDINGS -> ok(id, Map.of("accepted", true));
                case EDIT_SOURCE, SUBMIT_PATCH -> throw RepairQueue.invalid();
            };
        } catch (SnapshotEvidenceClient.EvidenceFailure e) {
            return receipt(id, e.fault.name(), Map.of(), List.of());
        } catch (IOException | IllegalArgumentException e) {
            return receipt(id, "UNVERIFIED_SOURCE", Map.of(), List.of());
        }
    }

    private Map<String, ?> incident(Pin pin) {
        var context = pin.classification();
        return Map.of("version", pin.version(), "incident", pin.incident(), "epoch", pin.epoch(), "anchor", pin.anchor(),
                "baselineStatus", pin.baseline() == null ? "ABSENT" : "PINNED", "source", pin.source(),
                "classification", context == null ? Map.of("category", "UNKNOWN") : context,
                "sourceFiles", sourceFiles(pin));
    }

    private Receipt run(String id, Pin pin, int offset) throws InterruptedException {
        var found = snapshots.runEvidence(pin.anchor().run());
        if (found.isEmpty()) return receipt(id, "MISSING", Map.of(), List.of());
        var manifest = found.orElseThrow().manifest();
        var all = manifest.trace().events();
        if (offset > all.size()) return receipt(id, "OUT_OF_RANGE", Map.of(), List.of());
        int end = Math.min(offset + 9, all.size());
        var trace = manifest.trace();
        return ok(id, Map.of("terminal", manifest.terminal(), "truncated", trace.truncated(),
                "snapshotsOmitted", trace.snapshotsOmitted(), "events", all.subList(offset, end),
                "next", end, "total", all.size(), "coverage", "BEST_EFFORT", "failureFrames", trace.frames(),
                "failureKind", trace.failureKind() == null ? "UNKNOWN" : trace.failureKind().name(),
                "sourceFiles", sourceFiles(pin)));
    }

    private List<SourceFile> sourceFiles(Pin pin) {
        try {
            return inventory(pin.source()).stream().map(entry -> new SourceFile(entry.id(), entry.path(), entry.sdk())).toList();
        } catch (IOException | IllegalArgumentException unavailable) {
            return List.of();
        }
    }

    private Receipt observations(String id, Pin pin) throws InterruptedException {
        var found = snapshots.runEvidence(pin.anchor().run());
        var observations = new ArrayList<Observation>();
        if (found.isPresent()) {
            var view = found.orElseThrow();
            for (var entry : view.manifest().observations()) {
                observations.add(new Observation("run-" + entry.observationNo(),
                        view.availability().get(entry.observationNo()), entry));
            }
        }
        return ok(id, Map.of("anchor", "anchor", "baseline", pin.baseline() == null ? "ABSENT" : "baseline",
                "runManifest", found.isPresent() ? "PRESENT" : "MISSING", "observations", observations));
    }

    private EvidenceReference resolve(Pin pin, String id) throws InterruptedException {
        if (id.equals("anchor")) return pin.anchor();
        if (id.equals("baseline")) return pin.baseline();
        int number = Integer.parseInt(id.substring(4));
        var found = snapshots.runEvidence(pin.anchor().run());
        if (found.isEmpty()) return null;
        var reference = found.get().manifest().observations().stream().filter(o -> o.observationNo() == number).findFirst();
        if (reference.isEmpty()) return null;
        var actual = snapshots.observation(pin.anchor().run(), number);
        if (actual.isPresent() && !matches(reference.get(), actual.get()))
            throw new SnapshotEvidenceClient.EvidenceFailure(SnapshotEvidenceClient.Fault.CORRUPT);
        return actual.orElse(null);
    }

    private static boolean matches(RunEvidence.Observation observation, EvidenceReference ref) {
        return observation.at().equals(ref.observedAt()) && observation.operation() == ref.operation()
                && observation.pageRole() == ref.pageRole() && observation.outcome() == ref.outcome()
                && observation.structuralSha256().equals(ref.structuralSha256());
    }

    private Receipt snapshot(String id, Pin pin, Snapshot args, boolean repair) throws InterruptedException {
        var ref = resolve(pin, args.id());
        if (ref == null) return receipt(id, "MISSING", Map.of(), List.of());
        var view = snapshots.verifiedSnapshot(ref);
        byte[] bytes = view.html();
        if (args.offset() >= bytes.length) return receipt(id, "OUT_OF_RANGE", Map.of(), List.of());
        int size = Math.min(bytes.length - args.offset(), 1500);
        String excerpt = new String(bytes, args.offset(), size, StandardCharsets.US_ASCII);
        var data = new java.util.LinkedHashMap<String, Object>(Map.of("observation", args.id(),
                "contentSha256", ref.contentSha256(), "offset", args.offset(), "next", args.offset() + size,
                "total", bytes.length, "sanitizedHtml", excerpt));
        if (repair) data.put("selectorTokens", DomSanitizer.selectorTokens(excerpt, view.verifiedSelectorPolicy()));
        return ok(id, data);
    }

    private Receipt compare(String id, Pin pin) throws InterruptedException {
        if (pin.baseline() == null) return receipt(id, "MISSING_BASELINE", Map.of(), List.of());
        var left = snapshots.verify(pin.baseline());
        var right = snapshots.verify(pin.anchor());
        return ok(id, Map.of("baseline", "baseline", "anchor", "anchor",
                "exactEqual", pin.anchor().structuralSha256().equals(pin.baseline().structuralSha256()),
                "normalized", left.sha256() == null || right.sha256() == null ? "UNKNOWN"
                        : left.sha256().equals(right.sha256()) ? "EQUAL" : "DIFFERENT"));
    }

    List<Entry> inventory(ReleaseEvidence.Source source) throws IOException {
        byte[] manifest = ReleaseEvidence.read(manifests.resolve(source.manifestSha256() + ".tsv"), 8192);
        if (!source.verifies(manifest)) throw new IllegalArgumentException();
        var lines = new String(manifest, StandardCharsets.US_ASCII).lines().skip(1).toList();
        var entries = new ArrayList<Entry>();
        for (int i = 0; i < lines.size(); i++) {
            var f = lines.get(i).split("\\t", -1);
            entries.add(new Entry("f" + i, f[0], f[1], Integer.parseInt(f[2]),
                    f[0].contains("bank-script-api/src/main/java/") || f[0].startsWith("hintsdk/src/main/java/")));
        }
        return entries;
    }

    String sourceText(Entry entry) throws IOException {
        byte[] bytes = ReleaseEvidence.read(blobs.resolve(entry.digest() + ".java"), Math.min(entry.bytes(), MAX_SOURCE_BYTES));
        if (bytes.length != entry.bytes() || !ReleaseEvidence.sha256(bytes).equals(entry.digest()))
            throw new IllegalArgumentException();
        String text = FailureEvent.utf8(bytes);
        if (containsCredential(text)) throw new IllegalArgumentException();
        return text;
    }

    private List<String> source(Entry entry) throws IOException {
        return sourceText(entry).lines().toList();
    }

    private Receipt search(String id, Pin pin, Search args) throws IOException {
        var entries = inventory(pin.source());
        var hits = new ArrayList<SourceRange>();
        int skip = args.offset();
        boolean more = false;
        outer: for (var entry : entries) {
            var lines = source(entry);
            for (int i = 0; i < lines.size(); i++) {
                if (!lines.get(i).contains(args.text())) continue;
                if (skip > 0) { skip--; continue; }
                if (hits.size() == 12) { more = true; break outer; }
                hits.add(new SourceRange(entry.id(), i + 1, i + 1));
            }
        }
        // Search identifies locations. A read receipt is required before those lines can be cited.
        return ok(id, Map.of("files", entries, "hits", hits, "more", more, "next", args.offset() + hits.size()));
    }

    private Receipt read(String id, Pin pin, Read args, boolean sdk) throws IOException {
        var entry = inventory(pin.source()).stream().filter(f -> args.file().equals(f.id()) && f.sdk() == sdk)
                .findFirst().orElse(null);
        if (entry == null) return receipt(id, "MISSING", Map.of(), List.of());
        var lines = source(entry);
        if (args.first() > lines.size()) return receipt(id, "OUT_OF_RANGE", Map.of(), List.of());
        int end = Math.min(args.last(), lines.size());
        var excerpt = new ArrayList<String>();
        int used = 0;
        for (int i = args.first() - 1; i < end; i++) {
            var line = lines.get(i);
            int bytes = line.getBytes(StandardCharsets.UTF_8).length;
            if (bytes + used > 1400) break;
            used += bytes;
            excerpt.add(line);
        }
        if (excerpt.isEmpty()) return receipt(id, "LINE_TOO_LARGE", Map.of(), List.of());
        var range = new SourceRange(entry.id(), args.first(), args.first() + excerpt.size() - 1);
        return receipt(id, "OK", Map.of("file", entry, "range", range, "lines", excerpt, "total", lines.size()),
                List.of(range));
    }

    private static Receipt ok(String id, Object data) { return receipt(id, "OK", data, List.of()); }

    private static Receipt receipt(String id, String status, Object data, List<SourceRange> ranges) {
        var result = new Receipt(id, status, FailureEvent.JSON.valueToTree(data), ranges);
        if (FailureEvent.JSON.writeValueAsBytes(result).length <= 6500) return result;
        return new Receipt(id, "TOOL_OUTPUT_LIMIT", FailureEvent.JSON.valueToTree(Map.of()), List.of());
    }
}
