package local.bankscriptrepair.incident;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

import static local.bankscriptrepair.incident.InvestigationContract.*;

record CodingTaskPackage(UUID packageId, int schemaVersion, UUID incidentId, UUID investigationId,
                         String sourceRevision, String sourceManifestDigest, String artifactDigest, long activationEpoch,
                         String collectorDigest, String findingsDigest, String packageDigest, String readinessStatus,
                         List<String> missingEvidence, Specification repairSpecification, List<String> evidenceIds,
                         List<InvestigationEvidence.SourceFile> sourceFiles, List<Turn> additionalEvidence,
                         List<VerifiedFormEvidence.Form> currentForms, List<VerifiedFormEvidence.Form> baselineForms,
                         boolean unchangedSanitizedControls, InvestigationEvidence.BehavioralScope behavioralScope) {
    private static final Pattern METHOD = Pattern.compile("^\\s+(?:(?:public|private|protected|static|final) +)*"
            + "(?:<[^>]+> +)?[\\w.$<>?]+ +[\\w$]+\\s*\\([^;]*");
    private static final Pattern RECEIVER = Pattern.compile("\\b(?:var|[A-Z][\\w$]*)\\s+([\\w$]+)\\s*=\\s*new\\s+([A-Z][\\w$]*)\\s*\\(");
    private static final Pattern QUALIFIED = Pattern.compile("\\b([A-Z][\\w$]*)\\.([A-Z][A-Z_0-9]*)\\b");
    private static final int MAX_ADDITIONAL_READS = 16;

    record Specification(String operation, String failureClassification, List<String> affectedTests,
                         List<String> preservedBehavior, List<String> positiveTests, List<String> negativeTests) {}

    static CodingTaskPackage prepare(UUID investigation, Pin pin, Findings findings, InvestigationEvidence.Packet packet,
                                     List<Turn> parent, InvestigationEvidence evidence) {
        var missing = new LinkedHashSet<String>();
        var verifiedSource = new java.util.LinkedHashMap<String, InvestigationEvidence.Entry>();
        var pinnedLines = new java.util.LinkedHashMap<String, List<String>>();
        try {
            for (var entry : evidence.inventory(pin.source())) {
                try {
                    pinnedLines.put(entry.id(), evidence.sourceText(entry).lines().toList());
                    verifiedSource.put(entry.id(), entry);
                } catch (IOException | IllegalArgumentException unavailable) {
                    // This handle cannot be used for readiness or exposed by the package.
                }
            }
        } catch (IOException | IllegalArgumentException unavailable) {
            missing.add("PINNED_SOURCE");
        }

        var references = new LinkedHashSet<SourceCitation>();
        findings.hypotheses().forEach(hypothesis -> references.addAll(hypothesis.source()));
        findings.plan().forEach(step -> references.addAll(step.source()));
        var reads = new ArrayList<Turn>();
        UUID id = UUID.randomUUID();
        boolean editableCallSite = false;
        for (var reference : references) {
            var entry = verifiedSource.get(reference.file());
            boolean cited = parent.stream().anyMatch(turn -> turn.receipt().id().equals(reference.evidence())
                    && turn.receipt().sourceRanges().stream().anyMatch(range -> range.file().equals(reference.file())
                        && range.first() <= reference.first() && range.last() >= reference.last())
                    && entry != null && entry.digest().equals(turn.receipt().data().path("file").path("digest").asText()));
            if (entry == null || !cited) {
                missing.add("VERIFIED_SOURCE_CITATION");
                continue;
            }
            if (JavaRepairWorkspace.editable(entry) && !isTest(entry.path())) editableCallSite = true;
            addRead(reads, id, pin, evidence, entry, Math.max(1, reference.first() - 5),
                    Math.min(65535, Math.max(reference.first() + 10, reference.last())), reference.first(),
                    reference.last(), "CITED_DECLARATION");
        }
        if (!editableCallSite) missing.add("EDITABLE_CALL_SITE");
        if (findings.plan().isEmpty()) missing.add("REPAIR_REQUIREMENTS");
        if (!has(parent, Tool.RUN_EVIDENCE)) missing.add("RUNTIME_FAILURE");
        boolean layout = pin.classification() != null
                && pin.classification().category() == local.bankscriptrepair.hintsdk.FailureContext.Category.LAYOUT_CANDIDATE;
        if (pin.classification() == null)
            layout = packet.items().stream().filter(item -> "RUNTIME".equals(item.kind()) && "OK".equals(item.status()))
                    .flatMap(item -> item.data().path("events").valueStream())
                    .anyMatch(event -> "MATCH_COUNT".equals(event.path("kind").asText())
                            && event.path("count").asInt(-1) == 0
                            && pin.anchor().pageRole().name().equals(event.path("pageRole").asText()));
        if (layout && !hasSnapshot(parent, "anchor")) missing.add("CURRENT_SNAPSHOT");
        if (layout && pin.baseline() != null && !hasSnapshot(parent, "baseline")) missing.add("PINNED_BASELINE");

        var literalIds = new LinkedHashSet<String>();
        parent.stream().filter(t -> t.action().tool() == Tool.SNAPSHOT).forEach(t ->
                t.receipt().data().path("selectorTokens").forEach(token -> {
                    if ("TRUSTED_LITERAL".equals(token.path("provenance").asText()) && "id".equals(token.path("attribute").asText()))
                        literalIds.add(token.path("token").asText());
                }));
        var tests = new LinkedHashSet<String>();
        packet.items().stream().filter(item -> "RELATED_TEST".equals(item.data().path("role").asText()))
                .map(InvestigationEvidence.Collected::file).filter(verifiedSource::containsKey).forEach(tests::add);
        references.stream().map(SourceCitation::file).filter(verifiedSource::containsKey)
                .filter(file -> isTest(verifiedSource.get(file).path())).forEach(tests::add);
        for (var entry : verifiedSource.values()) {
            if (!isTest(entry.path()) || reads.size() >= MAX_ADDITIONAL_READS) continue;
            try {
                var lines = evidence.sourceText(entry).lines().toList();
                for (int i = 0; i < lines.size() && reads.size() < MAX_ADDITIONAL_READS; i++) {
                    String line = lines.get(i);
                    if (literalIds.stream().noneMatch(token -> line.contains("\"#" + token + "\""))) continue;
                    tests.add(entry.id());
                    addRead(reads, id, pin, evidence, entry, Math.max(1, i - 7), i + 3, i + 1, i + 1, "AFFECTED_TEST_BEHAVIOR");
                    for (int branch = i - 8; branch >= Math.max(0, i - 24); branch--) {
                        if (lines.get(branch).stripLeading().startsWith("if (")) {
                            addRead(reads, id, pin, evidence, entry, branch + 1, branch + 5, branch + 1, branch + 1, "AFFECTED_TEST_BRANCH");
                            break;
                        }
                        if (lines.get(branch).stripLeading().startsWith("@")) break;
                    }
                }
            } catch (IOException | IllegalArgumentException unavailable) {
                if (tests.contains(entry.id())) missing.add("AFFECTED_TEST_BEHAVIOR");
            }
        }

        var forms = layout ? evidence.verifiedForms(pin) : new InvestigationEvidence.FormEvidence(List.of(), List.of(), false);
        var currentForms = forms.current();
        var baselineForms = forms.baseline();
        if (layout && currentForms.stream().anyMatch(form -> !form.controls().isEmpty())) {
            if (currentForms.stream().noneMatch(form -> form.trustedId() != null)) missing.add("SELECTOR_PROVENANCE");
            if (!forms.unchangedSanitizedControls() && currentForms.stream().noneMatch(form ->
                    form.trustedId() != null && form.method() != null && form.action() != null
                    && form.controls().stream().allMatch(control -> control.type() != null)))
                missing.add("FORM_CONTROL_METADATA");
            if (tests.isEmpty()) missing.add("AFFECTED_TEST_BEHAVIOR");
        }

        var scope = layout ? evidence.behavioralScope(pin, forms) : null;
        if (layout && currentForms.stream().anyMatch(form -> !form.controls().isEmpty()) && evidence.hasBehavioralProfile()) {
            if (scope == null) missing.add("BEHAVIORAL_SCOPE");
            var complete = enrichFormFlow(id, pin, evidence, verifiedSource, pinnedLines, references, tests, literalIds, reads);
            if (!complete) missing.add("COMPLETE_FORM_REPAIR_SOURCE");
        }

        var preserved = findings.plan().stream().map(RepairStep::preserve).filter(java.util.Objects::nonNull).toList();
        var negativeTests = findings.plan().stream().map(RepairStep::negativeTest).filter(java.util.Objects::nonNull).toList();
        var specification = new Specification(pin.anchor().operation().name(),
                pin.classification() == null ? "UNKNOWN" : pin.classification().reason().name(), List.copyOf(tests),
                preserved.isEmpty() ? List.of("Preserve unaffected behavior and authorization.") : preserved,
                findings.plan().stream().map(RepairStep::test).toList(),
                negativeTests.isEmpty() ? List.of("Verify the relevant rejection path and reject ambiguity.") : negativeTests);
        var files = verifiedSource.values().stream().map(entry -> new InvestigationEvidence.SourceFile(entry.id(),
                entry.path(), entry.sdk(), JavaRepairWorkspace.editable(entry), entry.digest())).toList();
        var unsigned = new CodingTaskPackage(id, 2, pin.incident(), investigation, pin.source().commit(),
                pin.source().manifestSha256(), pin.source().bundleDigest(), pin.epoch(), packet.digest(), digest(findings), "",
                missing.isEmpty() ? "READY" : "BLOCKED", List.copyOf(missing), specification,
                parent.stream().map(turn -> turn.receipt().id()).toList(), files, List.copyOf(reads), currentForms, baselineForms, forms.unchangedSanitizedControls(), scope);
        if (FailureEvent.JSON.writeValueAsBytes(unsigned).length > 48_000) {
            // Keep the pin and the reason for blocking. The collector and parent receipts remain independently durable.
            missing.add("PACKAGE_TRANSPORT_LIMIT");
            unsigned = new CodingTaskPackage(id, 2, pin.incident(), investigation, pin.source().commit(),
                    pin.source().manifestSha256(), pin.source().bundleDigest(), pin.epoch(), packet.digest(), digest(findings), "",
                    "BLOCKED", List.copyOf(missing), specification, unsigned.evidenceIds(), files, List.of(),
                    List.of(), List.of(), false, scope);
        }
        return unsigned.withDigest(digest(unsigned));
    }

    boolean verifies(UUID investigation, Pin pin, Findings findings, InvestigationEvidence.Packet packet) {
        return (schemaVersion == 1 || schemaVersion == 2) && investigationId.equals(investigation) && incidentId.equals(pin.incident())
                && sourceRevision.equals(pin.source().commit()) && sourceManifestDigest.equals(pin.source().manifestSha256())
                && artifactDigest.equals(pin.source().bundleDigest()) && activationEpoch == pin.epoch()
                && collectorDigest.equals(packet.digest()) && findingsDigest.equals(digest(findings))
                && packageDigest.equals(digest(withDigest("")));
    }

    private CodingTaskPackage withDigest(String digest) {
        return new CodingTaskPackage(packageId, schemaVersion, incidentId, investigationId, sourceRevision,
                sourceManifestDigest, artifactDigest, activationEpoch, collectorDigest, findingsDigest, digest,
                readinessStatus, missingEvidence, repairSpecification, evidenceIds, sourceFiles, additionalEvidence,
                currentForms, baselineForms, unchangedSanitizedControls, behavioralScope);
    }

    private static boolean enrichFormFlow(UUID id, Pin pin, InvestigationEvidence evidence,
                                          Map<String, InvestigationEvidence.Entry> files, Map<String, List<String>> source,
                                          java.util.Set<SourceCitation> references, java.util.Set<String> tests,
                                          java.util.Set<String> literalIds, List<Turn> reads) {
        var callSite = references.stream().filter(ref -> files.containsKey(ref.file()) && !isTest(files.get(ref.file()).path()))
                .filter(ref -> source.get(ref.file()).get(ref.first() - 1).contains(".locator(")).findFirst().orElse(null);
        if (callSite == null) return false;
        var code = source.get(callSite.file());
        int start = Math.max(0, callSite.first() - 12), end = Math.min(code.size(), callSite.first() + 24);
        var flow = new java.util.TreeSet<Integer>();
        var receivers = new java.util.LinkedHashMap<String, String>();
        var selectors = new java.util.LinkedHashSet<String>();
        for (int line = start; line < end; line++) {
            String text = code.get(line);
            var receiver = RECEIVER.matcher(text);
            if (receiver.find()) receivers.put(receiver.group(1), receiver.group(2));
            if (line + 1 < callSite.first()) continue;
            if (text.matches(".*(?:\\.locator\\(|getAttribute\\(|\\.fill\\(|\\.status\\(|\\.blocked\\(|\\.navigate\\(|throw |\\bResponse\\s).*")) {
                flow.add(line + 1);
                if (text.contains("||") || text.stripTrailing().endsWith(",")) flow.add(line + 2);
            }
            if (text.strip().equals("}") && flow.contains(line)) flow.add(line + 1);
            if (text.contains(".locator(")) {
                var selector = QUALIFIED.matcher(text);
                while (selector.find()) selectors.add(selector.group());
            }
        }
        var core = new ArrayList<Turn>();
        boolean flowCovered = addCore(core, id, pin, evidence, files.get(callSite.file()), List.copyOf(flow), "FORM_FLOW");
        var dependencies = new java.util.LinkedHashMap<String, java.util.TreeSet<Integer>>();
        boolean locatorContract = false;
        for (var receiver : receivers.entrySet()) {
            for (String member : List.of("read", "fill")) {
                if (flow.stream().noneMatch(line -> code.get(line - 1).contains(receiver.getKey() + "." + member + "(")))
                    continue;
                var declaration = findMember(files, source, receiver.getValue(), member);
                if (declaration == null) continue;
                var lines = source.get(declaration.file());
                var selected = dependencies.computeIfAbsent(declaration.file(), key -> new java.util.TreeSet<>());
                selected.add(declaration.first());
                for (int i = declaration.first(); i < Math.min(lines.size(), declaration.first() + 10); i++) {
                    if (METHOD.matcher(lines.get(i)).matches() && lines.get(i).contains(" throws ")) break;
                    if (lines.get(i).matches(".*(?:\\.count\\(|!=\\s*1|throw |return |\\.fill\\(|\\bread\\().*"))
                        selected.add(i + 1);
                    if (lines.get(i).contains(".count(")) locatorContract = true;
                }
            }
        }
        boolean selectorsCovered = !selectors.isEmpty();
        for (var selector : selectors) {
            var parts = selector.split("\\.");
            var declaration = findMember(files, source, parts[0], parts[1]);
            if (declaration == null) selectorsCovered = false;
            else dependencies.computeIfAbsent(declaration.file(), key -> new java.util.TreeSet<>()).add(declaration.first());
        }
        for (var entry : dependencies.entrySet())
            selectorsCovered &= addCore(core, id, pin, evidence, files.get(entry.getKey()), List.copyOf(entry.getValue()),
                    "REFERENCED_DECLARATION");

        boolean positive = false, negative = false, affected = false;
        for (String file : tests) {
            var lines = source.get(file);
            if (lines == null) continue;
            var selected = new java.util.TreeSet<Integer>();
            for (int first = 0; first < lines.size(); first++) {
                if (!lines.get(first).matches("\\s+(?:(?:public|protected|private) )?void [\\w$]+\\(.*")) continue;
                int last = first + 1;
                String declaration = lines.get(first);
                String indentation = declaration.substring(0, declaration.length() - declaration.stripLeading().length());
                while (last < lines.size() && !lines.get(last).stripTrailing().equals(indentation + "}")
                        && last - first < 60) last++;
                if (last >= lines.size() || last - first == 60) continue;
                String body = String.join("\n", lines.subList(first, last));
                boolean usesOperation = body.toLowerCase(java.util.Locale.ROOT)
                        .contains("." + pin.anchor().operation().name().toLowerCase(java.util.Locale.ROOT) + "(");
                boolean stale = literalIds.stream().anyMatch(token -> body.contains("\"#" + token + "\""));
                boolean rejected = !negative && usesOperation && body.contains("assertThrows") && body.matches("(?s).*FailureReason\\.[A-Z_]*AUTH[A-Z_]*.*");
                boolean accepted = !positive && usesOperation && body.contains("try (") && body.contains("assertEquals");
                if (!stale && !rejected && !accepted) continue;
                affected |= stale;
                negative |= rejected;
                positive |= accepted;
                selected.add(first + 1);
                if (first > 0 && lines.get(first - 1).stripLeading().startsWith("@")) selected.add(first);
                for (int i = first + 1; i < last; i++) {
                    String line = lines.get(i).strip();
                    if (line.matches(".*(?:set[A-Z][\\w]*\\(|try \\(|assertThrows|assertFailure\\(|\\bif \\(|\\} else \\{|run[A-Z][\\w]*\\(|\\.exitCode\\(|failureReason|\\.url\\(|assertOmitted).*")
                            || literalIds.stream().anyMatch(token -> line.contains("\"#" + token + "\""))
                            || (rejected && line.startsWith("assertFalse("))
                            || (usesOperation && line.toLowerCase(java.util.Locale.ROOT)
                            .contains("." + pin.anchor().operation().name().toLowerCase(java.util.Locale.ROOT) + "(")))
                        selected.add(i + 1);
                }
                if (stale && usesOperation) for (int i = first; i <= last; i++) selected.add(i + 1);
                first = last;
            }
            if (!addCore(core, id, pin, evidence, files.get(file), List.copyOf(selected), "AFFECTED_TEST_BEHAVIOR")) return false;
        }
        if (!(flowCovered && selectorsCovered && locatorContract && positive && negative && affected)) return false;
        reads.clear();
        reads.addAll(core);
        return true;
    }

    private static SourceRange findMember(Map<String, InvestigationEvidence.Entry> files, Map<String, List<String>> source,
                                          String owner, String member) {
        var entries = files.values().stream().filter(entry -> entry.path().endsWith("/" + owner + ".java")).toList();
        if (entries.size() != 1) return null;
        String file = entries.getFirst().id();
        var lines = source.get(file);
        Pattern declaration = Pattern.compile("^\\s+.*[ \\t]" + Pattern.quote(member) + "\\s*(?:=|\\()");
        var matches = new ArrayList<Integer>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (declaration.matcher(line).find() && (line.contains(" final ") || METHOD.matcher(line).matches())) matches.add(i + 1);
        }
        return matches.size() == 1 ? new SourceRange(file, matches.getFirst(), matches.getFirst()) : null;
    }

    private static boolean addCore(List<Turn> core, UUID id, Pin pin, InvestigationEvidence evidence,
                                   InvestigationEvidence.Entry entry, List<Integer> selected, String role) {
        if (selected.isEmpty()) return true;
        var pending = new java.util.TreeSet<>(selected);
        while (!pending.isEmpty()) {
            int first = pending.getFirst(), last = Math.min(first + 19, pending.getLast());
            int before = core.size();
            addRead(core, id, pin, evidence, entry, first, last, first, first, role);
            if (core.size() == before) return false;
            var receipt = core.getLast().receipt();
            var range = receipt.sourceRanges().getFirst();
            var data = (tools.jackson.databind.node.ObjectNode) receipt.data();
            data.set("coreLines", FailureEvent.JSON.valueToTree(List.copyOf(pending.headSet(range.last(), true))));
            pending.headSet(range.last(), true).clear();
        }
        return true;
    }

    static CodingTaskPackage decode(String json) {
        var tree = (tools.jackson.databind.node.ObjectNode) FailureEvent.JSON.readTree(json);
        if (tree.path("schemaVersion").asInt() == 1 && !tree.has("behavioralScope")) tree.putNull("behavioralScope");
        return FailureEvent.JSON.treeToValue(tree, CodingTaskPackage.class);
    }

    private static boolean has(List<Turn> evidence, Tool tool) {
        return evidence.stream().anyMatch(turn -> turn.action().tool() == tool && "OK".equals(turn.receipt().status()));
    }

    private static boolean hasSnapshot(List<Turn> evidence, String id) {
        return evidence.stream().anyMatch(turn -> turn.action().tool() == Tool.SNAPSHOT && "OK".equals(turn.receipt().status())
                && id.equals(turn.action().args(Snapshot.class).id()));
    }

    private static boolean isTest(String path) {
        return ("/" + path).contains("/src/test/java/");
    }

    private static void addRead(List<Turn> reads, UUID id, Pin pin, InvestigationEvidence evidence,
                                InvestigationEvidence.Entry entry, int first, int last, int anchorFirst, int anchorLast, String role) {
        if (reads.size() >= MAX_ADDITIONAL_READS || reads.stream().anyMatch(turn -> turn.receipt().sourceRanges().stream()
                .anyMatch(range -> range.file().equals(entry.id()) && range.first() <= anchorFirst && range.last() >= anchorLast))) return;
        Tool tool = entry.sdk() ? Tool.READ_SDK : Tool.READ_SOURCE;
        var action = new Action(tool, FailureEvent.JSON.valueToTree(new Read(entry.id(), first, Math.min(last, first + 19))));
        var ticket = UUID.nameUUIDFromBytes((id + ":" + reads.size()).getBytes(StandardCharsets.UTF_8));
        try {
            var receipt = evidence.execute(new InvestigationQueue.Work(pin, new Turn(ticket, 1, action, null), true));
            if (!"OK".equals(receipt.status()) || !receipt.data().isObject()) return;
            var data = (tools.jackson.databind.node.ObjectNode) receipt.data();
            data.put("role", role);
            data.put("anchorFirst", anchorFirst);
            data.put("anchorLast", anchorLast);
            data.put("editable", JavaRepairWorkspace.editable(entry));
            reads.add(new Turn(ticket, 0, action,
                    new Receipt("p" + (reads.size() + 1), "OK", data, receipt.sourceRanges())));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static String digest(Object value) {
        JsonNode tree = FailureEvent.JSON.valueToTree(value);
        if (value instanceof CodingTaskPackage task && task.schemaVersion() == 1)
            ((tools.jackson.databind.node.ObjectNode) tree).remove("behavioralScope");
        JsonNode canonical = InvestigationEvidence.canonical(tree);
        return FailureEvent.digest(FailureEvent.JSON.writeValueAsBytes(canonical));
    }
}
