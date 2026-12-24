package local.bankscriptrepair.incident;

import local.bankscriptrepair.observability.RepairTelemetry;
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
import java.util.UUID;
import java.util.Set;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import local.bankscriptrepair.hintsdk.DomSanitizer;
import local.bankscriptrepair.bankscript.api.BankOperation;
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
    record Collected(String id, String kind, String status, String sourceRevision, String manifestSha256,
                     String digest, String file, int first, int last, tools.jackson.databind.JsonNode data) {}
    record Packet(String status, String sourceRevision, String manifestSha256, String digest, List<Collected> items) {}
    record Resolution(String status, String inventoryStatus, String symbol, List<SourceFile> candidates, List<SourceRange> sourceRanges,
                      List<String> lines) {}
    record SourceVisit(Entry file, String className, int depth, List<Integer> anchors, String caller) {}
    private record ResolveVisit(Entry file, String className, int depth) {}
    private static final int MAX_FILES = 32;
    @Value("${incident.investigation.behavioral-template-root:}")
    private String behavioralTemplateRoot = "";
    @Value("${incident.investigation.behavioral-profile:}")
    private String behavioralProfile = "";

    private final int maxFiles;
    private final int maxInitialFiles;
    private final int maxDepth;
    private final int maxResolverBytes;
    private final int maxCollectedSourceBytes;

    InvestigationEvidence(@Value("${incident.investigation.synthetic-scope:}") String scope,
                          @Value("${incident.investigation.blobs:}") String blobs,
                          @Value("${failure.release-catalog:}") String catalog,
                          @Value("${failure.source-manifests:}") String manifests,
                          @Value("${incident.investigation.repository:}") String repository,
                          SnapshotEvidenceClient snapshots,
                          @Value("${incident.investigation.source.max-files:32}") int maxFiles,
                          @Value("${incident.investigation.source.max-depth:4}") int maxDepth,
                          @Value("${incident.investigation.source.max-resolve-bytes:262144}") int maxResolverBytes,
                          @Value("${incident.investigation.source.max-collected-bytes:3600}") int maxCollectedSourceBytes) {
        this.scope = Set.of(scope.split(",", -1));
        require(this.scope.size() <= 32 && this.scope.stream().allMatch(
                value -> value.matches("[a-z0-9][a-z0-9._-]{0,63}:[a-f0-9]{64}")));
        require(!blobs.isBlank() && !catalog.isBlank() && !manifests.isBlank());
        this.releases = ReleaseEvidence.load(catalog);
        this.manifests = Path.of(manifests);
        this.blobs = Path.of(blobs);
        this.repository = repository.isBlank() ? null : Path.of(repository).toAbsolutePath().normalize();
        this.snapshots = snapshots;
        require(maxFiles >= 16 && maxFiles <= MAX_FILES && maxDepth >= 1 && maxDepth <= 8
                && maxResolverBytes >= 4096 && maxResolverBytes <= MAX_SOURCE_BYTES
                && maxCollectedSourceBytes >= 512 && maxCollectedSourceBytes <= 8192);
        this.maxFiles = maxFiles;
        // Reserve half the discovery slots for the failure-anchored collector
        // and later targeted resolution instead of letting broad inventory
        // expansion consume the entire authorized file budget.
        this.maxInitialFiles = Math.max(8, maxFiles - 16);
        this.maxDepth = maxDepth;
        this.maxResolverBytes = maxResolverBytes;
        this.maxCollectedSourceBytes = maxCollectedSourceBytes;
    }

    private ReleaseEvidence accountsRelease = ReleaseEvidence.load("");
    private Path accountsManifests;
    @Value("${incident.investigation.accounts-editable-file:}")
    private String accountsEditableFile = "";

    @Value("${incident.investigation.accounts-catalog:}")
    void accountsCatalog(String path) {
        if (!path.isBlank()) {
            accountsRelease = ReleaseEvidence.load(path);
            accountsManifests = Path.of(path).getParent();
        }
    }

    private ReleaseEvidence transactionsRelease = ReleaseEvidence.load("");
    private Path transactionsManifests;
    @Value("${incident.investigation.transactions-editable-file:}")
    private String transactionsEditableFile = "";

    @Value("${incident.investigation.transactions-catalog:}")
    void transactionsCatalog(String path) {
        if (!path.isBlank()) {
            transactionsRelease = ReleaseEvidence.load(path);
            transactionsManifests = Path.of(path).getParent();
        }
    }

    private ReleaseEvidence.Source supplementalSource(String artifact, BankOperation operation) {
        return switch (operation) {
            case GET_ACCOUNTS -> accountsRelease.source(artifact);
            case GET_TRANSACTIONS -> transactionsRelease.source(artifact);
            default -> null;
        };
    }

    ReleaseEvidence.Source authorizedSource(String bank, String artifact, BankOperation operation) {
        var initial = releases.source(artifact);
        var additional = supplementalSource(artifact, operation);
        var source = sameRelease(initial, additional) ? additional : initial;
        if (!authorizes(bank, artifact, source, operation)) throw RepairQueue.conflict();
        try {
            inventory(source);
        } catch (IOException | IllegalArgumentException error) {
            throw RepairQueue.conflict();
        }
        return source;
    }

    private static boolean sameRelease(ReleaseEvidence.Source existing, ReleaseEvidence.Source proposed) {
        return existing != null && proposed != null && existing.bundleDigest().equals(proposed.bundleDigest())
                && existing.commit().equals(proposed.commit()) && existing.repository().equals(proposed.repository());
    }

    boolean authorizes(String bank, String artifact, ReleaseEvidence.Source source, BankOperation operation) {
        if (!scope.contains(bank + ":" + artifact) || source == null) return false;
        var initial = releases.source(artifact);
        return source.equals(initial) || sameRelease(initial, source)
                && source.equals(supplementalSource(artifact, operation));
    }

    boolean usesAccountsProfile(Pin pin) {
        return pin.anchor().operation() == BankOperation.GET_ACCOUNTS
                && pin.source().equals(accountsRelease.source(pin.source().bundleDigest()));
    }

    boolean usesTransactionsProfile(Pin pin) {
        return pin.anchor().operation() == BankOperation.GET_TRANSACTIONS
                && pin.source().equals(transactionsRelease.source(pin.source().bundleDigest()));
    }

    boolean usesPreparedSelectorProfile(Pin pin) {
        return usesAccountsProfile(pin) || usesTransactionsProfile(pin);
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
                case RESOLVE_SOURCE -> resolveReceipt(id, pin, action.args(Resolve.class));
                case READ_SOURCE, READ_SDK -> read(id, pin, action.args(Read.class), action.tool() == Tool.READ_SDK);
                case RECALL_EVIDENCE -> ok(id, Map.of("recalledEvidence",
                        action.args(EvidenceRecall.class).evidence().replaceFirst("^r-", "")));
                case REQUEST_EVIDENCE -> receipt(id, "REQUESTED", Map.of("requestId", work.turn().ticket()), List.of());
                case REQUEST_REPAIR_EVIDENCE -> throw RepairQueue.invalid();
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

    List<SourceFile> sourceFiles(Pin pin) {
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

    Packet collect(Pin pin) {
        try (var span = RepairTelemetry.linked("evidence.collect", RepairTelemetry.anchor("incident", pin.incident()))) {
            span.identity(null, pin.incident());
            return collectPinned(pin);
        }
    }

    boolean hasVerifiedRuntimeAndCaptures(Packet packet) {
        return List.of("RUNTIME", "SNAPSHOT", "BASELINE").stream().allMatch(kind -> packet.items().stream()
                .anyMatch(item -> kind.equals(item.kind()) && "OK".equals(item.status())));
    }

    private Packet collectPinned(Pin pin) {
        var items = new ArrayList<Collected>();
        String sourceRevision = pin.source().commit();
        String manifest = pin.source().manifestSha256();
        var scriptFrameLines = new ArrayList<Integer>();
        try {
            var run = snapshots.runEvidence(pin.anchor().run());
            if (run.isPresent() && matchesFailure(run.orElseThrow(), pin.anchor())) {
                var value = run.orElseThrow().manifest();
                value.trace().frames().stream().filter(frame -> frame.site() == RunEvidence.CodeSite.SCRIPT_ENTRY)
                        .map(RunEvidence.Frame::line).forEach(scriptFrameLines::add);
                var events = value.trace().events().stream()
                        .filter(event -> !usesPreparedSelectorProfile(pin) || event.operation() == pin.anchor().operation())
                        .filter(event -> switch (event.kind()) {
                    case MATCH_COUNT, CAPTURED, CAPTURE_UNAVAILABLE, NAVIGATION_TIMEOUT,
                            NAVIGATION_FAILED, DOCUMENT_CHANGED, WAIT_TIMEOUT, WAIT_FAILED -> true;
                    default -> false;
                }).limit(18).map(event -> Map.of("sequence", event.sequence(), "operation", event.operation(),
                        "pageRole", event.pageRole(), "frameRole", event.frameRole(), "document", event.document(),
                        "kind", event.kind(), "count", event.count() == null ? -1 : event.count())).toList();
                var frames = new ArrayList<>(value.trace().frames().stream().limit(8).toList());
                value.trace().frames().stream().filter(frame -> frame.site() == RunEvidence.CodeSite.SCRIPT_ENTRY)
                        .filter(frame -> !frames.contains(frame)).limit(4).forEach(frames::add);
                var runtime = new java.util.LinkedHashMap<String, Object>(Map.of(
                        "runId", pin.anchor().run().runId(), "failureKind", value.trace().failureKind(),
                        "frames", frames, "events", events, "truncated", value.trace().truncated()));
                if (usesPreparedSelectorProfile(pin)) runtime.put("modelTurnCap", 1);
                if (usesTransactionsProfile(pin)) runtime.put("artifactDigest", pin.source().bundleDigest());
                add(items, "RUNTIME", "OK", sourceRevision, manifest, null, null, 0, 0, runtime);
            } else add(items, "RUNTIME", "UNAVAILABLE", sourceRevision, manifest, null, null, 0, 0, Map.of());
        } catch (Exception unavailable) {
            add(items, "RUNTIME", "UNAVAILABLE", sourceRevision, manifest, null, null, 0, 0, Map.of());
        }
        collectSnapshot(items, pin, pin.anchor(), "SNAPSHOT", sourceRevision, manifest);
        if (pin.baseline() == null) add(items, "BASELINE", "ABSENT", sourceRevision, manifest, null, null, 0, 0, Map.of());
        else collectSnapshot(items, pin, pin.baseline(), "BASELINE", sourceRevision, manifest);
        if (usesPreparedSelectorProfile(pin)) {
            try {
                collectChangedSelectorSites(items, pin, inventory(pin.source()));
            } catch (IOException | IllegalArgumentException unavailable) {
                add(items, "SOURCE", "UNAVAILABLE", sourceRevision, manifest, null, null, 0, 0, Map.of());
            }
            collectSelectorProof(items, pin, sourceRevision, manifest);
            if (usesAccountsProfile(pin)) collectRelatedTestEvidence(items, pin, sourceRevision, manifest);
            return boundedPacket(items, sourceRevision, manifest);
        }
        int sourceBytes = 0;
        try {
            var files = inventory(pin.source());
            var authorizedFiles = new ArrayList<>(files);
            var bankFiles = files.stream().filter(file -> !file.sdk() && file.path().endsWith(".java")).toList();
            var root = bankFiles.stream().filter(file -> {
                try { return sourceText(file).matches("(?s).*\\bimplements\\s+[^\\{]*BankScript\\b.*"); }
                catch (IOException | IllegalArgumentException ignored) { return false; }
            }).findFirst().orElse(bankFiles.isEmpty() ? null : bankFiles.getFirst());
            if (root == null) {
                add(items, "SOURCE", "UNAVAILABLE", sourceRevision, manifest, null, null, 0, 0, Map.of());
            } else {
                var candidateByName = new java.util.HashMap<String, Entry>();
                for (var file : bankFiles) candidateByName.putIfAbsent(Path.of(file.path()).getFileName().toString(), file);
                var queue = new java.util.ArrayDeque<SourceVisit>();
                var visited = new java.util.HashSet<String>();
                String rootText = sourceText(root);
                var rootSourceLines = rootText.lines().toList();
                var rootAnchors = new ArrayList<Integer>(scriptFrameLines);
                if (rootAnchors.isEmpty()) for (int line = 0; line < rootSourceLines.size(); line++)
                    if (rootSourceLines.get(line).matches(".*\\b(run|execute)\\s*\\(.*")) rootAnchors.add(line + 1);
                if (rootAnchors.isEmpty()) rootAnchors.add(1);
                queue.add(new SourceVisit(root, null, 0, rootAnchors, ""));
                int analyzedBytes = 0;
                while (!queue.isEmpty() && visited.size() < maxFiles && items.size() < 16
                        && sourceBytes < maxCollectedSourceBytes && analyzedBytes < maxResolverBytes) {
                    var visit = queue.removeFirst();
                    var file = visit.file();
                    if (file == null) {
                        var candidates = authorizedFiles.stream().filter(candidate ->
                                Path.of(candidate.path()).getFileName().toString().equals(visit.className() + ".java")).toList();
                        if (candidates.isEmpty() && authorizedFiles.size() < maxFiles - 4) {
                            try {
                                var candidate = discoverAuthorizedClass(pin.source(), visit.className());
                                if (candidate != null) {
                                    authorizedFiles.add(candidate);
                                    inventories.put(manifest, List.copyOf(authorizedFiles));
                                    candidateByName.put(visit.className() + ".java", candidate);
                                    candidates = List.of(candidate);
                                }
                            } catch (IOException ignored) { }
                        }
                        for (int i = candidates.size() - 1; i >= 0; i--)
                            queue.addFirst(new SourceVisit(candidates.get(i), null, visit.depth(), visit.anchors(), visit.caller()));
                        continue;
                    }
                    if (!visited.add(file.path())) continue;
                    String text;
                    List<String> lines;
                    try {
                        text = visit.depth() == 0 ? rootText : sourceText(file);
                        lines = visit.depth() == 0 ? rootSourceLines : text.lines().toList();
                    } catch (IOException | IllegalArgumentException invalid) { continue; }
                    analyzedBytes += file.bytes();
                    boolean trustedLiteralAnchor = visit.caller().startsWith("TRUSTED_LITERAL:");
                    var anchors = visit.depth() == 0 || trustedLiteralAnchor ? visit.anchors()
                            : declarationLines(lines, visit.anchors(), visit.caller());
                    // The initial inventory anchor is often a method signature. Inspect its
                    // bounded body too; a signature-only view misses the constructor/call
                    // edge that leads from the script entry to the failing page object.
                    var relevantLines = new java.util.TreeSet<>(referenceLines(lines, anchors, true));
                    List<Integer> priorityConstants = List.of();
                    if (visit.depth() > 0) {
                        var qualifiedField = Pattern.compile("\\b[A-Z][A-Za-z0-9_]*\\s*\\.\\s*[A-Z][A-Z0-9_]*\\b");
                        var constantHits = new ArrayList<Map.Entry<Integer, String>>();
                        var matcher = qualifiedField.matcher(text);
                        while (matcher.find()) {
                            int line = lineAt(text, matcher.start());
                            String owner = matcher.group().split("\\.")[0].strip();
                            constantHits.add(Map.entry(line, owner));
                        }
                        var priorityPattern = Pattern.compile("(?i)selector|locator|form");
                        var secondaryPattern = Pattern.compile("(?i)element|page");
                        String failureReason = pin.classification() == null ? ""
                                : pin.classification().reason().name();
                        constantHits.sort(java.util.Comparator
                                .comparingInt((Map.Entry<Integer, String> hit) -> {
                                    String sourceLine = lines.get(hit.getKey() - 1);
                                    return !failureReason.isBlank() && sourceLine.contains(failureReason) ? 0
                                            : priorityPattern.matcher(sourceLine).find() ? 1
                                            : secondaryPattern.matcher(sourceLine).find() ? 2 : 3;
                                })
                                .thenComparingInt(Map.Entry::getKey));
                        var constantLines = new ArrayList<Integer>();
                        for (var hit : constantHits) if (!constantLines.contains(hit.getKey())) constantLines.add(hit.getKey());
                        priorityConstants = constantLines.stream().limit(4).toList();
                        priorityConstants.forEach(relevantLines::add);
                    }
                    var relevantText = relevantLines.stream().map(line -> lines.get(line - 1))
                            .collect(java.util.stream.Collectors.joining("\n"));
                    var excerptAnchors = new java.util.TreeSet<>(anchors);
                    var qualifiedConstant = Pattern.compile("\\b[A-Z][A-Za-z0-9_]*\\s*\\.\\s*"
                            + "[A-Z][A-Z0-9_]*\\b");
                    var invokedObject = Pattern.compile("\\bnew\\s+[A-Z][A-Za-z0-9_]*\\s*\\([^)]*\\)\\s*\\.\\s*"
                            + "[A-Za-z_$][A-Za-z0-9_$]*\\s*\\(");
                    int pathAnchors = 0;
                    for (int sourceLine : relevantLines) {
                        String sourceLineText = lines.get(sourceLine - 1);
                        if (pathAnchors < 2 && invokedObject.matcher(sourceLineText).find()) {
                            excerptAnchors.add(sourceLine);
                            pathAnchors++;
                        }
                    }
                    // Emit only the declarations selected by the priority pass, rather
                    // than every static field in a large method. This preserves bounded
                    // packet slots for the actual failure selector/member and avoids
                    // crowding it out with unrelated exception/status constants.
                    if (visit.depth() > 0) priorityConstants.forEach(excerptAnchors::add);
                    else relevantLines.stream().filter(line -> qualifiedConstant.matcher(lines.get(line - 1)).find())
                            .limit(4).forEach(excerptAnchors::add);
                    // Keep complete anchor lines only in the pre-collected
                    // packet. The authorized resolver can retrieve adjacent
                    // lines on demand; this leaves room for independent HTML
                    // provenance in every model turn.
                    var selected = selectLines(lines, List.copyOf(excerptAnchors), priorityConstants, 0);
                    for (var range : contiguous(selected)) {
                        if (items.size() >= 16 || sourceBytes >= maxCollectedSourceBytes) break;
                        int first = range.getFirst().getKey();
                        int last = range.getLast().getKey();
                        String excerpt = String.join("\n", range.stream().map(Map.Entry::getValue).toList());
                        int bytes = excerpt.getBytes(StandardCharsets.UTF_8).length;
                        if (bytes == 0 || sourceBytes + bytes > maxCollectedSourceBytes) continue;
                        sourceBytes += bytes;
                        String className = Path.of(file.path()).getFileName().toString().replaceFirst("\\.java$", "");
                        boolean referencedDeclaration = !file.equals(root) && (trustedLiteralAnchor
                                || visit.caller().matches("(?s).*\\b" + Pattern.quote(className)
                                + "\\s*\\.\\s*[A-Za-z_$][A-Za-z0-9_$]*.*")
                                || visit.caller().matches("(?s).*\\bnew\\s+" + Pattern.quote(className)
                                + "\\s*\\(.*"));
                        String failureReason = pin.classification() == null ? ""
                                : pin.classification().reason().name();
                        boolean failureReference = !referencedDeclaration && priorityConstants.stream().anyMatch(line -> line >= first && line <= last
                                && (Pattern.compile("(?i)selector|locator|form").matcher(lines.get(line - 1)).find()
                                || (!failureReason.isBlank() && lines.get(line - 1).contains(failureReason))));
                        // A referenced selector declaration (for example a field whose
                        // identifier carries selector/form meaning) is critical context
                        // even when the declaring line contains no qualified reference.
                        // Keep call-path declarations as such when they also mention the
                        // failure classification; that text alone must not promote them.
                        String excerptText = String.join("\n", range.stream().map(Map.Entry::getValue).toList());
                        boolean selectorDeclaration = referencedDeclaration
                                && Pattern.compile("(?i)selector|locator|form").matcher(excerptText).find()
                                && (failureReason.isBlank() || !excerptText.contains(failureReason));
                        String role = file.equals(root) ? "ENTRY" : selectorDeclaration || failureReference
                                ? "FAILURE_REFERENCE" : referencedDeclaration ? "REFERENCED_DECLARATION"
                                : "REFERENCED_SOURCE";
                        add(items, "SOURCE", "OK", sourceRevision, manifest, file.digest(), file.id(), first, last,
                                Map.of("file", Map.of("id", file.id(), "path", file.path(),
                                                "sdk", file.sdk(), "editable", file.editable()),
                                        "range", new SourceRange(file.id(), first, last),
                                        "role", role,
                                        "lines", range.stream().map(Map.Entry::getValue).toList()));
                    }
                    if (visit.depth() >= maxDepth) continue;
                    var references = new java.util.LinkedHashMap<String, List<Integer>>();
                    var trustedLiteralVisits = visit.depth() == 0
                            ? trustedLiteralVisits(items, pin.source(), authorizedFiles) : List.<SourceVisit>of();
                    for (var trustedVisit : trustedLiteralVisits) {
                        if (trustedVisit.file() != null && authorizedFiles.stream()
                                .noneMatch(existing -> existing.path().equals(trustedVisit.file().path())))
                            authorizedFiles.add(trustedVisit.file());
                    }
                    inventories.put(manifest, List.copyOf(authorizedFiles));
                    if (visit.depth() > 0) {
                        for (int line : priorityConstants) {
                            var constant = Pattern.compile("\\b([A-Z][A-Za-z0-9_]*)\\s*\\.\\s*([A-Z][A-Z0-9_]*)\\b")
                                    .matcher(lines.get(line - 1));
                            if (constant.find()) {
                                String owner = constant.group(1);
                                var candidate = candidateByName.get(owner + ".java");
                                if (candidate == null || !candidate.sdk())
                                    references.computeIfAbsent(owner, ignored -> new ArrayList<>()).add(line);
                            }
                        }
                    }
                    for (String name : referencedClasses(relevantText, visit.depth() == 0)) {
                        var target = candidateByName.get(name + ".java");
                        if (target == null || !visited.contains(target.path())) {
                            var matcher = Pattern.compile("\\b" + Pattern.quote(name) + "\\b").matcher(text);
                            while (matcher.find()) {
                                int line = lineAt(text, matcher.start());
                                if (relevantLines.contains(line))
                                    references.computeIfAbsent(name, ignored -> new ArrayList<>()).add(line);
                            }
                        }
                    }
                    var children = new ArrayList<SourceVisit>();
                    for (var reference : references.entrySet()) {
                        var target = candidateByName.get(reference.getKey() + ".java");
                        if (target != null && target.path().equals(file.path())) continue;
                        children.add(new SourceVisit(target, target == null ? reference.getKey() : null,
                                visit.depth() + 1, reference.getValue(), text));
                    }
                    for (int i = children.size() - 1; i >= 0; i--) queue.addFirst(children.get(i));
                    for (int i = trustedLiteralVisits.size() - 1; i >= 0; i--)
                        queue.addFirst(trustedLiteralVisits.get(i));
                }
            }
            resolveCollectedDeclarations(items, pin);
        } catch (IOException | RuntimeException unavailable) {
            if (items.stream().noneMatch(item -> "SOURCE".equals(item.kind())))
                add(items, "SOURCE", "UNAVAILABLE", sourceRevision, manifest, null, null, 0, 0, Map.of());
        }
        collectRelatedTestEvidence(items, pin, sourceRevision, manifest);
        return boundedPacket(items, sourceRevision, manifest);
    }

    private static boolean matchesFailure(SnapshotEvidenceClient.ManifestView view, EvidenceReference anchor) {
        var trace = view.manifest();
        return trace.terminal() == RunEvidence.Terminal.SCRIPT_FAILURE
                && trace.trace().failureKind() == RunEvidence.FailureKind.BANK_SCRIPT
                && "METADATA_MATCHED".equals(view.availability().get(anchor.observationNo()))
                && trace.observations().stream().filter(observation -> "FAILURE".equals(observation.outcome().name())).count() == 1
                && trace.observations().contains(new RunEvidence.Observation(anchor.observationNo(), anchor.observedAt(),
                        anchor.operation(), anchor.pageRole(), anchor.outcome(), anchor.structuralSha256()));
    }

    private static Packet boundedPacket(List<Collected> items, String sourceRevision, String manifest) {
        boolean compacted = false;
        // PostgreSQL jsonb::text includes separators/spaces not present in the
        // compact wire encoding. Keep margin below the 12 KiB durable CHECK.
        while (packetBytes(items, sourceRevision, manifest) > 10_000) {
            int removable = -1;
            for (int index = items.size() - 1; index >= 0; index--) {
                var item = items.get(index);
                String role = item.data().path("role").asText();
                if ("SOURCE".equals(item.kind()) && !"ENTRY".equals(role) && !"FAILURE_REFERENCE".equals(role)
                        && !"REFERENCED_DECLARATION".equals(role) && !"RELATED_TEST".equals(role)) {
                    removable = index;
                    break;
                }
            }
            if (removable < 0) break;
            items.remove(removable);
            compacted = true;
        }
        while (packetBytes(items, sourceRevision, manifest) > 10_000) {
            int removable = -1;
            for (int index = items.size() - 1; index >= 0; index--)
                if ("SOURCE".equals(items.get(index).kind())
                        && "REFERENCED_DECLARATION".equals(items.get(index).data().path("role").asText())) {
                    removable = index;
                    break;
                }
            if (removable < 0) break;
            items.remove(removable);
            compacted = true;
        }
        while (packetBytes(items, sourceRevision, manifest) > 10_000) {
            int removable = -1;
            for (int index = items.size() - 1; index >= 0; index--)
                if ("SOURCE".equals(items.get(index).kind())
                        && !"RELATED_TEST".equals(items.get(index).data().path("role").asText())
                        && !"ENTRY".equals(items.get(index).data().path("role").asText())
                        && !"FAILURE_REFERENCE".equals(items.get(index).data().path("role").asText())) {
                    removable = index;
                    break;
                }
            if (removable < 0) break;
            items.remove(removable);
            compacted = true;
        }
        boolean unresolvedCritical = items.stream().anyMatch(item -> "SOURCE_REFERENCE".equals(item.kind())
                && !"RESOLVED".equals(item.status()));
        String status = !compacted && !unresolvedCritical && items.stream().anyMatch(item -> "OK".equals(item.status()))
                ? "READY" : "PARTIAL";
        var unsigned = new Packet(status, sourceRevision, manifest, "", List.copyOf(items));
        return new Packet(status, sourceRevision, manifest, packetDigest(unsigned), List.copyOf(items));
    }

    private static int packetBytes(List<Collected> items, String sourceRevision, String manifest) {
        var packet = new Packet("READY", sourceRevision, manifest, "", List.copyOf(items));
        return FailureEvent.JSON.writeValueAsBytes(packet).length;
    }

    /** Collect one bounded, operation/failure-relevant test excerpt from the same pinned manifest. */
    private void collectRelatedTestEvidence(List<Collected> items, Pin pin, String revision, String manifest) {
        String reason = pin.classification() == null ? items.stream()
                .filter(item -> "RUNTIME".equals(item.kind()) && "OK".equals(item.status()))
                .map(item -> item.data().path("failureKind").asText("")).filter(value -> !value.isBlank())
                .findFirst().orElse("") : pin.classification().reason().name();
        var relevantReasons = new java.util.LinkedHashSet<String>();
        if (!reason.isBlank()) relevantReasons.add(reason);
        var sourceReason = Pattern.compile("\\bFailureReason\\.([A-Z_]+)\\b");
        for (var item : items) {
            if (!"SOURCE".equals(item.kind()) || !"OK".equals(item.status())) continue;
            var lines = item.data().path("lines");
            if (!lines.isArray()) continue;
            lines.forEach(line -> {
                var matcher = sourceReason.matcher(line.asText());
                while (matcher.find()) relevantReasons.add(matcher.group(1));
            });
        }
        String operation = pin.anchor().operation().name().toLowerCase(java.util.Locale.ROOT);
        int remaining = Math.max(0, maxCollectedSourceBytes - items.stream()
                .filter(item -> "SOURCE".equals(item.kind()) && "OK".equals(item.status()))
                .mapToInt(item -> item.data().path("lines").toString().getBytes(StandardCharsets.UTF_8).length).sum());
        if (remaining < 128) return;
        int collected = 0;
        try {
            for (var entry : inventory(pin.source())) {
                if (!entry.path().contains("/src/test/java/")
                        || !entry.path().toLowerCase(java.util.Locale.ROOT).contains(operation)
                        || entry.bytes() > MAX_SOURCE_BYTES) continue;
                var lines = source(entry);
                int match = -1;
                int bestMatchScore = -1;
                for (int line = 0; line < lines.size(); line++) {
                    var matcher = sourceReason.matcher(lines.get(line));
                    if (!matcher.find()) continue;
                    int score = relevantReasons.contains(matcher.group(1)) ? 100 : 1;
                    if (score > bestMatchScore) { match = line; bestMatchScore = score; }
                }
                // The runtime taxonomy can be broader than the application's
                // classified reason (for example SCRIPT_FAILURE). In that case,
                // prefer an operation-relevant test assertion that references a
                // failure code already present in pinned source evidence. This
                // avoids selecting the first unrelated failure test while
                // keeping the excerpt a discovery aid rather than a diagnosis.
                if (match < 0) for (int line = 0; line < lines.size(); line++)
                    if (lines.get(line).contains("FailureReason.")) { match = line; break; }
                if (match < 0) continue;
                int firstIndex = Math.max(0, match - 7);
                int lastIndex = Math.min(lines.size() - 1, firstIndex + 11);
                for (int line = match + 1; line < lines.size(); line++) {
                    if (lines.get(line).strip().equals("@Test")) {
                        lastIndex = Math.min(lastIndex, line - 1);
                        break;
                    }
                }
                while (lastIndex >= match && lines.subList(firstIndex, lastIndex + 1).stream()
                        .mapToInt(line -> line.getBytes(StandardCharsets.UTF_8).length + 1).sum() > remaining)
                    firstIndex = Math.min(match, firstIndex + 1);
                if (lastIndex < match || firstIndex > match) continue;
                var excerpt = List.copyOf(lines.subList(firstIndex, lastIndex + 1));
                int bytes = excerpt.stream().mapToInt(line -> line.getBytes(StandardCharsets.UTF_8).length + 1).sum();
                if (bytes > remaining || excerpt.isEmpty()) continue;
                int first = firstIndex + 1, last = lastIndex + 1;
                addCritical(items, "SOURCE", "OK", revision, manifest, entry.digest(), entry.id(), first, last,
                        Map.of("file", Map.of("id", entry.id(), "path", entry.path(), "sdk", entry.sdk(),
                                        "editable", entry.editable()),
                                "range", new SourceRange(entry.id(), first, last), "role", "RELATED_TEST",
                                "lines", excerpt));
                remaining -= bytes;
                if (++collected >= 2 || remaining < 128) break;
            }
        } catch (IOException | IllegalArgumentException unavailable) {
            // Related-test discovery is optional; the pinned source tools remain available.
        }
    }

    private void resolveCollectedDeclarations(List<Collected> items, Pin pin) {
        var qualifiedField = Pattern.compile("\\b([A-Z][A-Za-z0-9_]*)\\s*\\.\\s*([A-Z][A-Z0-9_]*)\\b");
        var references = new java.util.LinkedHashMap<String, String>();
        for (var item : List.copyOf(items)) {
            if (!"SOURCE".equals(item.kind()) || !"OK".equals(item.status()) || item.file() == null) continue;
            var lines = item.data().path("lines");
            if (!lines.isArray()) continue;
            lines.forEach(line -> {
                var matcher = qualifiedField.matcher(line.asText());
                while (matcher.find()) {
                    String owner = matcher.group(1);
                    if (Pattern.compile("(?i)(?:selector|locator)").matcher(owner).find())
                        references.putIfAbsent(owner + "." + matcher.group(2), item.file());
                }
            });
        }
        int resolvedCount = 0;
        for (var entry : references.entrySet()) {
            if (resolvedCount >= 8 || items.size() >= 16) break;
            String symbol = entry.getKey();
            String owner = symbol.substring(0, symbol.indexOf('.'));
            boolean alreadyVisible = items.stream().anyMatch(item -> "SOURCE".equals(item.kind())
                    && item.data().path("file").path("path").asText().endsWith("/" + owner + ".java")
                    && item.data().path("lines").toString().contains(symbol.substring(symbol.indexOf('.') + 1)));
            if (alreadyVisible) continue;
            Resolution resolution;
            try {
                resolution = resolve(pin, new Resolve(symbol, entry.getValue()));
            } catch (RuntimeException unavailable) {
                resolution = new Resolution("UNRESOLVED", "UNAVAILABLE", symbol, List.of(), List.of(), List.of());
            }
            if ("RESOLVED".equals(resolution.status()) && !resolution.candidates().isEmpty()
                    && !resolution.sourceRanges().isEmpty()) {
                var candidate = resolution.candidates().getFirst();
                var range = resolution.sourceRanges().getFirst();
                var data = Map.of("file", Map.of("id", candidate.id(), "path", candidate.path(),
                                "sdk", candidate.sdk(), "editable", candidate.editable()),
                        "range", range, "role", "FAILURE_REFERENCE", "lines", resolution.lines(),
                        "resolvedSymbol", symbol, "retrievalStatus", "RESOLVED");
                addCritical(items, "SOURCE", "OK", pin.source().commit(), pin.source().manifestSha256(),
                        candidate.digest(), candidate.id(), range.first(), range.last(), data);
            } else {
                String reason = switch (resolution.status()) {
                    case "AMBIGUOUS" -> "MULTIPLE_DECLARATIONS";
                    case "BOUNDS_EXCEEDED" -> "TRAVERSAL_LIMIT";
                    case "OUTSIDE_AUTHORIZED_SOURCE" -> "SOURCE_OUTSIDE_AUTHORIZED_BOUNDARY";
                    case "UNRESOLVED" -> "NOT_FOUND_IN_AUTHORIZED_PINNED_SOURCE";
                    default -> "PINNED_SOURCE_UNAVAILABLE";
                };
                addCritical(items, "SOURCE_REFERENCE", resolution.status(), pin.source().commit(),
                        pin.source().manifestSha256(), null, entry.getValue(), 0, 0,
                        Map.of("symbol", symbol, "retrievalStatus", resolution.status(), "reason", reason,
                                "fromFile", entry.getValue()));
            }
            resolvedCount++;
        }
    }

    private void addCritical(List<Collected> items, String kind, String status, String revision, String manifest,
                             String digest, String file, int first, int last, Object data) {
        while (items.size() >= 16) {
            int removable = -1;
            for (int index = items.size() - 1; index >= 0; index--) {
                var item = items.get(index);
                if ("SOURCE".equals(item.kind()) && !"ENTRY".equals(item.data().path("role").asText())
                        && !"FAILURE_REFERENCE".equals(item.data().path("role").asText())
                        && !"RELATED_TEST".equals(item.data().path("role").asText())) {
                    removable = index;
                    break;
                }
            }
            if (removable < 0) return;
            items.remove(removable);
        }
        int next = items.stream().map(Collected::id).filter(id -> id.matches("c[1-9][0-9]*"))
                .mapToInt(id -> Integer.parseInt(id.substring(1))).max().orElse(0) + 1;
        items.add(new Collected("c" + next, kind, status, revision, manifest, digest, file, first, last,
                FailureEvent.JSON.valueToTree(data)));
    }

    static String packetDigest(Packet packet) {
        var unsigned = new java.util.LinkedHashMap<String, Object>();
        unsigned.put("status", packet.status());
        unsigned.put("sourceRevision", packet.sourceRevision());
        unsigned.put("manifestSha256", packet.manifestSha256());
        unsigned.put("items", packet.items());
        return sha256(FailureEvent.JSON.writeValueAsBytes(canonical(FailureEvent.JSON.valueToTree(unsigned))));
    }

    static tools.jackson.databind.JsonNode canonical(tools.jackson.databind.JsonNode value) {
        if (value.isObject()) {
            var result = FailureEvent.JSON.createObjectNode();
            var names = new ArrayList<String>();
            names.addAll(value.propertyNames());
            names.sort(String::compareTo);
            names.forEach(name -> result.set(name, canonical(value.get(name))));
            return result;
        }
        if (value.isArray()) {
            var result = FailureEvent.JSON.createArrayNode();
            value.forEach(child -> result.add(canonical(child)));
            return result;
        }
        return value;
    }

    private Receipt resolveReceipt(String id, Pin pin, Resolve args) {
        var resolution = resolve(pin, args);
        return receipt(id, "OK", Map.of("resolutionStatus", resolution.status(), "inventoryStatus", resolution.inventoryStatus(),
                "symbol", resolution.symbol(),
                "candidates", resolution.candidates(), "lines", resolution.lines()), resolution.sourceRanges());
    }

    Resolution resolve(Pin pin, Resolve args) {
        try {
            var files = new ArrayList<>(inventory(pin.source()));
            var initialPaths = files.stream().map(Entry::path).collect(java.util.stream.Collectors.toSet());
            var root = args.fromFile() == null ? null : files.stream().filter(candidate -> candidate.id().equals(args.fromFile())).findFirst().orElse(null);
            if (args.fromFile() != null && root == null)
                return new Resolution("OUTSIDE_AUTHORIZED_SOURCE", "OUTSIDE_AUTHORIZED_SOURCE", args.symbol(), List.of(), List.of(), List.of());
            String[] parts = args.symbol().split("\\.");
            String className = parts.length > 1 ? parts[parts.length - 2]
                    : files.stream().anyMatch(file -> Path.of(file.path()).getFileName().toString()
                    .equals(parts[0] + ".java")) ? parts[0] : null;
            String member = parts.length > 1 ? parts[parts.length - 1] : className == null ? parts[0] : null;
            var matches = new ArrayList<Map.Entry<Entry, Integer>>();
            var queue = new java.util.ArrayDeque<ResolveVisit>();
            if (root != null) queue.add(new ResolveVisit(root, null, 0));
            else if (className != null) queue.add(new ResolveVisit(null, className, 0));
            else files.stream().filter(file -> !file.sdk() && file.path().endsWith(".java"))
                    .forEach(file -> queue.add(new ResolveVisit(file, null, 0)));
            var visited = new java.util.HashSet<String>();
            int bytes = 0;
            boolean bounded = false;
            while (!queue.isEmpty() && visited.size() < maxFiles && bytes < maxResolverBytes) {
                var next = queue.removeFirst();
                var file = next.file();
                int depth = next.depth();
                if (file == null) {
                    var candidates = files.stream().filter(candidate -> Path.of(candidate.path()).getFileName().toString()
                            .equals(next.className() + ".java")).toList();
                    if (candidates.isEmpty()) {
                        try {
                            var candidate = discoverAuthorizedClass(pin.source(), next.className());
                            if (candidate != null) {
                                if (files.size() >= maxFiles || files.size() > 31) { bounded = true; continue; }
                                files.add(candidate);
                                inventories.put(pin.source().manifestSha256(), List.copyOf(files));
                                candidates = List.of(candidate);
                            }
                        } catch (IOException ignored) { }
                    }
                    for (int i = candidates.size() - 1; i >= 0; i--)
                        queue.addFirst(new ResolveVisit(candidates.get(i), null, depth));
                    continue;
                }
                if (!visited.add(file.path()) || !file.path().endsWith(".java")) continue;
                String text = sourceText(file);
                bytes += text.getBytes(StandardCharsets.UTF_8).length;
                if (bytes > maxResolverBytes) { bounded = true; break; }
                var lines = text.lines().toList();
                String currentClass = Path.of(file.path()).getFileName().toString().replaceFirst("\\.java$", "");
                if (className == null || className.equals(currentClass)) {
                    Pattern exact = member == null
                            ? Pattern.compile("\\b(?:class|interface|enum|record)\\s+" + Pattern.quote(currentClass) + "\\b")
                            : Pattern.compile("(?:(?:public|protected|private|static|final|volatile|transient)\\s+)*"
                                    + "[A-Za-z_$][A-Za-z0-9_$<>?.\\[\\]]*\\s+" + Pattern.quote(member)
                                    + "\\s*(?:=|;|\\()", Pattern.MULTILINE);
                    for (int i = 0; i < lines.size(); i++) {
                        if (exact.matcher(lines.get(i)).find()) matches.add(Map.entry(file, i + 1));
                        if (matches.size() > 8) break;
                    }
                    if (className != null && className.equals(currentClass)) {
                        var uniqueTarget = discoverAuthorizedClass(pin.source(), className);
                        if (uniqueTarget != null && uniqueTarget.path().equals(file.path())) {
                            queue.clear();
                            break;
                        }
                    }
                }
                // Two verified declarations are sufficient to establish ambiguity. Stop
                // exploring unrelated branches so an ambiguous lookup cannot consume the
                // remaining discovery budget needed by a later targeted lookup.
                if (matches.size() > 1) {
                    queue.clear();
                    break;
                }
                var references = new ArrayList<>(referencedClasses(text));
                if (className != null && references.remove(className)) references.addFirst(className);
                for (int i = references.size() - 1; i >= 0; i--) {
                    String referenced = references.get(i);
                    var existing = files.stream().filter(candidate -> Path.of(candidate.path()).getFileName().toString()
                            .equals(referenced + ".java")).toList();
                    if (!existing.isEmpty() && existing.stream().allMatch(candidate -> visited.contains(candidate.path()))) continue;
                    if (depth >= maxDepth) bounded = true;
                    else queue.addFirst(new ResolveVisit(null, referenced, depth + 1));
                }
            }
            if (!queue.isEmpty() || visited.size() >= maxFiles || bytes >= maxResolverBytes) bounded = true;
            if (matches.size() == 1 && className == null && bounded)
                return new Resolution("BOUNDS_EXCEEDED", "SEARCH_INCOMPLETE", args.symbol(), List.of(), List.of(), List.of());
            if (matches.size() != 1) {
                String status = matches.isEmpty() ? bounded || visited.size() >= maxFiles ? "BOUNDS_EXCEEDED" : "UNRESOLVED" : "AMBIGUOUS";
                var candidates = matches.stream().map(Map.Entry::getKey).distinct().map(this::publicFile).toList();
                String inventoryStatus = root == null ? "IN_INITIAL_INVENTORY"
                        : matches.isEmpty() ? "UNRESOLVED_FROM_START_FILE" : "IN_INITIAL_INVENTORY";
                if (matches.isEmpty() && className != null) {
                    boolean present = files.stream().anyMatch(file ->
                            Path.of(file.path()).getFileName().toString().equals(className + ".java"));
                    if (!present && className.matches("[A-Z][A-Za-z0-9_]{0,95}"))
                        present = discoverAuthorizedClass(pin.source(), className) != null;
                    inventoryStatus = root != null && present ? "NOT_REACHABLE_FROM_START_FILE"
                            : present ? "IN_INITIAL_INVENTORY" : "NOT_FOUND_IN_AUTHORIZED_PINNED_SOURCE";
                }
                return new Resolution(status, inventoryStatus, args.symbol(), candidates, List.of(), List.of());
            }
            var match = matches.getFirst();
            var lines = source(match.getKey());
            int first = Math.max(1, match.getValue() - 2), last = Math.min(lines.size(), match.getValue() + 2);
            return new Resolution("RESOLVED", initialPaths.contains(match.getKey().path())
                    ? "IN_INITIAL_INVENTORY" : "DISCOVERED_IN_AUTHORIZED_PIN", args.symbol(), List.of(publicFile(match.getKey())),
                    List.of(new SourceRange(match.getKey().id(), first, last)), lines.subList(first - 1, last));
        } catch (IOException | IllegalArgumentException unavailable) {
            return new Resolution("UNRESOLVED", "UNAVAILABLE", args.symbol(), List.of(), List.of(), List.of());
        }
    }

    private Entry discoverAuthorizedClass(ReleaseEvidence.Source source, String className) throws IOException {
        if (repository == null) return null;
        String module = inventory(source).stream().map(Entry::path).map(path -> {
            var matcher = Pattern.compile("^bank-scripts/([A-Za-z0-9_][-A-Za-z0-9_.]{0,63})/src/").matcher(path);
            return matcher.find() ? matcher.group(1) : null;
        }).filter(java.util.Objects::nonNull).findFirst().orElse(null);
        if (module == null) return null;
        String root = "bank-scripts/" + module + "/src/";
        byte[] tree = git(List.of("ls-tree", "-r", "-z", source.commit(), "--", root), 1024 * 1024);
        var candidates = new ArrayList<String>();
        for (String row : new String(tree, StandardCharsets.UTF_8).split(String.valueOf((char) 0))) {
            int tab = row.indexOf('\t');
            if (tab < 0 || !row.substring(0, tab).matches("100644 blob [a-f0-9]{40,64}")) continue;
            String path = row.substring(tab + 1);
            if (BANK_JAVA_PATH.matcher(path).matches() && path.startsWith(root)
                    && Path.of(path).getFileName().toString().equals(className + ".java")) candidates.add(path);
        }
        if (candidates.size() != 1) return null;
        String path = candidates.getFirst();
        byte[] bytes = git(List.of("show", source.commit() + ":" + path), MAX_SOURCE_BYTES);
        String text = FailureEvent.utf8(bytes);
        if (bytes.length == 0 || containsCredential(text)) throw new IOException("Pinned source is not eligible for discovery");
        return new Entry("f" + inventory(source).size(), path, ReleaseEvidence.sha256(bytes), bytes.length,
                path.contains("bank-script-api/src/main/java/") || path.startsWith("hintsdk/src/main/java/"), false,
                source.commit());
    }

    private SourceFile publicFile(Entry entry) {
        return new SourceFile(entry.id(), entry.path(), entry.sdk(), entry.editable(), entry.digest());
    }

    private void collectSnapshot(List<Collected> items, Pin pin, EvidenceReference ref, String kind,
                                 String revision, String manifest) {
        try {
            var view = snapshots.verifiedSnapshot(ref);
            var bytes = view.html();
            var html = new String(bytes, StandardCharsets.US_ASCII);
            String excerpt = html.substring(0, Math.min(html.length(), 600));
            // Keep the HTML preview small, but derive structured selector metadata
            // from the complete verified sanitized document. The sanitizer only
            // emits bounded attribute tokens and labels provenance from the pinned
            // policy; raw HTML beyond the preview never enters the model context.
            var selectorTokens = selectorMetadata(html, view.verifiedSelectorPolicy());
            if (usesPreparedSelectorProfile(pin))
                selectorTokens = selectorTokens.stream().filter(token ->
                        token.provenance() == DomSanitizer.SelectorKind.TRUSTED_LITERAL).toList();
            if (usesTransactionsProfile(pin))
                selectorTokens = selectorTokens.stream().filter(token ->
                        "table".equals(token.tag()) && "id".equals(token.attribute())).toList();
            add(items, kind, "OK", revision, manifest, ref.contentSha256(), null, 0, 0,
                    Map.of("observation", ref.observationNo(), "contentSha256", ref.contentSha256(),
                            "sanitizedHtml", excerpt, "selectorTokens", selectorTokens));
        } catch (Exception unavailable) {
            add(items, kind, "UNAVAILABLE", revision, manifest, ref.contentSha256(), null, 0, 0, Map.of());
        }
    }

    private void collectSelectorProof(List<Collected> items, Pin pin, String revision, String manifest) {
        try {
            var binding = reviewedValidation(pin);
            var lookup = items.stream().filter(item -> "SOURCE".equals(item.kind())
                    && item.data().path("file").path("editable").asBoolean()).toList();
            var proof = verifyParserCompatibility(pin, binding.digest(), oldId -> lookup.size() == 1
                    && items.stream().filter(item -> "SOURCE".equals(item.kind()))
                        .flatMap(item -> item.data().path("lines").valueStream())
                        .anyMatch(line -> line.asText().contains("\"#" + oldId + "\"")));
            if (proof != null) add(items, "PARSER_COMPATIBILITY", "OK", revision, manifest,
                    proof.fixtureProofDigest(), null, 0, 0, FailureEvent.JSON.valueToTree(proof));
        } catch (IOException | RuntimeException unavailable) {
            // The prepared claim checks for a verified proof before dispatch.
        }
    }

    record FormEvidence(List<VerifiedFormEvidence.Form> current, List<VerifiedFormEvidence.Form> baseline,
                        boolean unchangedSanitizedControls) {}

    FormEvidence verifiedForms(Pin pin) {
        var current = verifiedFormSnapshot(pin.anchor());
        var baseline = verifiedFormSnapshot(pin.baseline());
        List<VerifiedFormEvidence.Template> templates;
        try {
            templates = behavioralTemplates(pin.source());
        } catch (IOException | IllegalArgumentException unavailable) {
            templates = List.of();
        }
        String left = current == null ? "" : new String(current.html(), StandardCharsets.US_ASCII);
        String right = baseline == null ? "" : new String(baseline.html(), StandardCharsets.US_ASCII);
        boolean currentVerified = current != null && current.verifiedSelectorPolicy();
        boolean baselineVerified = baseline != null && baseline.verifiedSelectorPolicy();
        return new FormEvidence(VerifiedFormEvidence.describe(left, currentVerified, templates),
                VerifiedFormEvidence.describe(right, baselineVerified, templates),
                currentVerified && baselineVerified && VerifiedFormEvidence.sameControls(left, right));
    }

    @Value("${incident.investigation.parser-fixture-proof:}")
    private String parserFixtureProof = "";

    @Value("${incident.investigation.transactions-fixture-proof:}")
    private String transactionsFixtureProof = "";

    ParserCompatibility.Proof verifyParserCompatibility(Pin pin, String profileDigest,
            java.util.function.Predicate<String> verifiedLookup) {
        String proofPath = usesTransactionsProfile(pin) ? transactionsFixtureProof : parserFixtureProof;
        if (proofPath.isBlank() || pin.baseline() == null || !pin.baseline().baselineFor(pin.anchor())) return null;
        try {
            var baseline = snapshots.runEvidence(pin.baseline().run());
            if (baseline.isEmpty() || baseline.orElseThrow().manifest().terminal() != RunEvidence.Terminal.SUCCESS)
                return null;
            byte[] bytes = ReleaseEvidence.read(Path.of(proofPath), 8192);
            var fixture = FailureEvent.JSON.readValue(bytes, ParserCompatibility.Fixture.class);
            var match = ParserCompatibility.verify(snapshots.verifiedSnapshot(pin.baseline()),
                    snapshots.verifiedSnapshot(pin.anchor()), fixture, profileDigest);
            if (match == null || !verifiedLookup.test(match.oldId())) return null;
            return new ParserCompatibility.Proof(1, "REVIEWED_FIXTURE_SELECTOR_SUBSTITUTION",
                    match.oldId(), match.newId(), pin.baseline().contentSha256(), pin.anchor().contentSha256(),
                    FailureEvent.digest(bytes), match.shapeDigest());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return null;
        } catch (IOException | RuntimeException unavailable) {
            return null;
        }
    }

    java.util.Set<Integer> reviewedParserQuestions(UUID investigation, String digest) throws IOException {
        return RepairRequirements.reviewedParserQuestions(repository, investigation, digest);
    }

    Map<Integer, List<RepairRequirements.Id>> reviewedRequirements(UUID investigation, String digest) throws IOException {
        return RepairRequirements.reviewed(repository, investigation, digest);
    }

    ReviewedValidation.Binding reviewedValidation(Pin pin) throws IOException {
        if (repository == null) throw new IOException("Reviewed validation repository unavailable");
        var binding = ReviewedValidation.read(repository, usesTransactionsProfile(pin) ? PatchValidation.Profile.TRANSACTIONS
                : usesAccountsProfile(pin) ? PatchValidation.Profile.ACCOUNTS : PatchValidation.Profile.SELECTOR);
        var file = binding.contract().file();
        var original = inventory(pin.source()).stream().filter(entry -> entry.path().equals(file.path())
                && entry.digest().equals(file.originalSha256())
                && (binding.contract().diff().isEmpty() || entry.editable())).findFirst()
                .orElseThrow(() -> new IOException("Reviewed test does not match pinned inventory"));
        sourceText(original);
        return binding;
    }

    List<ReviewedValidation.NegativeContract> transactionNegativeContracts(String profileDigest) throws IOException {
        return ReviewedValidation.transactionNegativeContracts(repository, profileDigest);
    }

    record BehavioralProfile(String description, String path, String digest) {}
    record BehavioralScope(BehavioralProfile validator, List<String> nativeDifferences) {}

    boolean hasBehavioralProfile() { return !behavioralProfile.isBlank(); }

    BehavioralScope behavioralScope(Pin pin, FormEvidence forms) {
        if (!hasBehavioralProfile() || forms.baseline().size() != 1 || forms.current().size() != 1) return null;
        try {
            var profile = FailureEvent.JSON.readValue(behavioralProfile, BehavioralProfile.class);
            if (profile.path() == null || !profile.path().matches("[\\w/-]{1,160}\\.py")
                    || !FailureEvent.hash(profile.digest()) || repository == null) return null;
            InvestigationContract.text(profile.description(), 320);
            var path = repository.resolve(profile.path());
            if (!sha256(ReleaseEvidence.read(path, 24_576)).equals(profile.digest())) return null;
            var before = forms.baseline().getFirst().templatePath();
            var after = forms.current().getFirst().templatePath();
            if (before == null || after == null) {
                return forms.unchangedSanitizedControls() ? new BehavioralScope(profile, List.of()) : null;
            }
            var templates = behavioralTemplates(pin.source());
            var baseline = Path.of(before).getParent();
            var current = Path.of(after).getParent();
            var identifiers = Pattern.compile("\\bid\\s*=\\s*[\"']([A-Za-z_][A-Za-z0-9_-]{0,63})[\"']");
            var differences = new ArrayList<String>();
            for (var left : templates) {
                var original = Path.of(left.path());
                if (!baseline.equals(original.getParent()) || left.path().equals(before)) continue;
                String sibling = current.resolve(original.getFileName()).toString();
                for (var right : templates) {
                    if (!right.path().equals(sibling)) continue;
                    var originalIds = identifiers.matcher(left.markup()).results().map(m -> m.group(1)).toList();
                    var currentIds = identifiers.matcher(right.markup()).results().map(m -> m.group(1)).toList();
                    if (!originalIds.equals(currentIds))
                        differences.add(original.getFileName() + " has different pinned native element IDs");
                    break;
                }
            }
            return new BehavioralScope(profile, differences.stream().limit(4).toList());
        } catch (IOException | RuntimeException unavailable) {
            return null;
        }
    }

    private SnapshotEvidenceClient.VerifiedSnapshot verifiedFormSnapshot(EvidenceReference ref) {
        if (ref == null) return null;
        try {
            return snapshots.verifiedSnapshot(ref);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private List<VerifiedFormEvidence.Template> behavioralTemplates(ReleaseEvidence.Source source) throws IOException {
        if (repository == null || !behavioralTemplateRoot.matches("[a-z0-9][a-z0-9/_-]{1,120}/")) return List.of();
        var root = behavioralTemplateRoot;
        var templates = new ArrayList<VerifiedFormEvidence.Template>();
        var tree = git(List.of("ls-tree", "-r", "-z", source.commit(), "--", root), 65_536);
        for (var row : new String(tree, StandardCharsets.UTF_8).split(String.valueOf((char) 0))) {
            int tab = row.indexOf('\t');
            if (tab < 0 || !row.substring(0, tab).matches("100644 blob [a-f0-9]{40,64}")) continue;
            String path = row.substring(tab + 1);
            if (!path.startsWith(root) || !path.substring(root.length()).matches("[a-zA-Z0-9_/.-]{1,160}\\.html"))
                continue;
            if (templates.size() == 32) return List.of();
            var bytes = git(List.of("show", source.commit() + ":" + path), 24_576);
            templates.add(new VerifiedFormEvidence.Template(path, sha256(bytes), FailureEvent.utf8(bytes)));
        }
        return List.copyOf(templates);
    }

    static List<DomSanitizer.SelectorToken> selectorMetadata(String verifiedSanitizedHtml, boolean verifiedPolicy) {
        return DomSanitizer.selectorTokens(verifiedSanitizedHtml, verifiedPolicy);
    }

    private static void add(List<Collected> items, String kind, String status, String revision, String manifest,
                            String digest, String file, int first, int last, Object data) {
        if (items.size() >= 16) return;
        String id = "c" + (items.size() + 1);
        items.add(new Collected(id, kind, status, revision, manifest, digest, file, first, last,
                FailureEvent.JSON.valueToTree(data)));
    }

    private static int lineAt(String text, int offset) { return (int) text.substring(0, offset).chars().filter(c -> c == '\n').count() + 1; }

    private static List<Map.Entry<Integer, String>> selectLines(List<String> lines, List<Integer> anchors) {
        return selectLines(lines, anchors, List.of());
    }

    private static List<Map.Entry<Integer, String>> selectLines(List<String> lines, List<Integer> anchors,
                                                                 List<Integer> priorityAnchors) {
        return selectLines(lines, anchors, priorityAnchors, 3);
    }

    private static List<Map.Entry<Integer, String>> selectLines(List<String> lines, List<Integer> anchors,
                                                                 List<Integer> priorityAnchors, int radius) {
        var selected = new java.util.LinkedHashMap<Integer, String>();
        int selectedBytes = 0;
        var order = new ArrayList<Integer>(priorityAnchors);
        anchors.stream().filter(anchor -> !order.contains(anchor)).forEach(order::add);
        for (int anchor : order) for (int line = Math.max(1, anchor - radius); line <= Math.min(lines.size(), anchor + radius)
                && selected.size() < 20; line++) {
            if (selected.containsKey(line)) continue;
            int size = lines.get(line - 1).getBytes(StandardCharsets.UTF_8).length;
            if (selectedBytes + size > 1200) continue;
            selected.put(line, lines.get(line - 1));
            selectedBytes += size;
        }
        int bytes = 0;
        var bounded = new ArrayList<Map.Entry<Integer, String>>();
        for (var line : selected.entrySet().stream().sorted(Map.Entry.comparingByKey()).toList()) {
            int size = line.getValue().getBytes(StandardCharsets.UTF_8).length;
            if (bytes + size > 1200) break;
            bytes += size;
            bounded.add(line);
        }
        return List.copyOf(bounded);
    }

    private static List<List<Map.Entry<Integer, String>>> contiguous(List<Map.Entry<Integer, String>> selected) {
        var result = new ArrayList<List<Map.Entry<Integer, String>>>();
        var current = new ArrayList<Map.Entry<Integer, String>>();
        for (var line : selected) {
            if (!current.isEmpty() && line.getKey() != current.getLast().getKey() + 1) {
                result.add(List.copyOf(current));
                current.clear();
            }
            current.add(line);
        }
        if (!current.isEmpty()) result.add(List.copyOf(current));
        return List.copyOf(result);
    }

    private static List<Integer> declarationLines(List<String> target, List<Integer> callSites, String caller) {
        var matcher = Pattern.compile("\\bnew\\s+[A-Z][A-Za-z0-9_]*\\s*\\([^)]*\\)\\s*\\.\\s*"
                + "([A-Za-z_$][A-Za-z0-9_$]*)").matcher(caller);
        var methodNames = new java.util.LinkedHashSet<String>();
        while (matcher.find()) methodNames.add(matcher.group(1));
        // A call path is more useful than a file header or arbitrary identifier
        // hits. Resolve the invoked method declaration first, so traversal starts
        // in its body and follows its actual dependencies rather than imports or
        // unrelated fields elsewhere in the class.
        if (!methodNames.isEmpty()) {
            var result = new ArrayList<Integer>();
            for (int i = 0; i < target.size(); i++) {
                String line = target.get(i).strip();
                String methods = methodNames.stream().map(Pattern::quote)
                        .collect(java.util.stream.Collectors.joining("|"));
                if (line.matches("(?:(?:public|protected|private|static|final|synchronized|native|abstract)\\s+)*"
                        + "(?:[A-Za-z_$][A-Za-z0-9_$<>?,.\\[\\]]*\\s+)+"
                        + "(?:" + methods + ")\\s*\\([^;]*")) {
                    result.add(i + 1);
                    break;
                }
            }
            if (!result.isEmpty()) return List.copyOf(result);
        }
        var names = new java.util.LinkedHashSet<String>();
        String code = caller.lines().filter(line -> !line.stripLeading().startsWith("package ")
                && !line.stripLeading().startsWith("import ")).collect(java.util.stream.Collectors.joining("\n"));
        matcher = Pattern.compile("\\b[A-Z][A-Za-z0-9_]*\\.([A-Za-z_$][A-Za-z0-9_$]*)\\b").matcher(code);
        while (matcher.find()) names.add(matcher.group(1));
        matcher = Pattern.compile("\\b([a-z_$][A-Za-z0-9_$]*)\\s*\\.").matcher(code);
        while (matcher.find()) names.add(matcher.group(1));
        var result = new ArrayList<Integer>();
        for (int i = 0; i < target.size(); i++) {
            String line = target.get(i);
            if (line.contains("class ") || line.contains("interface ") || line.contains("enum ")
                    || names.stream().anyMatch(name -> Pattern.compile("\\b" + Pattern.quote(name) + "\\b").matcher(line).find()))
                result.add(i + 1);
            if (result.size() >= 4) break;
        }
        return result.isEmpty() ? List.of(1) : result;
    }

    /**
     * Prioritize Java declarations that contain an executable string literal
     * matching a verified trusted HTML token. Sanitized aliases and unknown
     * provenance are intentionally excluded. The files are already inside the
     * verified pinned source inventory; this only changes collection order.
     */
    List<SourceVisit> trustedLiteralVisits(List<Collected> items, ReleaseEvidence.Source source, List<Entry> files) {
        var priorityTokens = new java.util.LinkedHashSet<String>();
        var remainingTokens = new java.util.LinkedHashSet<String>();
        for (var item : items) {
            if (!("SNAPSHOT".equals(item.kind()) || "BASELINE".equals(item.kind()))) continue;
            var values = item.data().path("selectorTokens");
            if (!values.isArray()) continue;
            values.forEach(value -> {
                String token = value.path("token").asText("");
                if ("TRUSTED_LITERAL".equals(value.path("provenance").asText())
                        && token.matches("[A-Za-z_][A-Za-z0-9_-]{0,63}")) {
                    boolean primary = "SNAPSHOT".equals(item.kind()) && "form".equals(value.path("tag").asText())
                            && Set.of("id", "name").contains(value.path("attribute").asText());
                    (primary ? priorityTokens : remainingTokens).add(token);
                }
            });
        }
        priorityTokens.addAll(remainingTokens);
        var tokens = priorityTokens;
        if (tokens.isEmpty()) return List.of();
        var result = new ArrayList<SourceVisit>();
        int inspectedBytes = 0;
        String module = files.stream().map(Entry::path).map(path -> {
            var matcher = Pattern.compile("^bank-scripts/([A-Za-z0-9_][-A-Za-z0-9_.]{0,63})/src/").matcher(path);
            return matcher.find() ? matcher.group(1) : null;
        }).filter(java.util.Objects::nonNull).findFirst().orElse(null);
        if (module == null || repository == null) return List.copyOf(result);
        String mainRoot = "bank-scripts/" + module + "/src/main/java/";
        var known = new java.util.HashMap<String, Entry>();
        files.forEach(file -> known.put(file.path(), file));
        for (String token : tokens) {
            if (result.size() >= 4 || inspectedBytes >= maxResolverBytes) break;
            byte[] matches;
            try { matches = git(List.of("grep", "-n", "-F", "--", token, source.commit(), "--", mainRoot), 64 * 1024); }
            catch (IOException noMatchOrBoundedFailure) { continue; }
            var linesByPath = new java.util.LinkedHashMap<String, List<Integer>>();
            for (String row : new String(matches, StandardCharsets.UTF_8).lines().toList()) {
                int first = row.indexOf(':');
                int second = first < 0 ? -1 : row.indexOf(':', first + 1);
                int third = second < 0 ? -1 : row.indexOf(':', second + 1);
                if (first < 1 || second < 0 || third < 0) continue;
                String path = row.substring(first + 1, second);
                if (!path.startsWith(mainRoot) || !BANK_JAVA_PATH.matcher(path).matches()) continue;
                int line;
                try { line = Integer.parseInt(row.substring(second + 1, third)); }
                catch (NumberFormatException invalid) { continue; }
                if (containsJavaStringToken(row.substring(third + 1), token))
                    linesByPath.computeIfAbsent(path, ignored -> new ArrayList<>()).add(line);
            }
            for (var match : linesByPath.entrySet()) {
                if (result.size() >= 4 || inspectedBytes >= maxResolverBytes) break;
                if (result.stream().anyMatch(visit -> visit.file().path().equals(match.getKey()))) continue;
                Entry entry = known.get(match.getKey());
                if (entry == null) {
                    byte[] bytes;
                    try { bytes = git(List.of("show", source.commit() + ":" + match.getKey()), MAX_SOURCE_BYTES); }
                    catch (IOException invalid) { continue; }
                    inspectedBytes += bytes.length;
                    if (bytes.length == 0 || inspectedBytes > maxResolverBytes) break;
                    String content;
                    try { content = FailureEvent.utf8(bytes); }
                    catch (IOException invalid) { continue; }
                    if (containsCredential(content)) continue;
                    entry = new Entry("f" + (files.size() + result.size()), match.getKey(),
                            ReleaseEvidence.sha256(bytes), bytes.length, false, false, source.commit());
                }
                result.add(new SourceVisit(entry, null, 1, List.copyOf(match.getValue()), "TRUSTED_LITERAL:"));
            }
        }
        return List.copyOf(result);
    }

    private void collectChangedSelectorSites(List<Collected> items, Pin pin, List<Entry> files) throws IOException {
        var current = items.stream().filter(item -> "SNAPSHOT".equals(item.kind()))
                .flatMap(item -> item.data().path("selectorTokens").valueStream())
                .filter(token -> "TRUSTED_LITERAL".equals(token.path("provenance").asText())).toList();
        var baseline = items.stream().filter(item -> "BASELINE".equals(item.kind()) && "OK".equals(item.status()))
                .map(item -> new Collected(item.id(), item.kind(), item.status(), item.sourceRevision(),
                        item.manifestSha256(), item.digest(), item.file(), item.first(), item.last(),
                        FailureEvent.JSON.valueToTree(Map.of("selectorTokens",
                            item.data().path("selectorTokens").valueStream().filter(token -> !current.contains(token)).toList()))))
                .toList();
        for (var visit : trustedLiteralVisits(baseline, pin.source(), files)) {
            if (!files.contains(visit.file())) continue;
            var declaration = source(visit.file());
            String owner = Path.of(visit.file().path()).getFileName().toString().replaceFirst("[.]java$", "");
            for (int line : visit.anchors()) {
                var field = Pattern.compile("([A-Z][A-Z_0-9]*)\\s*=").matcher(declaration.get(line - 1));
                if (!field.find()) continue;
                String fieldName = field.group(1);
                var aliases = new java.util.LinkedHashMap<String, Integer>();
                aliases.put(fieldName, line);
                if (usesTransactionsProfile(pin)) {
                    var alias = Pattern.compile("String\\s+([A-Z][A-Z_0-9]*)\\s*=\\s*\"table\"\\s*\\+\\s*"
                            + Pattern.quote(fieldName) + "\\s*;");
                    for (int i = 0; i < declaration.size(); i++) {
                        var match = alias.matcher(declaration.get(i));
                        if (match.find()) aliases.put(match.group(1), i + 1);
                    }
                }
                for (var entry : aliases.entrySet()) {
                    var usage = Pattern.compile(Pattern.quote(owner + "." + entry.getKey()) + "(?![A-Za-z0-9_])");
                    for (var file : files) {
                        if (!JavaRepairWorkspace.editable(file)) continue;
                        var lines = source(file);
                        for (int index = 0; index < lines.size(); index++) {
                            String text = lines.get(index);
                            if (!text.contains("locator(") || !usage.matcher(text).find()) continue;
                            if (usesTransactionsProfile(pin)) {
                                final int callLine = index + 1;
                                var method = JavaSourceUnits.parse(String.join("\n", lines)).stream()
                                        .filter(unit -> unit.method() && unit.covers(callLine, callLine)).findFirst();
                                if (method.isEmpty()) continue;
                                var unit = method.orElseThrow();
                                var body = String.join("\n", lines.subList(unit.first() - 1, unit.last()));
                                int lastField = Math.max(line, entry.getValue());
                                int fieldLimit = Math.min(declaration.size(), lastField + 12);
                                for (int i = lastField; i < fieldLimit; i++) {
                                    var dependency = Pattern.compile("([A-Z][A-Z_0-9]*)\\s*=").matcher(declaration.get(i));
                                    if (dependency.find() && body.contains(owner + "." + dependency.group(1))) {
                                        lastField = i + 1;
                                    }
                                }
                                addSelectorSource(items, pin, visit.file(), line, lastField, declaration);
                                addSelectorSource(items, pin, file, unit.first(), unit.last(), lines);
                            } else {
                                addSelectorSource(items, pin, visit.file(), line, line, declaration);
                                addSelectorSource(items, pin, file, index + 1, index + 1, lines);
                            }
                            break;
                        }
                    }
                }
                if (items.size() >= 7) return;
            }
        }
    }

    private static void addSelectorSource(List<Collected> items, Pin pin, Entry file, int first, int last, List<String> lines) {
        add(items, "SOURCE", "OK", pin.source().commit(), pin.source().manifestSha256(), file.digest(),
                file.id(), first, last, Map.of("file", Map.of("id", file.id(), "path", file.path(),
                    "sdk", file.sdk(), "editable", file.editable(), "digest", file.digest()),
                    "range", new SourceRange(file.id(), first, last),
                    "role", "FAILURE_REFERENCE", "lines", lines.subList(first - 1, last)));
    }

    private static boolean containsJavaStringToken(String line, String token) {
        String quoted = "[\\\"'][^\\\"']*" + Pattern.quote(token) + "[^\\\"']*[\\\"']";
        return Pattern.compile(quoted).matcher(line).find();
    }

    private static List<Integer> referenceLines(List<String> lines, List<Integer> anchors, boolean expandMethods) {
        var selected = new java.util.TreeSet<Integer>();
        for (int anchor : anchors) {
            int start = expandMethods ? Math.max(1, anchor - 3) : anchor;
            int end = expandMethods ? Math.min(lines.size(), anchor + 3) : anchor;
            int open = -1;
            if (expandMethods) {
            for (int line = anchor; line <= Math.min(lines.size(), anchor + 12); line++) {
                if (lines.get(line - 1).contains("{")) { open = line; break; }
            }
            if (open >= 0) {
                int depth = 0;
                int limit = Math.min(lines.size(), Math.max(open, anchor) + 120);
                boolean inBlockComment = false;
                for (int line = open; line <= limit; line++) {
                    String value = lines.get(line - 1);
                    for (int i = 0; i < value.length(); i++) {
                        char current = value.charAt(i);
                        char next = i + 1 < value.length() ? value.charAt(i + 1) : '\0';
                        if (inBlockComment) {
                            if (current == '*' && next == '/') { inBlockComment = false; i++; }
                        } else if (current == '/' && next == '*') { inBlockComment = true; i++; }
                        else if (current == '/' && next == '/') break;
                        else if (current == '"' || current == '\'') {
                            char quote = current;
                            for (i++; i < value.length(); i++) {
                                if (value.charAt(i) == '\\') { i++; continue; }
                                if (value.charAt(i) == quote) break;
                            }
                        } else if (current == '{') depth++;
                        else if (current == '}') depth--;
                    }
                    end = line;
                    if (depth <= 0 && line >= open) break;
                }
            }
            }
            for (int line = start; line <= end; line++) selected.add(line);
        }
        return List.copyOf(selected);
    }

    private static Set<String> referencedClasses(String text) {
        return referencedClasses(text, true);
    }

    private static Set<String> referencedClasses(String text, boolean constructorsFirst) {
        var names = new java.util.LinkedHashSet<String>();
        // A direct new-instance call is an explicit application call-path edge.
        // Follow it before general constructors/imports, which often lead to SDK
        // support types and can consume the bounded evidence packet first.
        var invoked = Pattern.compile("\\bnew\\s+([A-Z][A-Za-z0-9_]*)\\s*\\([^)]*\\)\\s*\\.\\s*"
                + "[A-Za-z_$][A-Za-z0-9_$]*\\s*\\(").matcher(text);
        while (invoked.find()) names.add(invoked.group(1));
        var constructions = Pattern.compile("\\bnew\\s+([A-Z][A-Za-z0-9_]*)\\b");
        if (constructorsFirst) {
            var matcher = constructions.matcher(text);
            while (matcher.find()) names.add(matcher.group(1));
        }
        // Follow explicitly qualified constants and fields before broad imports
        // and declarations. These are common anchors from a failing lookup and
        // otherwise can be starved by unrelated files.
        var qualifiers = Pattern.compile("\\b([A-Z][A-Za-z0-9_]*)\\s*\\.\\s*[A-Z][A-Za-z0-9_]*\\b").matcher(text);
        while (qualifiers.find()) names.add(qualifiers.group(1));
        if (!constructorsFirst) {
            var matcher = constructions.matcher(text);
            while (matcher.find()) names.add(matcher.group(1));
        }
        var patterns = List.of(
                Pattern.compile("(?m)^\\s*import\\s+(?:static\\s+)?[A-Za-z_$][A-Za-z0-9_$.]*\\.([A-Z][A-Za-z0-9_]*)\\s*;"),
                Pattern.compile("\\b([A-Z][A-Za-z0-9_]*)\\s+[a-z_$][A-Za-z0-9_$]*\\b"),
                Pattern.compile("\\b(?:extends|implements)\\s+([A-Z][A-Za-z0-9_]*)\\b"));
        for (var pattern : patterns) {
            var matcher = pattern.matcher(text);
            while (matcher.find()) names.add(matcher.group(1));
        }
        return java.util.Collections.unmodifiableSet(names);
    }

    private static String sha256(byte[] value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private List<Entry> buildInventory(ReleaseEvidence.Source source) throws IOException {
        boolean accounts = source.equals(accountsRelease.source(source.bundleDigest()));
        boolean transactions = source.equals(transactionsRelease.source(source.bundleDigest()));
        Path directory = transactions ? transactionsManifests : accounts ? accountsManifests : manifests;
        String editable = transactions ? transactionsEditableFile : accountsEditableFile;
        byte[] manifest = ReleaseEvidence.read(directory.resolve(source.manifestSha256() + ".tsv"), 8192);
        if (!source.verifies(manifest)) throw new IllegalArgumentException();
        var lines = new String(manifest, StandardCharsets.US_ASCII).lines().skip(1).toList();
        var entries = new ArrayList<Entry>();
        for (int i = 0; i < lines.size(); i++) {
            var f = lines.get(i).split("\\t", -1);
            boolean sdk = f[0].contains("bank-script-api/src/main/java/") || f[0].startsWith("hintsdk/src/main/java/");
            entries.add(new Entry("f" + i, f[0], f[1], Integer.parseInt(f[2]), sdk, !(accounts || transactions) || f[0].equals(editable), accounts || transactions ? source.commit() : null));
        }
        discover(source, entries);
        return List.copyOf(entries);
    }

    private void discover(ReleaseEvidence.Source source, List<Entry> entries) {
        if (repository == null || entries.size() >= maxInitialFiles) return;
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
        while (cursor < entries.size() && entries.size() < maxInitialFiles) {
            Entry current = entries.get(cursor++);
            String text;
            try { text = sourceText(current); } catch (IOException | IllegalArgumentException error) { continue; }
            Matcher names = JAVA_NAME.matcher(text);
            while (names.find() && entries.size() < maxInitialFiles) {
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
        if (FailureEvent.JSON.writeValueAsBytes(result).length <= TOOL_RECEIPT_BYTES) return result;
        return new Receipt(id, "TOOL_OUTPUT_LIMIT", FailureEvent.JSON.valueToTree(Map.of()), List.of());
    }
}
