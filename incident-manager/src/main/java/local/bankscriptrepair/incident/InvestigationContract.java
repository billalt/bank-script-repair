package local.bankscriptrepair.incident;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import local.bankscriptrepair.hintsdk.FailureContext;
import local.bankscriptrepair.hintsdk.ReleaseEvidence;
import tools.jackson.databind.JsonNode;

final class InvestigationContract {
    static final int VERSION = 1;
    static final int MAX_TURNS = 10;
    static final int MAX_CORRECTIONS = 2;
    static final int INPUT_CAP = 16000;
    static final int OUTPUT_CAP = 1600;

    static final int MAX_REPAIR_READS = 3;
    static final int TOOL_RECEIPT_BYTES = 6_500;
    // Three complete child receipts, repeated citation ranges, and the validated request envelope.
    static final int ADVANCE_RESPONSE_BYTES = 24_576;
    // A coding claim can contain two histories (coding and parent), two collector
    // packets, the source catalog, and the package manifest.
    static final int CLAIM_RESPONSE_BYTES = 2 * MAX_TURNS * (8_192 + ADVANCE_RESPONSE_BYTES + 256) + 131_072;

    static boolean retryableInvestigationAttempt(String state, String reason, int turns, boolean settled,
                                                  boolean providerReady) {
        if ("EXPIRED".equals(state) || "ABSTAINED".equals(state)) return true;
        if (!"BLOCKED".equals(state) || !settled) return false;
        return switch (reason == null ? "" : reason) {
            case "CONTEXT_LIMIT", "BUDGET_LIMIT", "RATE_LIMIT", "CONCURRENCY_LIMIT" -> true;
            // Provider failures need an explicit operator readiness assertion. This
            // also handles historical generic diagnostics whose HTTP status was not
            // retained; the missing status is surfaced to the operator, never guessed.
            case "PROVIDER_FAILED" -> turns > 0 && providerReady;
            // Before specific stop reasons were persisted, a context-fit failure
            // was stored as WORKER_LIMIT. It is safe to retry only below the
            // unchanged turn cap and when every recorded send has settled.
            case "WORKER_LIMIT" -> turns < MAX_TURNS;
            default -> false;
        };
    }

    static boolean retryableCodingAttempt(String state, String reason, int turns, boolean settled,
                                          boolean providerReady, boolean legacyRepairDiagnostic) {
        if (!settled || turns > MAX_TURNS) return false;
        if ("ABSTAINED".equals(state) || "EXPIRED".equals(state)) return true;
        if (!"BLOCKED".equals(state)) return false;
        return switch (reason == null ? "" : reason) {
            case "CONTEXT_LIMIT", "TURN_LIMIT", "CORRECTION_EXHAUSTED" -> true;
            case "WORKER_LIMIT" -> turns < MAX_TURNS;
            case "INVALID_OUTPUT" -> turns > 0 && providerReady && legacyRepairDiagnostic;
            case "PROVIDER_FAILED", "RETRYABLE" -> turns > 0 && providerReady;
            case "BUDGET_LIMIT", "CODING_EVIDENCE_MISSING", "INVALID_RESTORED_STATE" -> providerReady;
            default -> false;
        };
    }

    static int reservationMicro(String model) {
        return switch (model) {
            case "gpt-5.4-mini" -> INPUT_CAP + OUTPUT_CAP * 5;
            // Budget the default 30-minute cache-write tariff for every input token.
            case "gpt-6.2-sol" -> INPUT_CAP * 5 / 2 + OUTPUT_CAP * 10;
            default -> throw new IllegalArgumentException("Unsupported investigation model");
        };
    }

    static int reservationMicro(String model, boolean offline) {
        return offline ? 0 : reservationMicro(model);
    }

    enum Tool {
        INCIDENT, RUN_EVIDENCE, OBSERVATIONS, SNAPSHOT, COMPARE, SEARCH_SOURCE, RESOLVE_SOURCE, READ_SOURCE, READ_SDK, RECALL_EVIDENCE,
        REQUEST_EVIDENCE, REQUEST_REPAIR_EVIDENCE, SUBMIT_FINDINGS, EDIT_SOURCE, SUBMIT_PATCH
    }
    enum RequestKind { RUN_OBSERVATIONS, BASELINE, SOURCE, BEHAVIORAL_ORACLE }
    enum Disposition { FINDINGS, ABSTAIN }
    enum StopReason { CONTEXT_LIMIT, TURN_LIMIT, CORRECTION_EXHAUSTED, BUDGET_LIMIT, RATE_LIMIT,
        CONCURRENCY_LIMIT, PROVIDER_SCHEMA_INVALID, INVALID_RESTORED_STATE }
    enum ModelOutcome { SUCCESS, RETRYABLE, REFUSAL, INVALID_OUTPUT, PROVIDER_FAILED }
    enum Diagnostic {
        PROVIDER_MODEL, PROVIDER_CONNECTION, PROVIDER_HTTP_RETRYABLE, PROVIDER_HTTP_TERMINAL,
        PROVIDER_PROTOCOL, PROVIDER_TIMEOUT, PROVIDER_REFUSAL, PROVIDER_RESPONSE_STATE,
        PROVIDER_AUTHENTICATION, PROVIDER_PERMISSION, PROVIDER_INVALID_REQUEST, PROVIDER_RATE_LIMIT,
        PROVIDER_UNAVAILABLE, PROVIDER_RESPONSE_PARSE,
        OFFLINE_SCENARIO_UNSUPPORTED, OFFLINE_FIXTURE_FAILURE,
        OUTPUT_TOKEN_LIMIT, OUTPUT_CONTENT_FILTER, OUTPUT_INCOMPLETE, OUTPUT_USAGE_MISSING,
        OUTPUT_USAGE_INVALID, OUTPUT_NO_FINAL, OUTPUT_AMBIGUOUS_FINAL, OUTPUT_SIZE_LIMIT,
        OUTPUT_JSON_INVALID, OUTPUT_SCHEMA_INVALID, TOOL_DECISION_INVALID, FINDINGS_INVALID,
        FINDINGS_DISPOSITION_INVALID, FINDINGS_REFERENCE_INVALID, FINDINGS_RUNTIME_REQUIRED,
        FINDINGS_TEXT_INVALID, FINDINGS_TEXT_UNSAFE, DECISION_REJECTED,
        INVESTIGATION_RUNTIME_PENDING, INVESTIGATION_CAPTURE_PENDING, INVESTIGATION_SOURCE_PENDING,
        INVESTIGATION_DUPLICATE_REQUEST, REPAIR_DUPLICATE_REQUEST,
        REPAIR_EDIT_INVALID, REPAIR_SUBMISSION_INVALID, REPAIR_EVIDENCE_ARGUMENT_INVALID, REPAIR_AUTHORIZATION_DENIED;

        boolean correctable() {
            return switch (this) {
                case OUTPUT_JSON_INVALID, OUTPUT_SCHEMA_INVALID, OUTPUT_SIZE_LIMIT,
                        OUTPUT_NO_FINAL, OUTPUT_AMBIGUOUS_FINAL, OUTPUT_TOKEN_LIMIT,
                        REPAIR_EDIT_INVALID, REPAIR_SUBMISSION_INVALID, REPAIR_EVIDENCE_ARGUMENT_INVALID,
                        FINDINGS_INVALID, FINDINGS_DISPOSITION_INVALID, FINDINGS_REFERENCE_INVALID,
                        FINDINGS_RUNTIME_REQUIRED, FINDINGS_TEXT_INVALID, INVESTIGATION_RUNTIME_PENDING,
                        INVESTIGATION_CAPTURE_PENDING, INVESTIGATION_SOURCE_PENDING,
                        INVESTIGATION_DUPLICATE_REQUEST, REPAIR_DUPLICATE_REQUEST -> true;
                default -> false;
            };
        }
    }
    static final class DecisionRejected extends ResponseStatusException {
        final Diagnostic diagnostic;

        DecisionRejected(Diagnostic diagnostic) {
            super(HttpStatus.UNPROCESSABLE_ENTITY);
            this.diagnostic = diagnostic;
        }
    }
    record Pin(int version, UUID incident, long epoch, EvidenceReference anchor, EvidenceReference baseline,
               FailureContext classification, ReleaseEvidence.Source source) {}
    record Lease(UUID key, long fence) {}
    record Claim(int version, UUID job, Lease lease, String model, int lastStep, List<Turn> turns,
                 Correction correction, InvestigationEvidence.Packet collectedEvidence) {}
    record RepairClaim(Claim claim, RepairContext repair) {}
    record RepairContext(UUID investigation, Findings findings, List<Turn> evidence,
                         InvestigationEvidence.Packet collectedEvidence,
                         List<InvestigationEvidence.SourceFile> sourceFiles, CodingTaskPackage taskPackage) {}
    record Correction(Diagnostic diagnostic, int remainingAttempts) {}
    record Rejection(Diagnostic diagnostic, Correction correction) {}
    record Ticket(UUID ticket, int step, int inputCap, int outputCap) {}
    record Turn(UUID ticket, int step, Action action, Receipt receipt) {}
    static final class Decision {
        private UUID ticket;
        private ModelOutcome outcome;
        private Action action;
        private Integer inputUsed;
        private Integer outputUsed;
        private Diagnostic diagnostic;
        private Integer providerStatus;

        public Decision() {}

        Decision(UUID ticket, ModelOutcome outcome, Action action, Integer inputUsed, Integer outputUsed,
                 Diagnostic diagnostic) {
            this(ticket, outcome, action, inputUsed, outputUsed, diagnostic, null);
        }

        Decision(UUID ticket, ModelOutcome outcome, Action action, Integer inputUsed, Integer outputUsed,
                 Diagnostic diagnostic, Integer providerStatus) {
            this.ticket = ticket;
            this.outcome = outcome;
            this.action = action;
            this.inputUsed = inputUsed;
            this.outputUsed = outputUsed;
            this.diagnostic = diagnostic;
            this.providerStatus = providerStatus;
        }

        UUID ticket() { return ticket; }
        ModelOutcome outcome() { return outcome; }
        Action action() { return action; }
        Integer inputUsed() { return inputUsed; }
        Integer outputUsed() { return outputUsed; }
        Diagnostic diagnostic() { return diagnostic; }
        Integer providerStatus() { return providerStatus; }
        public UUID getTicket() { return ticket; }
        public void setTicket(UUID value) { ticket = value; }
        public ModelOutcome getOutcome() { return outcome; }
        public void setOutcome(ModelOutcome value) { outcome = value; }
        public Action getAction() { return action; }
        public void setAction(Action value) { action = value; }
        public Integer getInputUsed() { return inputUsed; }
        public void setInputUsed(Integer value) { inputUsed = value; }
        public Integer getOutputUsed() { return outputUsed; }
        public void setOutputUsed(Integer value) { outputUsed = value; }
        public Diagnostic getDiagnostic() { return diagnostic; }
        public void setDiagnostic(Diagnostic value) { diagnostic = value; }
        public Integer getProviderStatus() { return providerStatus; }
        public void setProviderStatus(Integer value) { providerStatus = value; }
    }
    record Receipt(String id, String status, JsonNode data, List<SourceRange> sourceRanges) {}
    record Empty() {}
    record Advance(UUID ticket) {}
    record Page(int offset) {}
    record Snapshot(String id, int offset) {}
    record Search(String text, int offset) {}
    record Resolve(String symbol, String fromFile) {}
    record Read(String file, int first, int last) {}
    record EvidenceRecall(String evidence) {}
    record RepairReadRequest(Tool tool, JsonNode arguments) {
        void validate() {
            require(tool != null);
            if (tool != Tool.READ_SOURCE && tool != Tool.READ_SDK && tool != Tool.SEARCH_SOURCE
                    && tool != Tool.RESOLVE_SOURCE && tool != Tool.SNAPSHOT && tool != Tool.COMPARE)
                throw new DecisionRejected(Diagnostic.REPAIR_AUTHORIZATION_DENIED);
            new Action(tool, arguments).validate();
        }
    }
    record RepairEvidenceRequest(String question, List<RepairReadRequest> requests) {}

    static boolean sourceRead(Tool tool) {
        return tool == Tool.READ_SOURCE || tool == Tool.READ_SDK;
    }

    static boolean repeatedSuccessfulRepairRequest(RepairReadRequest requested, List<Turn> history) {
        if (sourceRead(requested.tool())) {
            var range = new Action(requested.tool(), requested.arguments()).args(Read.class);
            for (var turn : history) {
                var receipt = turn.receipt();
                if (receipt == null || !"OK".equals(receipt.status())) continue;
                if (turn.action().tool() == requested.tool() && receipt.sourceRanges().stream().anyMatch(span ->
                        span.file().equals(range.file()) && span.first() <= range.last() && span.last() >= range.first()))
                    return true;
                if (turn.action().tool() != Tool.REQUEST_REPAIR_EVIDENCE) continue;
                for (var result : receipt.data().path("results")) {
                    if (!requested.tool().name().equals(result.path("tool").asText())
                            || !"OK".equals(result.path("status").asText())) continue;
                    for (var span : result.path("sourceRanges"))
                        if (range.file().equals(span.path("file").asText())
                                && span.path("first").asInt() <= range.last() && span.path("last").asInt() >= range.first())
                            return true;
                }
            }
            return false;
        }
        for (var turn : history) {
            if (turn.action() == null || turn.action().tool() != Tool.REQUEST_REPAIR_EVIDENCE
                    || turn.receipt() == null || !"OK".equals(turn.receipt().status())) continue;
            for (var result : turn.receipt().data().path("results"))
                if (requested.tool().name().equals(result.path("tool").asText())
                        && requested.arguments().equals(result.path("arguments"))
                        && "OK".equals(result.path("status").asText())) return true;
        }
        return false;
    }
    record Request(RequestKind kind, String question) {}
    record SourceRange(String file, int first, int last) {}
    record SourceCitation(String evidence, String file, int first, int last) {}
    record Fact(String statement, List<String> evidence) {}
    record Hypothesis(String cause, String impact, List<String> evidence, List<String> counterEvidence,
                      List<SourceCitation> source) {}
    record RepairStep(String change, String test, List<SourceCitation> source, String preserve, String negativeTest) {
        RepairStep(String change, String test, List<SourceCitation> source) {
            this(change, test, source, null, null);
        }
    }
    record Findings(Disposition disposition, List<Fact> facts, List<Hypothesis> hypotheses,
                    List<String> unresolved, List<RepairStep> plan,
                    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    List<RepairRequirements.Question> requirements) {
        Findings(Disposition disposition, List<Fact> facts, List<Hypothesis> hypotheses,
                 List<String> unresolved, List<RepairStep> plan) {
            this(disposition, facts, hypotheses, unresolved, plan, null);
        }
    }
    record Action(Tool tool, JsonNode arguments) {
        void validate() {
            require(tool != null && arguments != null && arguments.isObject());
            switch (tool) {
                case INCIDENT, OBSERVATIONS, COMPARE -> args(Empty.class);
                case RUN_EVIDENCE -> require(args(Page.class).offset() >= 0 && args(Page.class).offset() < 64);
                case SNAPSHOT -> {
                    var a = args(Snapshot.class);
                    require(a.id() != null && a.id().matches("(?:anchor|baseline|run-(?:[0-9]|1[0-5]))")
                            && a.offset() >= 0 && a.offset() < 131072);
                }
                case SEARCH_SOURCE -> {
                    var a = args(Search.class);
                    require(a.offset() >= 0 && a.offset() < 128);
                    text(a.text(), 100);
                }
                case RESOLVE_SOURCE -> {
                    var a = args(Resolve.class);
                    require(a.symbol() != null && a.symbol().matches("[A-Za-z_$][A-Za-z0-9_$]*(?:\\.[A-Za-z_$][A-Za-z0-9_$]*){0,3}")
                            && a.symbol().length() <= 100
                            && (a.fromFile() == null || a.fromFile().matches("f(?:[0-9]|[12][0-9]|3[01])")));
                }
                case READ_SOURCE, READ_SDK -> {
                    var a = args(Read.class);
                    require(a.file() != null && a.file().matches("f(?:[0-9]|[12][0-9]|3[01])") && a.first() >= 1
                            && a.last() >= a.first() && a.last() <= 65535 && a.last() - a.first() < 20);
                }
                case RECALL_EVIDENCE -> require(args(EvidenceRecall.class).evidence() != null
                        && args(EvidenceRecall.class).evidence().matches("(?:r-)?e(?:[1-9]|10)"));
                case REQUEST_EVIDENCE -> {
                    var a = args(Request.class);
                    require(a.kind() != null);
                    text(a.question(), 320);
                }
                case REQUEST_REPAIR_EVIDENCE -> {
                    var batch = args(RepairEvidenceRequest.class);
                    text(batch.question(), 320);
                    require(batch.requests() != null && !batch.requests().isEmpty() && batch.requests().size() <= MAX_REPAIR_READS);
                    var signatures = new HashSet<String>();
                    for (var request : batch.requests()) {
                        require(request != null);
                        request.validate();
                        require(signatures.add(request.tool().name() + ":" + request.arguments().toString()));
                    }
                }
                case SUBMIT_FINDINGS -> validateFindings(args(Findings.class), null);
                case EDIT_SOURCE, SUBMIT_PATCH -> { /* Validated against the candidate workspace by the repair job. */ }
            }
        }

        <T> T args(Class<T> type) {
            try {
                return FailureEvent.JSON.treeToValue(type == Findings.class ? findingsWithDefaults(arguments) : arguments, type);
            } catch (tools.jackson.core.JacksonException e) {
                throw RepairQueue.invalid();
            }
        }
    }

    static JsonNode findingsWithDefaults(JsonNode findings) {
        var normalized = findings.deepCopy();
        if (normalized instanceof tools.jackson.databind.node.ObjectNode object && !object.has("requirements"))
            object.putNull("requirements");
        for (var step : normalized.path("plan")) {
            if (!(step instanceof tools.jackson.databind.node.ObjectNode object)) continue;
            if (!object.has("preserve")) object.putNull("preserve");
            if (!object.has("negativeTest")) object.putNull("negativeTest");
        }
        return normalized;
    }

    static void validateFindings(Findings f, List<Turn> history) {
        validateFindings(f, history, null);
    }

    static void validateFindings(Findings f, List<Turn> history, InvestigationEvidence.Packet packet) {
        require(f.disposition() != null);
        list(f.facts(), 5);
        list(f.hypotheses(), 3);
        list(f.unresolved(), 4);
        list(f.plan(), 3);
        if (f.disposition() == Disposition.FINDINGS) {
            requireFinding(!f.facts().isEmpty() && !f.hypotheses().isEmpty() && !f.plan().isEmpty(),
                    Diagnostic.FINDINGS_DISPOSITION_INVALID);
        } else {
            requireFinding(f.plan().isEmpty() && !f.unresolved().isEmpty(), Diagnostic.FINDINGS_DISPOSITION_INVALID);
        }
        Set<String> admissible = new HashSet<>();
        if (history != null) for (var turn : history) {
            var receipt = turn.receipt();
            if (receipt != null && "OK".equals(receipt.status())) admissible.add(receipt.id());
        }
        if (packet != null) packet.items().stream().filter(item -> "OK".equals(item.status()))
                .map(InvestigationEvidence.Collected::id).forEach(admissible::add);
        for (var fact : f.facts()) {
            findingText(fact.statement());
            refs(fact.evidence(), admissible, history != null, true);
        }
        for (var h : f.hypotheses()) {
            findingText(h.cause());
            findingText(h.impact());
            refs(h.evidence(), admissible, history != null, true);
            refs(h.counterEvidence(), admissible, history != null, false);
            requireFinding(h.counterEvidence().stream().noneMatch(h.evidence()::contains),
                    Diagnostic.FINDINGS_REFERENCE_INVALID);
            source(h.source(), history, packet, f.disposition() == Disposition.FINDINGS);
            if (history != null && f.disposition() == Disposition.FINDINGS)
                requireFinding(history.stream().anyMatch(turn -> turn.receipt() != null
                        && h.evidence().contains(turn.receipt().id())
                        && List.of(Tool.SNAPSHOT, Tool.COMPARE, Tool.RUN_EVIDENCE).contains(turn.action().tool()))
                        || packet != null && packet.items().stream().anyMatch(item -> h.evidence().contains(item.id())
                        && "OK".equals(item.status()) && Set.of("RUNTIME", "SNAPSHOT", "BASELINE").contains(item.kind())),
                        Diagnostic.FINDINGS_RUNTIME_REQUIRED);
        }
        for (String q : f.unresolved()) findingText(q);
        if (f.requirements() != null) {
            list(f.requirements(), 4);
            for (var requirement : f.requirements()) {
                requireFinding(requirement != null && requirement.id() != null, Diagnostic.FINDINGS_TEXT_INVALID);
                findingText(requirement.question());
            }
        }
        for (var step : f.plan()) {
            findingText(step.change());
            requireFinding(!step.change().contains("ngwi-alias-") && !step.change().contains("```"),
                    Diagnostic.FINDINGS_TEXT_UNSAFE);
            findingText(step.test());
            if (step.preserve() != null) findingText(step.preserve());
            if (step.negativeTest() != null) findingText(step.negativeTest());
            source(step.source(), history, packet, true);
        }
    }

    private static void refs(List<String> ids, Set<String> admissible, boolean verify, boolean required) {
        list(ids, 4);
        requireFinding((!required || !ids.isEmpty()) && new HashSet<>(ids).size() == ids.size(),
                Diagnostic.FINDINGS_REFERENCE_INVALID);
        for (String id : ids)
            requireFinding(id.matches("e(?:[1-9]|10)|c(?:[1-9]|1[0-6])") && (!verify || admissible.contains(id)),
                    Diagnostic.FINDINGS_REFERENCE_INVALID);
    }

    private static void source(List<SourceCitation> refs, List<Turn> history, boolean required) {
        source(refs, history, null, required);
    }

    private static void source(List<SourceCitation> refs, List<Turn> history, InvestigationEvidence.Packet packet, boolean required) {
        list(refs, 3);
        requireFinding(!required || !refs.isEmpty(), Diagnostic.FINDINGS_REFERENCE_INVALID);
        for (var ref : refs) {
            requireFinding(ref.evidence() != null && ref.evidence().matches("e(?:[1-9]|10)|c(?:[1-9]|1[0-6])")
                    && ref.file() != null && ref.file().matches("f(?:[0-9]|[12][0-9]|3[01])")
                    && ref.first() > 0 && ref.last() >= ref.first() && ref.last() <= 65535,
                    Diagnostic.FINDINGS_REFERENCE_INVALID);
            boolean found = history != null && history.stream().map(Turn::receipt).anyMatch(r -> r != null
                    && r.id().equals(ref.evidence()) && "OK".equals(r.status())
                    && r.sourceRanges().stream().anyMatch(range -> range.file().equals(ref.file())
                    && range.first() <= ref.first() && range.last() >= ref.last()));
            if (!found && packet != null) found = packet.items().stream().anyMatch(item -> item.id().equals(ref.evidence())
                    && "OK".equals(item.status()) && item.file() != null && item.file().equals(ref.file())
                    && item.first() <= ref.first() && item.last() >= ref.last());
            if (history != null || packet != null) requireFinding(found,
                    Diagnostic.FINDINGS_REFERENCE_INVALID);
        }
    }

    private static void list(List<?> values, int max) {
        require(values != null && values.size() <= max && values.stream().noneMatch(java.util.Objects::isNull));
    }

    private static final java.util.regex.Pattern CREDENTIAL_TOKEN = java.util.regex.Pattern.compile(
            "(?i)(?:-----BEGIN [A-Z ]*PRIVATE KEY-----|\\bsk-(?:proj-|svcacct-)?[A-Za-z0-9_-]{24,}"
            + "|\\b(?:AKIA|ASIA)[A-Z0-9]{16}|\\b(?:gh[pousr]_|github_pat_)[A-Za-z0-9_]{24,})");
    private static final java.util.regex.Pattern SENSITIVE_ASSIGNMENT = java.util.regex.Pattern.compile(
            "(?i)\\b(?:password|api[_-]?key|client[_-]?secret|access[_-]?token|authorization)\\s*[:=]\\s*([\"'])([^\"'\\r\\n]+)\\1");
    private static final java.util.regex.Pattern SELECTOR_LITERAL = java.util.regex.Pattern.compile(
            "(?:#[A-Za-z_][A-Za-z0-9_-]{0,80}|\\.[A-Za-z_][A-Za-z0-9_-]{0,80}|"
            + "\\[[^\\]\\r\\n]{1,96}\\]|"
            + ":scope(?:\\s*[>+~]\\s*[A-Za-z0-9_*.-]{1,80})?)");

    static boolean containsCredential(String value) {
        if (CREDENTIAL_TOKEN.matcher(value).find()) return true;
        var assignments = SENSITIVE_ASSIGNMENT.matcher(value);
        while (assignments.find()) if (!SELECTOR_LITERAL.matcher(assignments.group(2)).matches()) return true;
        return false;
    }

    static void text(String value, int max) {
        require(validText(value, max));
    }

    private static void findingText(String value) {
        requireFinding(value == null || !containsCredential(value), Diagnostic.FINDINGS_TEXT_UNSAFE);
        requireFinding(validText(value, 320), Diagnostic.FINDINGS_TEXT_INVALID);
    }

    private static boolean validText(String value, int max) {
        return value != null && !value.isBlank() && value.getBytes(StandardCharsets.UTF_8).length <= max
                && value.codePoints().noneMatch(Character::isISOControl) && !containsCredential(value);
    }

    private static void requireFinding(boolean valid, Diagnostic diagnostic) {
        if (!valid) throw new DecisionRejected(diagnostic);
    }

    static void require(boolean valid) {
        if (!valid) throw RepairQueue.invalid();
    }

    private InvestigationContract() {}
}
