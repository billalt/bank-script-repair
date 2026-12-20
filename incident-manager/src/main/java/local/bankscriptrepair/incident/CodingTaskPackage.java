package local.bankscriptrepair.incident;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

import static local.bankscriptrepair.incident.InvestigationContract.*;

record CodingTaskPackage(UUID packageId, int schemaVersion, UUID incidentId, UUID investigationId,
                         String sourceRevision, String sourceManifestDigest, String artifactDigest, long activationEpoch,
                         String collectorDigest, String findingsDigest, String packageDigest, String readinessStatus,
                         List<String> missingEvidence, Specification repairSpecification, List<String> evidenceIds,
                         List<InvestigationEvidence.SourceFile> sourceFiles, List<Turn> additionalEvidence,
                         List<VerifiedFormEvidence.Form> currentForms, List<VerifiedFormEvidence.Form> baselineForms,
                         boolean unchangedSanitizedControls) {
    private static final int MAX_ADDITIONAL_READS = 16;

    record Specification(String operation, String failureClassification, List<String> affectedTests,
                         List<String> preservedBehavior, List<String> positiveTests, List<String> negativeTests) {}

    static CodingTaskPackage prepare(UUID investigation, Pin pin, Findings findings, InvestigationEvidence.Packet packet,
                                     List<Turn> parent, InvestigationEvidence evidence) {
        var missing = new LinkedHashSet<String>();
        var verifiedSource = new java.util.LinkedHashMap<String, InvestigationEvidence.Entry>();
        try {
            for (var entry : evidence.inventory(pin.source())) {
                try {
                    evidence.sourceText(entry);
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

        var preserved = findings.plan().stream().map(RepairStep::preserve).filter(java.util.Objects::nonNull).toList();
        var negativeTests = findings.plan().stream().map(RepairStep::negativeTest).filter(java.util.Objects::nonNull).toList();
        var specification = new Specification(pin.anchor().operation().name(),
                pin.classification() == null ? "UNKNOWN" : pin.classification().reason().name(), List.copyOf(tests),
                preserved.isEmpty() ? List.of("Preserve unaffected behavior and authorization.") : preserved,
                findings.plan().stream().map(RepairStep::test).toList(),
                negativeTests.isEmpty() ? List.of("Verify the relevant rejection path and reject ambiguity.") : negativeTests);
        var files = verifiedSource.values().stream().map(entry -> new InvestigationEvidence.SourceFile(entry.id(),
                entry.path(), entry.sdk(), JavaRepairWorkspace.editable(entry), entry.digest())).toList();
        var unsigned = new CodingTaskPackage(id, 1, pin.incident(), investigation, pin.source().commit(),
                pin.source().manifestSha256(), pin.source().bundleDigest(), pin.epoch(), packet.digest(), digest(findings), "",
                missing.isEmpty() ? "READY" : "BLOCKED", List.copyOf(missing), specification,
                parent.stream().map(turn -> turn.receipt().id()).toList(), files, List.copyOf(reads), currentForms, baselineForms, forms.unchangedSanitizedControls());
        if (FailureEvent.JSON.writeValueAsBytes(unsigned).length > 48_000) {
            // Keep the pin and the reason for blocking. The collector and parent receipts remain independently durable.
            missing.add("PACKAGE_TRANSPORT_LIMIT");
            unsigned = new CodingTaskPackage(id, 1, pin.incident(), investigation, pin.source().commit(),
                    pin.source().manifestSha256(), pin.source().bundleDigest(), pin.epoch(), packet.digest(), digest(findings), "",
                    "BLOCKED", List.copyOf(missing), specification, unsigned.evidenceIds(), files, List.of(),
                    List.of(), List.of(), false);
        }
        return unsigned.withDigest(digest(unsigned));
    }

    boolean verifies(UUID investigation, Pin pin, Findings findings, InvestigationEvidence.Packet packet) {
        return schemaVersion == 1 && investigationId.equals(investigation) && incidentId.equals(pin.incident())
                && sourceRevision.equals(pin.source().commit()) && sourceManifestDigest.equals(pin.source().manifestSha256())
                && artifactDigest.equals(pin.source().bundleDigest()) && activationEpoch == pin.epoch()
                && collectorDigest.equals(packet.digest()) && findingsDigest.equals(digest(findings))
                && packageDigest.equals(digest(withDigest("")));
    }

    private CodingTaskPackage withDigest(String digest) {
        return new CodingTaskPackage(packageId, schemaVersion, incidentId, investigationId, sourceRevision,
                sourceManifestDigest, artifactDigest, activationEpoch, collectorDigest, findingsDigest, digest,
                readinessStatus, missingEvidence, repairSpecification, evidenceIds, sourceFiles, additionalEvidence,
                currentForms, baselineForms, unchangedSanitizedControls);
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
        JsonNode canonical = InvestigationEvidence.canonical(FailureEvent.JSON.valueToTree(value));
        return FailureEvent.digest(FailureEvent.JSON.writeValueAsBytes(canonical));
    }
}
