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
                         boolean unchangedSanitizedControls, InvestigationEvidence.BehavioralScope behavioralScope,
                         List<EditRange> editScope, String validationProfileDigest,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                         List<RepairRequirements.Resolution> requirementResolutions,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                         ParserCompatibility.Proof parserCompatibility) {
    record EditRange(String file, int first, int last, String digest) {}
    record CitationUnits(List<JavaSourceUnits.Unit> declarations, EditRange edit) {}
    private static final Pattern RECEIVER = Pattern.compile("\\b(?:var|[A-Z][\\w$]*)\\s+([\\w$]+)\\s*=\\s*new\\s+([A-Z][\\w$]*)\\s*\\(");
    private static final Pattern QUALIFIED = Pattern.compile("\\b([A-Z][\\w$]*)\\.([A-Z][A-Z_0-9]*)\\b");
    private static final int MAX_ADDITIONAL_READS = 16;

    record Specification(String operation, String failureClassification, List<String> affectedTests,
                         List<String> preservedBehavior, List<String> positiveTests, List<String> negativeTests,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                         List<ReviewedValidation.NegativeContract> negativeContracts) {}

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
        var allowed = new LinkedHashSet<EditRange>();
        UUID id = UUID.randomUUID();
        var planReferences = new LinkedHashSet<SourceCitation>();
        findings.plan().forEach(step -> planReferences.addAll(step.source()));
        if (planReferences.isEmpty()) missing.add("REPAIR_REQUIREMENTS");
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
        boolean accounts = evidence.usesAccountsProfile(pin);
        boolean transactions = evidence.usesTransactionsProfile(pin);
        boolean selectorSubstitution = accounts || transactions;
        boolean login = pin.anchor().operation().name().equals("LOGIN");
        var forms = layout && login ? evidence.verifiedForms(pin) : new InvestigationEvidence.FormEvidence(List.of(), List.of(), false);
        var currentForms = forms.current();
        var baselineForms = forms.baseline();
        var scope = layout ? evidence.behavioralScope(pin, forms) : null;
        String profileDigest = null;
        List<ReviewedValidation.NegativeContract> negativeContracts = null;
        boolean verifiedFormRepair = layout && pin.anchor().operation().name().equals("LOGIN")
                && evidence.hasBehavioralProfile();
        boolean controlsVerified = verifiedFormRepair &&
                reviewedFormShape(currentForms, baselineForms, forms.unchangedSanitizedControls());
        if (selectorSubstitution && (!hasSnapshot(parent, "anchor") || !hasSnapshot(parent, "baseline")
                || !verifiedIdChange(packet))) missing.add(transactions ? "VERIFIED_TRANSACTIONS_LAYOUT" : "VERIFIED_ACCOUNTS_LAYOUT");
        if (verifiedFormRepair || selectorSubstitution) {
            if (verifiedFormRepair && scope == null) missing.add("BEHAVIORAL_SCOPE");
            if (verifiedFormRepair && !controlsVerified) missing.add("FORM_CONTROL_ROLES");
            try {
                profileDigest = evidence.reviewedValidation(pin).digest();
            } catch (IOException invalid) {
                missing.add("VALIDATION_PROFILE");
            }
        }

        if (transactions && profileDigest != null) {
            try {
                negativeContracts = evidence.transactionNegativeContracts(profileDigest);
            } catch (IOException | tools.jackson.core.JacksonException invalid) {
                missing.add("VALIDATION_NEGATIVE_CONTRACTS");
            }
        }

        var units = new java.util.LinkedHashMap<String, List<JavaSourceUnits.Unit>>();
        for (var entry : verifiedSource.values()) {
            if (isTest(entry.path()) || !entry.path().endsWith(".java")) continue;
            try {
                units.put(entry.id(), JavaSourceUnits.parse(String.join("\n", pinnedLines.get(entry.id()))));
            } catch (IOException unavailable) {
                // A required declaration that cannot be parsed will fail readiness below.
            }
        }
        var selected = new LinkedHashSet<SourceRange>();
        for (var reference : references) {
            var entry = verifiedSource.get(reference.file());
            if (entry != null && isTest(entry.path())) continue;
            var cited = citationUnits(reference, entry, parent, pinnedLines.get(reference.file()),
                    units.getOrDefault(reference.file(), List.of()), planReferences.contains(reference));
            if (cited == null) {
                missing.add("VERIFIED_SOURCE_UNIT");
                continue;
            }
            for (var declaration : cited.declarations())
                selected.add(new SourceRange(entry.id(), declaration.first(), declaration.last()));
            if (cited.edit() != null) allowed.add(cited.edit());
        }
        if (allowed.isEmpty()) missing.add("EDITABLE_CALL_SITE");
        if (verifiedFormRepair || selectorSubstitution) {
            for (var target : allowed) {
                if (!addDependencies(target, selected, verifiedSource, pinnedLines, units))
                    missing.add("INCOMPLETE_METHOD_DEPENDENCIES");
            }
        }
        var selectedLines = new java.util.LinkedHashMap<String, java.util.TreeSet<Integer>>();
        for (var range : selected) {
            var lines = selectedLines.computeIfAbsent(range.file(), ignored -> new java.util.TreeSet<>());
            for (int line = range.first(); line <= range.last(); line++) lines.add(line);
        }
        for (var entry : selectedLines.entrySet()) {
            if (!addCompleteUnits(reads, id, pin, evidence, verifiedSource.get(entry.getKey()), entry.getValue()))
                missing.add("REQUIRED_SOURCE_LIMIT");
        }

        String findingsDigest = digest(findings);
        Map<Integer, List<RepairRequirements.Id>> legacy = Map.of();
        if (!findings.unresolved().isEmpty()) {
            try {
                legacy = evidence.reviewedRequirements(investigation, findingsDigest);
            } catch (IOException unavailable) {
                missing.add("REQUIREMENT_REVIEW_UNAVAILABLE");
            }
        }
        java.util.Set<Integer> parserReviews = java.util.Set.of();
        if (accounts && findings.requirements() != null && findings.requirements().stream()
                .anyMatch(question -> question.id() == RepairRequirements.Id.UNCLASSIFIED)) {
            try {
                parserReviews = evidence.reviewedParserQuestions(investigation, findingsDigest);
            } catch (IOException unavailable) {
                missing.add("REQUIREMENT_REVIEW_UNAVAILABLE");
            }
        }
        var parserProof = selectorSubstitution && missing.isEmpty() ? evidence.verifyParserCompatibility(pin, profileDigest,
                oldId -> hasPinnedLookup(oldId, selected, allowed, verifiedSource, pinnedLines)) : null;
        if (selectorSubstitution && parserProof == null) missing.add("PARSER_COMPATIBILITY_EVIDENCE");
        var snapshots = java.util.stream.Stream.of("anchor", "baseline")
                .flatMap(which -> parent.stream().filter(turn -> "OK".equals(turn.receipt().status())
                        && turn.action().tool() == Tool.SNAPSHOT && which.equals(turn.action().args(Snapshot.class).id()))
                        .limit(1)).map(turn -> turn.receipt().id()).distinct().toList();
        var sourceAndRuntime = java.util.stream.Stream.concat(
                parent.stream().filter(turn -> turn.action().tool() == Tool.RUN_EVIDENCE && "OK".equals(turn.receipt().status())).limit(1),
                reads.stream()).map(turn -> turn.receipt().id()).toList();
        var resolutions = RepairRequirements.resolve(findings.requirements(), findings.unresolved().size(), legacy,
                snapshots, controlsVerified, forms.unchangedSanitizedControls(), sourceAndRuntime,
                missing.isEmpty() && scope != null && !allowed.isEmpty() && !reads.isEmpty(), profileDigest,
                parserReviews, parserProof != null);
        if (resolutions.stream().anyMatch(result -> result.status() == RepairRequirements.Status.BLOCKED))
            missing.add("UNRESOLVED_REQUIREMENTS");

        var preserved = findings.plan().stream().map(RepairStep::preserve).filter(java.util.Objects::nonNull).toList();
        var negativeTests = findings.plan().stream().map(RepairStep::negativeTest).filter(java.util.Objects::nonNull).toList();
        var specification = new Specification(pin.anchor().operation().name(),
                pin.classification() == null ? "UNKNOWN" : pin.classification().reason().name(),
                selectorSubstitution ? List.of("Existing pinned login, accounts and transaction checks") : List.of(),
                preserved.isEmpty() ? List.of("Preserve unaffected behavior and authorization.") : preserved,
                findings.plan().stream().map(RepairStep::test).toList(),
                negativeTests.isEmpty() ? List.of("Reject missing or ambiguous matches and preserve rejection paths.") : negativeTests,
                negativeContracts);
        var files = verifiedSource.values().stream().map(entry -> new InvestigationEvidence.SourceFile(entry.id(),
                entry.path(), entry.sdk(), JavaRepairWorkspace.editable(entry), entry.digest())).toList();
        var unsigned = new CodingTaskPackage(id, 3, pin.incident(), investigation, pin.source().commit(),
                pin.source().manifestSha256(), pin.source().bundleDigest(), pin.epoch(), packet.digest(), findingsDigest, "",
                missing.isEmpty() ? "READY" : "BLOCKED", List.copyOf(missing), specification,
                parent.stream().map(turn -> turn.receipt().id()).toList(), files, List.copyOf(reads), currentForms, baselineForms, forms.unchangedSanitizedControls(), scope, List.copyOf(allowed), profileDigest, resolutions, parserProof);
        if (FailureEvent.JSON.writeValueAsBytes(unsigned).length > 48_000) {
            // Keep the pin and the reason for blocking. The collector and parent receipts remain independently durable.
            missing.add("PACKAGE_TRANSPORT_LIMIT");
            resolutions = RepairRequirements.resolve(findings.requirements(), findings.unresolved().size(), legacy,
                    snapshots, controlsVerified, forms.unchangedSanitizedControls(), List.of(), false, profileDigest,
                    parserReviews, false);
            if (resolutions.stream().anyMatch(result -> result.status() == RepairRequirements.Status.BLOCKED))
                missing.add("UNRESOLVED_REQUIREMENTS");
            unsigned = new CodingTaskPackage(id, 3, pin.incident(), investigation, pin.source().commit(),
                    pin.source().manifestSha256(), pin.source().bundleDigest(), pin.epoch(), packet.digest(), findingsDigest, "",
                    "BLOCKED", List.copyOf(missing), specification, unsigned.evidenceIds(), files, List.of(),
                    List.of(), List.of(), false, scope, List.of(), profileDigest, resolutions, null);
        }
        return unsigned.withDigest(digest(unsigned));
    }

    static CitationUnits citationUnits(SourceCitation reference, InvestigationEvidence.Entry entry, List<Turn> parent,
                                       List<String> lines, List<JavaSourceUnits.Unit> units, boolean planned) {
        int first = reference.first(), last = reference.last();
        if (entry == null || !entry.id().equals(reference.file()) || first < 1 || last < first || last > lines.size()
                || parent.stream().noneMatch(turn -> {
                    var receipt = turn.receipt();
                    return receipt != null && "OK".equals(receipt.status()) && reference.evidence().equals(receipt.id())
                            && entry.digest().equals(receipt.data().path("file").path("digest").asText())
                            && receipt.sourceRanges().stream().anyMatch(range -> range.file().equals(entry.id())
                                && range.first() <= first && range.last() >= last);
                })) return null;

        for (var unit : units) {
            if (unit.covers(first, last)) {
                var edit = planned && unit.method() && JavaRepairWorkspace.editable(entry)
                        ? new EditRange(entry.id(), unit.first(), unit.last(), entry.digest()) : null;
                return new CitationUnits(List.of(unit), edit);
            }
        }

        var declarations = units.stream().filter(unit -> unit.first() <= last && unit.last() >= first)
                .sorted(java.util.Comparator.comparingInt(JavaSourceUnits.Unit::first)).toList();
        if (declarations.isEmpty() || declarations.getFirst().first() > first) return null;
        int covered = first - 1;
        for (var unit : declarations) {
            if (unit.first() > covered + 1 && lines.subList(covered, unit.first() - 1).stream().anyMatch(line -> !line.isBlank()))
                return null;
            covered = Math.max(covered, unit.last());
        }
        // A citation across declarations supplies context only. Edits still require a plan citation inside one method.
        return covered >= last ? new CitationUnits(declarations, null) : null;
    }

    boolean verifies(UUID investigation, Pin pin, Findings findings, InvestigationEvidence.Packet packet) {
        return (schemaVersion >= 1 && schemaVersion <= 3) && investigationId.equals(investigation) && incidentId.equals(pin.incident())
                && sourceRevision.equals(pin.source().commit()) && sourceManifestDigest.equals(pin.source().manifestSha256())
                && artifactDigest.equals(pin.source().bundleDigest()) && activationEpoch == pin.epoch()
                && collectorDigest.equals(packet.digest()) && findingsDigest.equals(digest(findings))
                && packageDigest.equals(digest(withDigest("")));
    }

    private CodingTaskPackage withDigest(String digest) {
        return new CodingTaskPackage(packageId, schemaVersion, incidentId, investigationId, sourceRevision,
                sourceManifestDigest, artifactDigest, activationEpoch, collectorDigest, findingsDigest, digest,
                readinessStatus, missingEvidence, repairSpecification, evidenceIds, sourceFiles, additionalEvidence,
                currentForms, baselineForms, unchangedSanitizedControls, behavioralScope, editScope, validationProfileDigest, requirementResolutions, parserCompatibility);
    }

    private static boolean hasPinnedLookup(String oldId, java.util.Set<SourceRange> citations,
                                           java.util.Set<EditRange> edits, Map<String, InvestigationEvidence.Entry> files,
                                           Map<String, List<String>> lines) {
        String literal = Pattern.quote("\"#" + oldId + "\"");
        var references = new ArrayList<>(List.of(literal));
        var declarations = new java.util.LinkedHashMap<String, String>();
        for (var citation : citations) {
            var citedLines = lines.get(citation.file());
            if (citedLines == null || citation.first() < 1 || citation.last() > citedLines.size()
                    || citation.last() < citation.first()) continue;
            String excerpt = String.join("\n", citedLines.subList(citation.first() - 1, citation.last()));
            var declaration = Pattern.compile("\\bString\\s+([A-Za-z_$][\\w$]*)\\s*=\\s*" + literal + "\\s*;")
                    .matcher(excerpt);
            String owner = java.nio.file.Path.of(files.get(citation.file()).path()).getFileName().toString()
                    .replaceFirst("[.]java$", "");
            if (declaration.find()) {
                declarations.put(owner, declaration.group(1));
                references.add(Pattern.quote(owner + "." + declaration.group(1)));
            }
        }
        for (var citation : citations) {
            var citedLines = lines.get(citation.file());
            if (citedLines == null || citation.first() < 1 || citation.last() > citedLines.size()) continue;
            String owner = java.nio.file.Path.of(files.get(citation.file()).path()).getFileName().toString()
                    .replaceFirst("[.]java$", "");
            var field = declarations.get(owner);
            if (field == null) continue;
            String excerpt = String.join("\n", citedLines.subList(citation.first() - 1, citation.last()));
            var alias = Pattern.compile("\\bString\\s+([\\w$]+)\\s*=\\s*\"table\"\\s*\\+\\s*"
                    + Pattern.quote(field) + "\\s*;").matcher(excerpt);
            if (alias.find()) references.add(Pattern.quote(owner + "." + alias.group(1)));
        }
        var locator = Pattern.compile("\\.locator\\(\\s*(?:" + String.join("|", references) + ")\\s*\\)");
        return edits.stream().anyMatch(edit -> locator.matcher(String.join("\n",
                lines.get(edit.file()).subList(edit.first() - 1, edit.last()))).find());
    }

    static boolean verifiedIdChange(InvestigationEvidence.Packet packet) {
        var before = verifiedIds(packet, "BASELINE");
        var after = verifiedIds(packet, "SNAPSHOT");
        var removed = before.stream().filter(id -> !after.contains(id)).toList();
        var added = after.stream().filter(id -> !before.contains(id)).toList();
        return removed.size() == 1 && added.size() == 1 && removed.getFirst().getKey().equals(added.getFirst().getKey());
    }

    private static List<Map.Entry<String, String>> verifiedIds(InvestigationEvidence.Packet packet, String kind) {
        return packet.items().stream().filter(item -> kind.equals(item.kind()) && "OK".equals(item.status()))
                .flatMap(item -> item.data().path("selectorTokens").valueStream())
                .filter(token -> "id".equals(token.path("attribute").asText())
                        && "TRUSTED_LITERAL".equals(token.path("provenance").asText()))
                .map(token -> Map.entry(token.path("tag").asText(), token.path("token").asText())).distinct().toList();
    }

    private static boolean reviewedFormShape(List<VerifiedFormEvidence.Form> current,
                                             List<VerifiedFormEvidence.Form> baseline, boolean unchangedControls) {
        if (current.size() != 1 || baseline.size() != 1) return false;
        var before = baseline.getFirst();
        var after = current.getFirst();
        if (before.trustedId() == null || after.trustedId() == null || before.trustedId().equals(after.trustedId())
                || !"post".equalsIgnoreCase(before.method()) || before.action() == null) return false;
        var roles = List.of("button:submit", "input:password", "input:text");
        if (!before.controls().stream().map(control -> control.tag() + ":" + control.type()).sorted().toList().equals(roles))
            return false;
        return unchangedControls || "post".equalsIgnoreCase(after.method()) && before.action().equals(after.action())
                && after.controls().stream().map(control -> control.tag() + ":" + control.type()).sorted().toList().equals(roles);
    }

    private static boolean addDependencies(EditRange target, java.util.Set<SourceRange> selected,
                                           Map<String, InvestigationEvidence.Entry> files, Map<String, List<String>> source,
                                           Map<String, List<JavaSourceUnits.Unit>> units) {
        var lines = source.get(target.file());
        String method = String.join("\n", lines.subList(target.first() - 1, target.last()));
        // Calls to local declarations are included whole, including those reached
        // through a local method reference. Unrelated methods stay outside the task.
        var local = units.get(target.file());
        var pending = new java.util.ArrayDeque<String>();
        var scanned = new java.util.HashSet<String>();
        pending.add(method);
        while (!pending.isEmpty()) {
            String body = pending.removeFirst();
            if (!scanned.add(body)) continue;
            for (var unit : local) {
                if (!unit.method() || !Pattern.compile("(?<![.\\w$])" + Pattern.quote(unit.name()) + "\\s*\\(")
                        .matcher(body).find()) continue;
                if (selected.add(new SourceRange(target.file(), unit.first(), unit.last())))
                    pending.add(String.join("\n", lines.subList(unit.first() - 1, unit.last())));
            }
        }
        var scan = String.join("\n", scanned);
        var names = QUALIFIED.matcher(scan);
        while (names.find()) {
            var parts = names.group().split("\\.");
            var owner = classFile(files, parts[0]);
            if (owner == null) continue;
            var field = units.getOrDefault(owner, List.of()).stream()
                    .filter(unit -> !unit.method() && unit.name().equals(parts[1])).findFirst();
            if (field.isEmpty()) return false;
            selected.add(new SourceRange(owner, field.get().first(), field.get().last()));
        }
        var receivers = new java.util.LinkedHashMap<String, String>();
        for (var receiver = RECEIVER.matcher(method); receiver.find();)
            receivers.put(receiver.group(1), receiver.group(2));
        int bodyStart = method.indexOf('{');
        if (bodyStart >= 0) {
            var parameters = Pattern.compile("\\b([A-Z][\\w$]*)\\s+([\\w$]+)\\s*(?=[,)])")
                    .matcher(method.substring(0, bodyStart));
            while (parameters.find()) receivers.putIfAbsent(parameters.group(2), parameters.group(1));
        }
        for (var receiver : receivers.entrySet()) {
            String owner = classFile(files, receiver.getValue());
            if (owner == null) continue;
            for (String member : List.of("read", "fill")) {
                if (!method.contains(receiver.getKey() + "." + member + "(")) continue;
                var declaration = units.getOrDefault(owner, List.of()).stream()
                        .filter(unit -> unit.method() && unit.name().equals(member)).toList();
                if (declaration.size() != 1) return false;
                var unit = declaration.getFirst();
                selected.add(new SourceRange(owner, unit.first(), unit.last()));
            }
        }
        return true;
    }

    private static String classFile(Map<String, InvestigationEvidence.Entry> files, String name) {
        var matches = files.values().stream().filter(entry -> entry.path().endsWith("/" + name + ".java")).toList();
        return matches.size() == 1 ? matches.getFirst().id() : null;
    }

    private static boolean addCompleteUnits(List<Turn> reads, UUID id, Pin pin, InvestigationEvidence evidence,
                                            InvestigationEvidence.Entry entry, java.util.TreeSet<Integer> pending) {
        while (!pending.isEmpty()) {
            int first = pending.getFirst(), last = first;
            while (last - first < 19 && pending.contains(last + 1)) last++;
            int before = reads.size();
            addRead(reads, id, pin, evidence, entry, first, last, first, last, "WHOLE_SOURCE_UNIT");
            if (reads.size() == before) return false;
            var range = reads.getLast().receipt().sourceRanges().getFirst();
            if (range.first() != first || range.last() < first || range.last() > last) return false;
            // The byte cap can return a prefix of a line window. Continue from
            // the first uncovered line and retain the verified complete unit.
            pending.headSet(range.last(), true).clear();
        }
        return true;
    }

    static CodingTaskPackage decode(String json) {
        var tree = (tools.jackson.databind.node.ObjectNode) FailureEvent.JSON.readTree(json);
        if (tree.path("schemaVersion").asInt() == 1 && !tree.has("behavioralScope")) tree.putNull("behavioralScope");
        if (tree.path("schemaVersion").asInt() < 3) {
            tree.putNull("editScope");
            tree.putNull("validationProfileDigest");
        }
        if (!tree.has("requirementResolutions")) tree.putNull("requirementResolutions");
        if (!tree.has("parserCompatibility")) tree.putNull("parserCompatibility");
        if (tree.path("repairSpecification") instanceof tools.jackson.databind.node.ObjectNode specification
                && !specification.has("negativeContracts")) specification.putNull("negativeContracts");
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
            var receipt = evidence.execute(new InvestigationQueue.Work(pin, new Turn(ticket, 1, action, null)));
            if (!"OK".equals(receipt.status()) || !receipt.data().isObject()) return;
            var data = (tools.jackson.databind.node.ObjectNode) receipt.data();
            data.put("role", role);
            data.put("anchorFirst", anchorFirst);
            data.put("anchorLast", Math.min(anchorLast, receipt.sourceRanges().getFirst().last()));
            data.put("editable", JavaRepairWorkspace.editable(entry));
            reads.add(new Turn(ticket, 0, action,
                    new Receipt("p" + (reads.size() + 1), "OK", data, receipt.sourceRanges())));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static String digest(Object value) {
        JsonNode tree = FailureEvent.JSON.valueToTree(value);
        if (value instanceof CodingTaskPackage task && task.schemaVersion() < 3) {
            var object = (tools.jackson.databind.node.ObjectNode) tree;
            if (task.schemaVersion() == 1) object.remove("behavioralScope");
            object.remove("editScope");
            object.remove("validationProfileDigest");
        }
        JsonNode canonical = InvestigationEvidence.canonical(tree);
        return FailureEvent.digest(FailureEvent.JSON.writeValueAsBytes(canonical));
    }
}
