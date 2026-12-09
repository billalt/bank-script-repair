package local.bankscriptrepair.incident;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import local.bankscriptrepair.hintsdk.FailureContext;
import tools.jackson.databind.JsonNode;

import static local.bankscriptrepair.incident.InvestigationContract.*;

/** Checks whether the recorded evidence reveals an actionable lead that is still unexamined. */
final class InvestigationReview {
    private record Document(String operation, String page, String frame, int number) {}
    private record SourceLead(String file, int line) {}

    static void requireReviewed(FailureContext context, Disposition disposition, List<Turn> history, int step) {
        // An abstention must remain available when there is no room for a read followed by another submission.
        if (disposition == Disposition.ABSTAIN && step > MAX_TURNS - 2) return;
        if (context != null && switch (context.category()) {
            case AUTHENTICATION, INFRASTRUCTURE, NETWORK -> true;
            default -> false;
        }) return;

        var completed = history.stream().filter(t -> t.receipt() != null).toList();
        if (completed.stream().noneMatch(InvestigationReview::attemptedRuntime)) {
            throw new DecisionRejected(Diagnostic.INVESTIGATION_RUNTIME_PENDING);
        }
        var runs = completed.stream().filter(t -> t.action().tool() == Tool.RUN_EVIDENCE && ok(t)).toList();
        if (hasCapturedMiss(runs) && completed.stream().noneMatch(InvestigationReview::attemptedCurrentCapture)) {
            throw new DecisionRejected(Diagnostic.INVESTIGATION_CAPTURE_PENDING);
        }
        if (sourceLeads(runs).stream().anyMatch(lead -> completed.stream().noneMatch(t -> addressed(t, lead)))) {
            throw new DecisionRejected(Diagnostic.INVESTIGATION_SOURCE_PENDING);
        }
    }

    private static boolean attemptedRuntime(Turn turn) {
        return switch (turn.action().tool()) {
            case RUN_EVIDENCE, OBSERVATIONS, COMPARE -> !"OUT_OF_RANGE".equals(turn.receipt().status());
            case SNAPSHOT -> attemptedCurrentCapture(turn);
            default -> false;
        };
    }

    private static boolean attemptedCurrentCapture(Turn turn) {
        if (turn.action().tool() != Tool.SNAPSHOT) return false;
        var args = turn.action().args(Snapshot.class);
        return args.offset() == 0 && (args.id().equals("anchor") || args.id().startsWith("run-") && ok(turn))
                && !"OUT_OF_RANGE".equals(turn.receipt().status());
    }

    private static boolean hasCapturedMiss(List<Turn> runs) {
        Set<Document> missing = new HashSet<>();
        Set<Document> captured = new HashSet<>();
        for (var run : runs) {
            for (var event : run.receipt().data().path("events")) {
                var document = new Document(event.path("operation").asText(), event.path("pageRole").asText(),
                        event.path("frameRole").asText(), event.path("document").asInt(-1));
                String kind = event.path("kind").asText();
                if ("MATCH_COUNT".equals(kind) && event.path("count").asInt(-1) == 0) missing.add(document);
                if ("CAPTURED".equals(kind)) captured.add(document);
            }
        }
        return missing.stream().anyMatch(captured::contains);
    }

    private static Set<SourceLead> sourceLeads(List<Turn> runs) {
        Set<SourceLead> leads = new HashSet<>();
        for (var run : runs) {
            var data = run.receipt().data();
            var scripts = new ArrayList<String>();
            for (var file : data.path("sourceFiles")) {
                if (!file.path("sdk").asBoolean()) scripts.add(file.path("id").asText());
            }
            // A frame has no file identity. Resolve it directly only when the inventory is unambiguous.
            if (scripts.size() != 1) continue;
            for (JsonNode frame : data.path("failureFrames")) {
                if ("SCRIPT_ENTRY".equals(frame.path("site").asText())) {
                    leads.add(new SourceLead(scripts.getFirst(), frame.path("line").asInt()));
                    break;
                }
            }
        }
        return leads;
    }

    private static boolean addressed(Turn turn, SourceLead lead) {
        if (turn.action().tool() != Tool.READ_SOURCE) return false;
        var read = turn.action().args(Read.class);
        if (!read.file().equals(lead.file()) || read.first() > lead.line() || read.last() < lead.line()) return false;
        if (!ok(turn)) return true;
        return turn.receipt().sourceRanges().stream()
                .anyMatch(range -> range.file().equals(lead.file()) && range.first() <= lead.line() && range.last() >= lead.line());
    }

    private static boolean ok(Turn turn) {
        return "OK".equals(turn.receipt().status());
    }

    private InvestigationReview() {}
}
