package local.bankscriptrepair.incident;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
    private static final int MAX_DISCOVERED_SOURCE_BYTES = 256 * 1024;
    private static final Pattern BANK_JAVA_PATH = Pattern.compile(
            "bank-scripts/([A-Za-z0-9_][-A-Za-z0-9_.]{0,63})/src/(?:main|test)/java/(?:[A-Za-z0-9_][-A-Za-z0-9_]{0,63}/)*[A-Za-z0-9_][-A-Za-z0-9_]{0,63}\\.java");
    private static final Pattern JAVA_NAME = Pattern.compile("\\b([A-Z][A-Za-z0-9_]*)\\b");
    private final Set<String> scope;
    private final ReleaseEvidence releases;
    private final Path manifests;
    private final Path blobs;
    private final Path repository;
    private final SnapshotEvidenceClient snapshots;
    private final ConcurrentHashMap<String, List<Entry>> inventories = new ConcurrentHashMap<>();

    record Entry(String id, String path, String digest, int bytes, boolean sdk, boolean editable, String commit) {}
    record SourceFile(String id, String path, boolean sdk, boolean editable, String digest) {}
    record Observation(String id, String status, RunEvidence.Observation metadata) {}

    InvestigationEvidence(@Value("${incident.investigation.synthetic-scope:}") String scope,
                          @Value("${incident.investigation.blobs:}") String blobs,
                          @Value("${failure.release-catalog:}") String catalog,
                          @Value("${failure.source-manifests:}") String manifests,
                          @Value("${incident.investigation.repository:}") String repository,
                          SnapshotEvidenceClient snapshots) {
        this.scope = Set.of(scope.split(",", -1));
        require(this.scope.size() <= 32 && this.scope.stream().allMatch(
                value -> value.matches("[a-z0-9][a-z0-9._-]{0,63}:[a-f0-9]{64}")));
        require(!blobs.isBlank() && !catalog.isBlank() && !manifests.isBlank());
        this.releases = ReleaseEvidence.load(catalog);
        this.manifests = Path.of(manifests);
        this.blobs = Path.of(blobs);
        this.repository = repository.isBlank() ? null : Path.of(repository).toAbsolutePath().normalize();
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
                case SNAPSHOT -> snapshot(id, pin, action.args(Snapshot.class));
                case COMPARE -> compare(id, pin);
                case SEARCH_SOURCE -> search(id, pin, action.args(Search.class));
                case READ_SOURCE, READ_SDK -> read(id, pin, action.args(Read.class), action.tool() == Tool.READ_SDK);
                case RECALL_EVIDENCE -> ok(id, Map.of("recalledEvidence",
                        action.args(EvidenceRecall.class).evidence().replaceFirst("^r-", "")));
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
            return inventory(pin.source()).stream().map(entry -> new SourceFile(entry.id(), entry.path(), entry.sdk(),
                    entry.editable(), entry.digest())).toList();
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

    private Receipt snapshot(String id, Pin pin, Snapshot args) throws InterruptedException {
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
        data.put("selectorTokens", DomSanitizer.selectorTokens(excerpt, view.verifiedSelectorPolicy()));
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
        try {
            return inventories.computeIfAbsent(source.manifestSha256(), ignored -> {
                try { return buildInventory(source); }
                catch (IOException error) { throw new InventoryFailure(error); }
            });
        } catch (InventoryFailure error) {
            throw error.io;
        }
    }

    private List<Entry> buildInventory(ReleaseEvidence.Source source) throws IOException {
        byte[] manifest = ReleaseEvidence.read(manifests.resolve(source.manifestSha256() + ".tsv"), 8192);
        if (!source.verifies(manifest)) throw new IllegalArgumentException();
        var lines = new String(manifest, StandardCharsets.US_ASCII).lines().skip(1).toList();
        var entries = new ArrayList<Entry>();
        for (int i = 0; i < lines.size(); i++) {
            var f = lines.get(i).split("\\t", -1);
            boolean sdk = f[0].contains("bank-script-api/src/main/java/") || f[0].startsWith("hintsdk/src/main/java/");
            entries.add(new Entry("f" + i, f[0], f[1], Integer.parseInt(f[2]), sdk, true, null));
        }
        discover(source, entries);
        return List.copyOf(entries);
    }

    private void discover(ReleaseEvidence.Source source, List<Entry> entries) {
        if (repository == null || entries.size() >= 8) return;
        String module = entries.stream().map(Entry::path).map(path -> {
            var matcher = Pattern.compile("^bank-scripts/([A-Za-z0-9_][-A-Za-z0-9_.]{0,63})/src/").matcher(path);
            return matcher.find() ? matcher.group(1) : null;
        }).filter(java.util.Objects::nonNull).findFirst().orElse(null);
        if (module == null) return;
        String root = "bank-scripts/" + module + "/src/";
        byte[] tree;
        try { tree = git(List.of("ls-tree", "-r", "-z", source.commit(), "--", root), 1024 * 1024); }
        catch (IOException error) { return; }
        var candidates = new java.util.LinkedHashMap<String, String>();
        for (String row : new String(tree, StandardCharsets.UTF_8).split(String.valueOf((char) 0))) {
            if (row.isBlank()) continue;
            int tab = row.indexOf('\t');
            if (tab < 0 || !row.substring(0, tab).matches("100644 blob [a-f0-9]{40,64}")) continue;
            String path = row.substring(tab + 1);
            if (BANK_JAVA_PATH.matcher(path).matches() && path.startsWith(root))
                candidates.putIfAbsent(Path.of(path).getFileName().toString(), path);
        }
        var known = new java.util.HashSet<String>();
        entries.forEach(entry -> known.add(entry.path()));
        int totalBytes = 0;
        int cursor = 0;
        while (cursor < entries.size() && entries.size() < 8) {
            Entry current = entries.get(cursor++);
            String text;
            try { text = sourceText(current); } catch (IOException | IllegalArgumentException error) { continue; }
            Matcher names = JAVA_NAME.matcher(text);
            while (names.find() && entries.size() < 8) {
                String path = candidates.get(names.group(1) + ".java");
                if (path == null || !known.add(path)) continue;
                byte[] bytes;
                try { bytes = git(List.of("show", source.commit() + ":" + path), MAX_SOURCE_BYTES); }
                catch (IOException error) { continue; }
                totalBytes += bytes.length;
                String discoveredText;
                try { discoveredText = FailureEvent.utf8(bytes); }
                catch (IOException error) { continue; }
                if (bytes.length == 0 || totalBytes > MAX_DISCOVERED_SOURCE_BYTES || containsCredential(discoveredText))
                    continue;
                entries.add(new Entry("f" + entries.size(), path, ReleaseEvidence.sha256(bytes), bytes.length,
                        path.contains("bank-script-api/src/main/java/") || path.startsWith("hintsdk/src/main/java/"),
                        false, source.commit()));
            }
        }
    }

    private byte[] git(List<String> args, int limit) throws IOException {
        var command = new ArrayList<String>();
        command.add("git"); command.add("--no-replace-objects"); command.add("-C"); command.add(repository.toString());
        command.addAll(args);
        var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = builder.environment();
        String path = env.getOrDefault("PATH", "/usr/bin:/bin");
        env.clear(); env.put("PATH", path); env.put("GIT_NO_LAZY_FETCH", "1"); env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("GIT_CONFIG_NOSYSTEM", "1"); env.put("GIT_CONFIG_GLOBAL", "/dev/null"); env.put("LC_ALL", "C");
        var process = builder.start();
        try (InputStream stream = process.getInputStream(); var output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = stream.read(buffer)) >= 0) {
                if (output.size() + read > limit) { process.destroyForcibly(); throw new IOException("Pinned source exceeds limit"); }
                output.write(buffer, 0, read);
            }
            try {
                if (!process.waitFor(3, TimeUnit.SECONDS) || process.exitValue() != 0)
                    throw new IOException("Pinned source lookup failed");
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt(); process.destroyForcibly(); throw new IOException("Pinned source lookup interrupted", error);
            }
            return output.toByteArray();
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    String sourceText(Entry entry) throws IOException {
        byte[] bytes = entry.commit() == null
                ? ReleaseEvidence.read(blobs.resolve(entry.digest() + ".java"), Math.min(entry.bytes(), MAX_SOURCE_BYTES))
                : git(List.of("show", entry.commit() + ":" + entry.path()), Math.min(entry.bytes(), MAX_SOURCE_BYTES));
        if (bytes.length != entry.bytes() || !ReleaseEvidence.sha256(bytes).equals(entry.digest()))
            throw new IllegalArgumentException();
        String text = FailureEvent.utf8(bytes);
        if (containsCredential(text)) throw new IllegalArgumentException();
        return text;
    }

    private static final class InventoryFailure extends RuntimeException {
        private final IOException io;
        private InventoryFailure(IOException cause) { super(cause); io = cause; }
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
