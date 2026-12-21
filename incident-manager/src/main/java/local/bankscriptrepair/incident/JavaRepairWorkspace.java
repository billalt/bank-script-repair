package local.bankscriptrepair.incident;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import local.bankscriptrepair.hintsdk.ReleaseEvidence;

import static local.bankscriptrepair.incident.InvestigationContract.*;

/** The workspace is an overlay on verified blobs. Its journal contains original-coordinate edits. */
final class JavaRepairWorkspace {
    private static final java.util.regex.Pattern EDITABLE = java.util.regex.Pattern.compile(
            "(?:bank-scripts/[A-Za-z0-9_][-A-Za-z0-9_.]{0,63}/)?src/(?:main|test)/java/.+");
    private static final java.util.regex.Pattern EVIDENCE_ID = java.util.regex.Pattern.compile("(?:r-)?(?:e(?:[1-9]|10)|[cp](?:[1-9]|1[0-6]))");
    private static final int MAX_PATCH_BYTES = 48000;

    record Edit(String file, int first, int last, String evidence, List<String> lines) {}
    enum Disposition { PATCH, ABSTAIN }
    record Submission(Disposition disposition, String summary, List<String> evidence, List<Edit> edits) {
        Submission(Disposition disposition, String summary, List<String> evidence) {
            this(disposition, summary, evidence, List.of());
        }
    }
    record FileChange(String path, String originalSha256, String candidateSha256) {}
    record Candidate(int version, UUID job, UUID investigation, UUID incident, long epoch, ReleaseEvidence.Source source,
                     String summary, List<String> evidence, List<FileChange> files, String diffSha256, String diff,
                     String codingPackageDigest, String applicationDiffSha256, String validationProfileDigest) {
        Candidate(int version, UUID job, UUID investigation, UUID incident, long epoch, ReleaseEvidence.Source source,
                  String summary, List<String> evidence, List<FileChange> files, String diffSha256, String diff,
                  String codingPackageDigest) {
            this(version, job, investigation, incident, epoch, source, summary, evidence, files, diffSha256, diff,
                    codingPackageDigest, null, null);
        }
    }
    static Candidate decodeCandidate(String json) {
        var tree = FailureEvent.JSON.readTree(json);
        if (tree instanceof tools.jackson.databind.node.ObjectNode object) {
            for (String field : List.of("codingPackageDigest", "applicationDiffSha256", "validationProfileDigest"))
                if (!object.has(field)) object.putNull(field);
        }
        return FailureEvent.JSON.treeToValue(tree, Candidate.class);
    }

    private record Change(String path, String original, String proposed, String diff) {}

    static void validateEdit(Edit edit, List<Turn> parent, List<Turn> history, Pin pin, InvestigationEvidence evidence) {
        if (edit.file() == null || edit.lines() == null || edit.first() < 1 || edit.last() < edit.first()
                || edit.last() > 65535 || edit.last() - edit.first() >= 20 || edit.lines().size() > 36
                || edit.lines().stream().anyMatch(line -> line == null || line.length() > 500
                        || line.codePoints().anyMatch(c -> (Character.isISOControl(c) && c != '\t')
                        || c >= 0xD800 && c <= 0xDFFF))) {
            throw new DecisionRejected(Diagnostic.REPAIR_EDIT_INVALID);
        }
        String replacement = String.join("\n", edit.lines());
        if (replacement.contains("ngwi-alias-")) throw new DecisionRejected(Diagnostic.REPAIR_AUTHORIZATION_DENIED);
        if (containsCredential(replacement)) throw new DecisionRejected(Diagnostic.FINDINGS_TEXT_UNSAFE);
        try {
            var entry = evidence.inventory(pin.source()).stream().filter(file -> file.id().equals(edit.file()))
                    .findFirst().orElseThrow(() -> new DecisionRejected(Diagnostic.REPAIR_AUTHORIZATION_DENIED));
            if (!editable(entry)) throw new DecisionRejected(Diagnostic.REPAIR_AUTHORIZATION_DENIED);
            var turn = resolve(edit.evidence(), parent, history);
            if (turn == null || !sourceRead(turn, edit.file(), edit.first(), edit.last()))
                throw new DecisionRejected(Diagnostic.REPAIR_EDIT_INVALID);
            var original = evidence.sourceText(entry);
            if (original.indexOf('\r') >= 0 || original.indexOf('\0') >= 0)
                throw new DecisionRejected(Diagnostic.REPAIR_EDIT_INVALID);
            var current = edits(history);
            add(current, edit);
            var originalLines = original.lines().toList();
            if (edit.last() > originalLines.size()
                    || edit.lines().equals(originalLines.subList(edit.first() - 1, edit.last())))
                throw new DecisionRejected(Diagnostic.REPAIR_EDIT_INVALID);
            if (current.get(edit.file()).values().stream()
                    .mapToInt(change -> change.last() - change.first() + 1 - change.lines().size()).sum() >= originalLines.size())
                throw new DecisionRejected(Diagnostic.REPAIR_EDIT_INVALID);
        } catch (IOException | IllegalArgumentException error) {
            throw new DecisionRejected(Diagnostic.REPAIR_EDIT_INVALID);
        }
    }

    static Candidate submission(Submission submission, UUID job, UUID investigation, Pin pin, List<Turn> parent,
                                List<Turn> history, InvestigationEvidence evidence, CodingTaskPackage task) {
        if (submission.summary() != null && containsCredential(submission.summary()))
            throw new DecisionRejected(Diagnostic.FINDINGS_TEXT_UNSAFE);
        try {
            text(submission.summary(), 400);
        } catch (org.springframework.web.server.ResponseStatusException invalid) {
            throw new DecisionRejected(Diagnostic.REPAIR_SUBMISSION_INVALID);
        }
        if (submission.disposition() == null || submission.evidence() == null || submission.evidence().size() > 8
                || submission.evidence().stream().anyMatch(id -> resolve(id, parent, history) == null)
                || submission.evidence().stream().distinct().count() != submission.evidence().size())
            throw new DecisionRejected(Diagnostic.REPAIR_SUBMISSION_INVALID);
        if (submission.disposition() == Disposition.ABSTAIN) return null;

        if (submission.evidence().stream().map(id -> resolve(id, parent, history)).noneMatch(t ->
                switch (t.action().tool()) {
                    case SNAPSHOT, COMPARE, RUN_EVIDENCE -> true;
                    default -> false;
                })) throw new DecisionRejected(Diagnostic.REPAIR_SUBMISSION_INVALID);

        try {
            var staged = edits(history);
            if (submission.edits() != null) for (var edit : submission.edits()) {
                if (task.sourceFiles().stream().noneMatch(file -> file.id().equals(edit.file()) && file.editable()))
                    throw new DecisionRejected(Diagnostic.REPAIR_AUTHORIZATION_DENIED);
                if (task.schemaVersion() >= 3 && task.editScope().stream().noneMatch(range ->
                        range.file().equals(edit.file()) && range.first() <= edit.first() && range.last() >= edit.last()
                        && task.sourceFiles().stream().anyMatch(file -> file.id().equals(range.file())
                            && file.digest().equals(range.digest()) && file.path().contains("src/main/java/"))))
                    throw new DecisionRejected(Diagnostic.REPAIR_AUTHORIZATION_DENIED);
                validateEdit(edit, parent, history, pin, evidence);
                add(staged, edit);
            }
            if (task.schemaVersion() >= 3 && !edits(history).isEmpty())
                throw new DecisionRejected(Diagnostic.REPAIR_AUTHORIZATION_DENIED);
            List<Change> files = new ArrayList<>();
            var references = new java.util.LinkedHashSet<>(submission.evidence());
            boolean mainChanged = false;
            for (var entry : evidence.inventory(pin.source())) {
                var changes = staged.get(entry.id());
                if (changes == null) continue;
                if (!editable(entry)) throw new DecisionRejected(Diagnostic.REPAIR_AUTHORIZATION_DENIED);
                String original = evidence.sourceText(entry);
                if (task.sourceFiles().stream().noneMatch(file -> file.id().equals(entry.id()) && file.editable()
                        && file.digest().equals(entry.digest()))) throw new DecisionRejected(Diagnostic.REPAIR_AUTHORIZATION_DENIED);
                var file = change(entry.path(), original, List.copyOf(changes.values()));
                if (original.equals(file.proposed())) continue;
                if (containsCredential(file.proposed())) throw new DecisionRejected(Diagnostic.FINDINGS_TEXT_UNSAFE);
                changes.values().forEach(edit -> references.add(edit.evidence()));
                files.add(file);
                mainChanged |= entry.path().contains("src/main/java/");
            }
            String applicationDiff = String.join("", files.stream().map(Change::diff).toList());
            String diff = applicationDiff;
            var changes = new ArrayList<>(files.stream().map(file -> new FileChange(file.path(), digest(file.original()),
                    digest(file.proposed()))).toList());
            if (task.validationProfileDigest() != null) {
                var binding = evidence.reviewedValidation(pin);
                if (!binding.digest().equals(task.validationProfileDigest()))
                    throw new DecisionRejected(Diagnostic.REPAIR_SUBMISSION_INVALID);
                if (!binding.contract().diff().isEmpty()) {
                    changes.add(binding.contract().file());
                    diff += binding.contract().diff();
                }
            }
            if (!mainChanged || bytes(diff).length > MAX_PATCH_BYTES)
                throw new DecisionRejected(Diagnostic.REPAIR_SUBMISSION_INVALID);
            var candidate = new Candidate(VERSION, job, investigation, pin.incident(), pin.epoch(), pin.source(),
                    submission.summary(), List.copyOf(references), List.copyOf(changes), digest(diff), diff,
                    task.packageDigest(), task.schemaVersion() >= 3 ? digest(applicationDiff) : null,
                    task.validationProfileDigest());
            if (FailureEvent.JSON.writeValueAsBytes(candidate).length > 61000)
                throw new DecisionRejected(Diagnostic.REPAIR_SUBMISSION_INVALID);
            return candidate;
        } catch (IOException | IllegalArgumentException error) {
            throw new DecisionRejected(Diagnostic.REPAIR_SUBMISSION_INVALID);
        }
    }

    static Receipt receipt(String id, Action action) {
        Object data = action.tool() == Tool.EDIT_SOURCE
                ? Map.of("staged", true) : Map.of("accepted", true);
        return new Receipt(id, "OK", FailureEvent.JSON.valueToTree(data), List.of());
    }

    static boolean editable(InvestigationEvidence.Entry entry) {
        return entry.editable() && !entry.sdk() && EDITABLE.matcher(entry.path()).matches()
                && !entry.path().startsWith("bank-scripts/bank-script-api/");
    }

    private static Turn resolve(String id, List<Turn> parent, List<Turn> history) {
        if (id == null || !EVIDENCE_ID.matcher(id).matches()) return null;
        boolean repair = id.startsWith("r-");
        String receiptId = repair ? id.substring(2) : id;
        return (repair ? history : parent).stream().filter(turn -> turn.receipt() != null
                && "OK".equals(turn.receipt().status()) && turn.receipt().id().equals(receiptId)
                && switch (turn.action().tool()) {
                    case EDIT_SOURCE, SUBMIT_PATCH, SUBMIT_FINDINGS, REQUEST_EVIDENCE -> false;
                    default -> true;
                }).findFirst().orElse(null);
    }

    private static boolean sourceRead(Turn turn, String file, int first, int last) {
        if (turn.action().tool() == Tool.READ_SOURCE || turn.action().tool() == Tool.READ_SDK)
            return turn.receipt().sourceRanges().stream().anyMatch(span -> span.file().equals(file)
                    && span.first() <= first && span.last() >= last);
        if (turn.action().tool() != Tool.REQUEST_REPAIR_EVIDENCE) return false;
        return turn.receipt().data().path("results").valueStream().anyMatch(result ->
                ("READ_SOURCE".equals(result.path("tool").asText()) || "READ_SDK".equals(result.path("tool").asText()))
                        && "OK".equals(result.path("status").asText())
                        && result.path("sourceRanges").valueStream().anyMatch(span -> span.path("file").asText().equals(file)
                        && span.path("first").asInt() <= first && span.path("last").asInt() >= last));
    }

    private static Map<String, TreeMap<Integer, Edit>> edits(List<Turn> history) {
        Map<String, TreeMap<Integer, Edit>> result = new LinkedHashMap<>();
        for (var turn : history) {
            if (turn.action().tool() == Tool.EDIT_SOURCE && turn.receipt() != null && "OK".equals(turn.receipt().status()))
                add(result, turn.action().args(Edit.class));
        }
        return result;
    }

    private static void add(Map<String, TreeMap<Integer, Edit>> workspace, Edit edit) {
        var file = workspace.computeIfAbsent(edit.file(), ignored -> new TreeMap<>());
        var before = file.floorEntry(edit.first());
        var after = file.higherEntry(edit.first());
        if ((before != null && before.getValue().last() >= edit.first()
                && !(before.getKey() == edit.first() && before.getValue().last() == edit.last()))
                || (after != null && after.getKey() <= edit.last()))
            throw new DecisionRejected(Diagnostic.REPAIR_EDIT_INVALID);
        file.put(edit.first(), edit);
    }

    private static Change change(String path, String original, List<Edit> edits) {
        var old = original.lines().toList();
        var updated = new ArrayList<String>();
        int offset = 0;
        for (var edit : edits) {
            updated.addAll(old.subList(offset, edit.first() - 1));
            updated.addAll(edit.lines());
            offset = edit.last();
        }
        updated.addAll(old.subList(offset, old.size()));
        boolean finalLf = original.endsWith("\n");
        var diff = new StringBuilder("--- a/").append(path).append("\n+++ b/").append(path).append('\n');
        int delta = 0;
        for (int i = 0; i < edits.size();) {
            var first = edits.get(i);
            int start = Math.max(0, first.first() - 4);
            int end = Math.min(old.size(), first.last() + 3);
            int j = i + 1;
            while (j < edits.size() && edits.get(j).first() - 4 <= end) {
                end = Math.min(old.size(), edits.get(j).last() + 3);
                j++;
            }
            int changeInSize = edits.subList(i, j).stream()
                    .mapToInt(edit -> edit.lines().size() - (edit.last() - edit.first() + 1)).sum();
            int newStart = start + delta;
            int newCount = end - start + changeInSize;
            diff.append("@@ -").append(start + 1).append(',').append(end - start)
                    .append(" +").append(newCount == 0 ? newStart : newStart + 1).append(',').append(newCount)
                    .append(" @@\n");
            int oldIndex = start;
            int newIndex = newStart;
            for (; i < j; i++) {
                var edit = edits.get(i);
                while (oldIndex < edit.first() - 1) {
                    context(diff, old, updated, oldIndex++, newIndex++, finalLf);
                }
                while (oldIndex < edit.last()) append(diff, '-', old, oldIndex++, finalLf);
                for (int line = 0; line < edit.lines().size(); line++) append(diff, '+', updated, newIndex++, finalLf);
            }
            while (oldIndex < end) context(diff, old, updated, oldIndex++, newIndex++, finalLf);
            delta += changeInSize;
        }
        return new Change(path, original, String.join("\n", updated) + (finalLf ? "\n" : ""), diff.toString());
    }

    private static void context(StringBuilder diff, List<String> old, List<String> updated,
                                int oldIndex, int newIndex, boolean finalLf) {
        if (finalLf || (oldIndex == old.size() - 1) == (newIndex == updated.size() - 1)) {
            append(diff, ' ', old, oldIndex, finalLf);
        } else {
            append(diff, '-', old, oldIndex, finalLf);
            append(diff, '+', updated, newIndex, finalLf);
        }
    }

    private static void append(StringBuilder diff, char marker, List<String> lines, int index, boolean finalLf) {
        diff.append(marker).append(lines.get(index)).append('\n');
        if (!finalLf && index == lines.size() - 1) diff.append("\\ No newline at end of file\n");
    }

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
    private static String digest(String text) { return ReleaseEvidence.sha256(bytes(text)); }

    private JavaRepairWorkspace() {}
}
