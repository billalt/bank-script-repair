package local.bankscriptrepair.incident;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import static local.bankscriptrepair.incident.InvestigationContract.*;
import static org.junit.jupiter.api.Assertions.*;
import org.springframework.web.server.ResponseStatusException;

class InvestigationContractTest {
    @Test void retriesOnlyEligibleTerminalAttemptsAndLegacyWorkerLimitIsBounded() {
        assertTrue(retryableInvestigationAttempt("ABSTAINED", null, 10, false, false));
        assertTrue(retryableInvestigationAttempt("EXPIRED", "RECOVERY_LIMIT", 10, false, false));
        for (var reason : List.of("CONTEXT_LIMIT", "BUDGET_LIMIT", "RATE_LIMIT", "CONCURRENCY_LIMIT")) {
            assertTrue(retryableInvestigationAttempt("BLOCKED", reason, 7, true, false), reason);
            assertFalse(retryableInvestigationAttempt("BLOCKED", reason, 7, false, false), reason + " unsettled");
        }
        assertTrue(retryableInvestigationAttempt("BLOCKED", "WORKER_LIMIT", 7, true, false));
        assertFalse(retryableInvestigationAttempt("BLOCKED", "WORKER_LIMIT", 10, true, false));
        assertFalse(retryableInvestigationAttempt("BLOCKED", "WORKER_LIMIT", 7, false, false));
        assertTrue(retryableInvestigationAttempt("BLOCKED", "PROVIDER_FAILED", 2, true, true));
        assertFalse(retryableInvestigationAttempt("BLOCKED", "PROVIDER_FAILED", 0, true, true));
        assertFalse(retryableInvestigationAttempt("BLOCKED", "PROVIDER_FAILED", 2, true, false));
        assertFalse(retryableInvestigationAttempt("BLOCKED", "PROVIDER_FAILED", 2, false, true));
        for (var state : List.of("COMPLETED", "QUEUED", "RUNNING", "CANCELLED", "unknown")) {
            assertFalse(retryableInvestigationAttempt(state, null, 0, true, false), state);
        }
        assertFalse(retryableInvestigationAttempt("BLOCKED", "CORRECTION_EXHAUSTED", 7, true, false));
        assertFalse(retryableInvestigationAttempt(null, null, 0, true, false));
    }

    @Test void codingRetriesAreExplicitTerminalLatestSettledSuccessorsOnly() {
        assertTrue(retryableCodingAttempt("ABSTAINED", null, 8, true, false, false));
        assertTrue(retryableCodingAttempt("EXPIRED", "RECOVERY_LIMIT", 5, true, false, false));
        assertTrue(retryableCodingAttempt("BLOCKED", "CONTEXT_LIMIT", 7, true, false, false));
        assertTrue(retryableCodingAttempt("BLOCKED", "WORKER_LIMIT", 7, true, false, false));
        assertFalse(retryableCodingAttempt("BLOCKED", "WORKER_LIMIT", 10, true, false, false));
        assertTrue(retryableCodingAttempt("BLOCKED", "PROVIDER_FAILED", 2, true, true, false));
        assertFalse(retryableCodingAttempt("BLOCKED", "PROVIDER_FAILED", 2, true, false, false));
        assertFalse(retryableCodingAttempt("BLOCKED", "CANDIDATE_UNAVAILABLE", 2, true, true, false));
        assertFalse(retryableCodingAttempt("ABSTAINED", null, 8, false, false, false));
        assertFalse(retryableCodingAttempt("RUNNING", null, 1, true, false, false));
        assertTrue(retryableCodingAttempt("BLOCKED", "INVALID_OUTPUT", 1, true, true, true));
        assertFalse(retryableCodingAttempt("BLOCKED", "INVALID_OUTPUT", 1, true, false, true));
        assertFalse(retryableCodingAttempt("BLOCKED", "INVALID_OUTPUT", 1, false, true, true));
        assertFalse(retryableCodingAttempt("BLOCKED", "INVALID_OUTPUT", 1, true, true, false));
    }

    @Test void repairBatchDeduplicationBlocksOnlyRequestsWithSuccessfulChildReceipts() throws Exception {
        var firstRead = FailureEvent.JSON.readTree("""
                {"file":"f0","first":1,"last":2}
                """);
        var requested = new RepairReadRequest(Tool.READ_SOURCE, firstRead);
        var action = new Action(Tool.REQUEST_REPAIR_EVIDENCE, FailureEvent.JSON.readTree("""
                {"question":"inspect the pinned source","requests":[
                  {"tool":"READ_SOURCE","arguments":{"file":"f0","first":1,"last":2}}]}
                """));
        var missing = new Turn(UUID.randomUUID(), 1, action, new Receipt("e1", "OK",
                FailureEvent.JSON.readTree("""
                        {"results":[{"tool":"READ_SOURCE","status":"MISSING","data":{}}]}
                        """), List.of()));
        assertFalse(repeatedSuccessfulRepairRequest(requested, List.of(missing)),
                "A failed child read may be retried with the same bounded request");

        var successful = new Turn(UUID.randomUUID(), 1, action, new Receipt("e1", "OK",
                FailureEvent.JSON.readTree("""
                        {"results":[{"tool":"READ_SOURCE","status":"OK","data":{},
                          "sourceRanges":[{"file":"f0","first":1,"last":2}]}]}
                        """), List.of()));
        assertTrue(repeatedSuccessfulRepairRequest(requested, List.of(successful)));
        var otherRange = new RepairReadRequest(Tool.READ_SOURCE, FailureEvent.JSON.readTree("""
                {"file":"f0","first":3,"last":4}
                """));
        assertFalse(repeatedSuccessfulRepairRequest(otherRange, List.of(successful)),
                "A distinct pinned source range remains requestable");
    }

    @Test void aBudgetLimitedCodingAttemptRequiresConfirmedReadinessAfterSettlement() {
        assertTrue(retryableCodingAttempt("BLOCKED", "BUDGET_LIMIT", 6, true, true, false));
        assertFalse(retryableCodingAttempt("BLOCKED", "BUDGET_LIMIT", 6, true, false, false));
        assertFalse(retryableCodingAttempt("BLOCKED", "BUDGET_LIMIT", 6, false, true, false));
    }

    @Test void codingReadOverlapUsesReturnedCoverage() {
        var prior = new Read("f0", 10, 20);
        var action = new Action(Tool.READ_SOURCE, FailureEvent.JSON.valueToTree(prior));
        var receipt = new Receipt("p1", "OK", FailureEvent.JSON.createObjectNode(), List.of(new SourceRange("f0", 10, 16)));
        var history = List.of(new Turn(java.util.UUID.randomUUID(), 0, action, receipt));
        var overlap = new RepairReadRequest(Tool.READ_SOURCE, FailureEvent.JSON.valueToTree(new Read("f0", 15, 19)));
        var remainder = new RepairReadRequest(Tool.READ_SOURCE, FailureEvent.JSON.valueToTree(new Read("f0", 17, 20)));
        assertTrue(repeatedSuccessfulRepairRequest(overlap, history));
        assertFalse(repeatedSuccessfulRepairRequest(remainder, history));
    }

    @Test void codingCannotPromoteSanitizedAliasesToSelectors() {
        var edit = new JavaRepairWorkspace.Edit("f0", 1, 1, "p1",
                List.of("page.locator(\"#ngwi-alias-" + "a".repeat(32) + "\");"));
        var error = assertThrows(DecisionRejected.class, () ->
                JavaRepairWorkspace.validateEdit(edit, List.of(), List.of(), null, null));
        assertEquals(Diagnostic.REPAIR_AUTHORIZATION_DENIED, error.diagnostic);
    }

    @Test void stopReasonsRemainSpecificAndTypedForDurableJobHistory() throws Exception {
        assertEquals(List.of("CONTEXT_LIMIT", "TURN_LIMIT", "CORRECTION_EXHAUSTED", "BUDGET_LIMIT",
                        "RATE_LIMIT", "CONCURRENCY_LIMIT", "PROVIDER_SCHEMA_INVALID", "INVALID_RESTORED_STATE"),
                java.util.Arrays.stream(StopReason.values()).map(Enum::name).toList());
        var stop = FailureEvent.JSON.readValue("{\"reason\":\"CONTEXT_LIMIT\"}", InvestigationController.Stop.class);
        assertEquals(StopReason.CONTEXT_LIMIT, stop.reason());
        var limit = FailureEvent.JSON.readValue("{\"code\":\"BUDGET_LIMIT\"}", InvestigationController.LimitCode.class);
        assertEquals("BUDGET_LIMIT", limit.code());
    }

    @Test void acceptsTheOfflineFixtureUnsupportedDiagnosticAsAProviderFailure() {
        var decision = assertDoesNotThrow(() -> FailureEvent.JSON.readValue("""
                {"ticket":"00000000-0000-0000-0000-000000000001","outcome":"PROVIDER_FAILED",
                 "action":null,"inputUsed":0,"outputUsed":0,"diagnostic":"OFFLINE_SCENARIO_UNSUPPORTED"}
                """, Decision.class));
        assertEquals(ModelOutcome.PROVIDER_FAILED, decision.outcome());
        assertEquals(Diagnostic.OFFLINE_SCENARIO_UNSUPPORTED, decision.diagnostic());
    }

    @Test void acceptsAndKeepsOfflineFixtureFailuresDistinctFromProviderFailures() throws Exception {
        var decision = FailureEvent.JSON.readValue("""
                {"ticket":"00000000-0000-0000-0000-000000000001","outcome":"PROVIDER_FAILED",
                 "action":null,"inputUsed":0,"outputUsed":0,"diagnostic":"OFFLINE_FIXTURE_FAILURE"}
                """, Decision.class);
        assertEquals(ModelOutcome.PROVIDER_FAILED, decision.outcome());
        assertEquals(Diagnostic.OFFLINE_FIXTURE_FAILURE, decision.diagnostic());
        assertNotEquals(Diagnostic.PROVIDER_PROTOCOL, decision.diagnostic());
        assertNotEquals(Diagnostic.PROVIDER_RESPONSE_PARSE, decision.diagnostic());
        assertEquals("OFFLINE_FIXTURE_FAILURE", FailureEvent.JSON.valueToTree(decision)
                .path("diagnostic").asText());
    }

    @Test void providerStatusIsOptionalForLegacyDecisionsAndBoundedForNewOnes() throws Exception {
        var legacy = FailureEvent.JSON.readValue("""
                {"ticket":"00000000-0000-0000-0000-000000000001","outcome":"PROVIDER_FAILED",
                 "action":null,"inputUsed":0,"outputUsed":0,"diagnostic":"PROVIDER_HTTP_TERMINAL"}
                """, Decision.class);
        assertNull(legacy.providerStatus());
        var current = FailureEvent.JSON.readValue("""
                {"ticket":"00000000-0000-0000-0000-000000000001","outcome":"PROVIDER_FAILED",
                 "action":null,"inputUsed":0,"outputUsed":0,"diagnostic":"PROVIDER_PERMISSION","providerStatus":403}
                """, Decision.class);
        assertEquals(403, current.providerStatus());
        var serialized = FailureEvent.JSON.valueToTree(current);
        assertEquals("PROVIDER_PERMISSION", serialized.path("diagnostic").asText());
        assertEquals(403, serialized.path("providerStatus").asInt());
        var outbound = new Decision(UUID.fromString("00000000-0000-0000-0000-000000000001"),
                ModelOutcome.PROVIDER_FAILED, null, 0, 0, Diagnostic.PROVIDER_PERMISSION, 403);
        var outboundJson = FailureEvent.JSON.valueToTree(outbound);
        assertEquals("PROVIDER_PERMISSION", outboundJson.path("diagnostic").asText());
        assertEquals(403, outboundJson.path("providerStatus").asInt());
    }

    @Test void rejectsPathsUrlsUnknownFieldsAndCredentialLiterals() {
        assertFalse(containsCredential("static final String PASSWORD = \"#password\";"),
                "A CSS selector constant named PASSWORD is not a credential value");
        for (var selector : List.of("#password", "input[name='password']", ".password-field", "[type=password]"))
            assertFalse(containsCredential("static final String PASSWORD = \"" + selector + "\";"), selector);
        for (var secret : List.of("String password = \"synthetic-secret-value\";",
                "String apiKey = \"sk-test-" + "x".repeat(32) + "\";",
                "String authorization = \"Bearer synthetic-secret-value\";",
                "String accessToken = \"synthetic-secret-value\";"))
            assertTrue(containsCredential(secret), secret);
        assertTrue(containsCredential("sk-proj-" + "x".repeat(32)));
        for (var args : List.of("""
                {"file":"../../Bank.java","first":1,"last":1}
                """, """
                {"file":"f0","first":1,"last":40}
                """, """
                {"file":"f0","first":1,"last":2,"url":"https://untrusted.invalid"}
                """)) {
            assertThrows(ResponseStatusException.class, () -> action(Tool.READ_SOURCE, args).validate());
        }
        assertThrows(ResponseStatusException.class, () -> action(Tool.SEARCH_SOURCE, """
                {"text":"password = 'synthetic-secret-value'","offset":0}
                """).validate());
        assertDoesNotThrow(() -> action(Tool.SEARCH_SOURCE, """
                {"text":"record Parser","offset":0}
                """).validate());
        assertThrows(ResponseStatusException.class, () -> action(Tool.SNAPSHOT, """
                {"id":"other-bank","offset":0}
                """).validate());
    }

    @Test void recallAcceptsOnlyBoundedExistingReceiptIdentifiers() throws Exception {
        assertDoesNotThrow(() -> action(Tool.RECALL_EVIDENCE, "{\"evidence\":\"e1\"}").validate());
        assertDoesNotThrow(() -> action(Tool.RECALL_EVIDENCE, "{\"evidence\":\"r-e10\"}").validate());
        for (var id : List.of("e0", "e11", "arbitrary", "../e1", "")) {
            assertThrows(ResponseStatusException.class,
                    () -> action(Tool.RECALL_EVIDENCE, FailureEvent.JSON.writeValueAsString(
                            java.util.Map.of("evidence", id))).validate(), id);
        }
    }

    @Test void sourceResolverRequestsAreBoundedAndPacketCitationsRequireExactProvenance() {
        assertDoesNotThrow(() -> action(Tool.RESOLVE_SOURCE, """
                {"symbol":"LoginSelectors.FORM","fromFile":"f31"}
                """).validate());
        for (var args : List.of("""
                {"symbol":"../../secret","fromFile":"f0"}
                """, """
                {"symbol":"Selector.FORM","fromFile":"f32"}
                """))
            assertThrows(ResponseStatusException.class, () -> action(Tool.RESOLVE_SOURCE, args).validate());

        var runtime = new InvestigationEvidence.Collected("c1", "RUNTIME", "OK", "a".repeat(40), "b".repeat(64), null,
                null, 0, 0, FailureEvent.JSON.readTree("{}"));
        var source = new InvestigationEvidence.Collected("c2", "SOURCE", "OK", "a".repeat(40), "b".repeat(64), "c".repeat(64),
                "f31", 9, 10, FailureEvent.JSON.readTree("{}"));
        var packet = new InvestigationEvidence.Packet("READY", "a".repeat(40), "b".repeat(64), "d".repeat(64),
                List.of(runtime, source));
        var citation = new SourceCitation("c2", "f31", 9, 10);
        var findings = new Findings(Disposition.FINDINGS, List.of(new Fact("A verified runtime observation", List.of("c1"))),
                List.of(new Hypothesis("A supported cause", "A bounded impact", List.of("c1"), List.of(), List.of(citation))),
                List.of(), List.of(new RepairStep("Inspect the verified call site", "Run the fixture", List.of(citation))));
        assertDoesNotThrow(() -> validateFindings(findings, List.of(), packet));
        var fabricated = new Findings(Disposition.FINDINGS, List.of(new Fact("A verified runtime observation", List.of("c9"))),
                findings.hypotheses(), List.of(), findings.plan());
        var rejected = assertThrows(DecisionRejected.class, () -> validateFindings(fabricated, List.of(), packet));
        assertEquals(Diagnostic.FINDINGS_REFERENCE_INVALID, rejected.diagnostic);
        var wrongRange = new Findings(Disposition.FINDINGS, findings.facts(),
                List.of(new Hypothesis("A supported cause", "A bounded impact", List.of("c1"), List.of(),
                        List.of(new SourceCitation("c2", "f31", 8, 10)))), List.of(), findings.plan());
        assertEquals(Diagnostic.FINDINGS_REFERENCE_INVALID,
                assertThrows(DecisionRejected.class, () -> validateFindings(wrongRange, List.of(), packet)).diagnostic);
    }

    @Test void codingEvidenceBatchesRemainReadOnlyAndBounded() {
        assertDoesNotThrow(() -> action(Tool.REQUEST_REPAIR_EVIDENCE, """
                {"question":"verify implementation and affected test","requests":[
                  {"tool":"READ_SOURCE","arguments":{"file":"f0","first":12,"last":18}},
                  {"tool":"SEARCH_SOURCE","arguments":{"text":"submitAction","offset":0}},
                  {"tool":"SNAPSHOT","arguments":{"id":"anchor","offset":0}}]}
                """).validate());
        for (var value : List.of("""
                {"question":"write","requests":[{"tool":"EDIT_SOURCE","arguments":{}}]}
                """, """
                {"question":"too many","requests":[
                  {"tool":"COMPARE","arguments":{}},{"tool":"COMPARE","arguments":{"x":1}},
                  {"tool":"COMPARE","arguments":{"y":2}},{"tool":"COMPARE","arguments":{"z":3}}]}
                """, """
                {"question":"range too large","requests":[
                  {"tool":"READ_SOURCE","arguments":{"file":"f0","first":1,"last":22}}]}
                """))
            assertThrows(ResponseStatusException.class, () -> action(Tool.REQUEST_REPAIR_EVIDENCE, value).validate());
    }

    @Test void findingsNeedSuccessfulEvidenceAndActuallyReadSourceRanges() {
        var source = new SourceCitation("e1", "f0", 2, 3);
        var valid = new Findings(Disposition.FINDINGS, List.of(new Fact("Fact", List.of("e1"))),
                List.of(new Hypothesis("Unrestricted previously unknown cause", "Impact", List.of("e1", "e2"), List.of(),
                        List.of(source))), List.of(), List.of(new RepairStep("Investigate the parser", "Check a fixture", List.of(source))));
        var read = action(Tool.READ_SOURCE, """
                {"file":"f0","first":2,"last":4}
                """);
        var ranges = List.of(new SourceRange("f0", 2, 4));
        var data = FailureEvent.JSON.readTree("{}");
        var runtime = new Turn(UUID.randomUUID(), 2, action(Tool.RUN_EVIDENCE, "{\"offset\":0}"),
                new Receipt("e2", "OK", data, List.of()));
        assertDoesNotThrow(() -> validateFindings(valid,
                List.of(new Turn(UUID.randomUUID(), 1, read, new Receipt("e1", "OK", data, ranges)), runtime)));
        assertThrows(ResponseStatusException.class, () -> validateFindings(valid,
                List.of(new Turn(UUID.randomUUID(), 1, read, new Receipt("e1", "MISSING", data, ranges)))));
        assertThrows(ResponseStatusException.class, () -> validateFindings(valid,
                List.of(new Turn(UUID.randomUUID(), 1, read, new Receipt("e1", "OK", data, List.of())))));
        assertThrows(ResponseStatusException.class, () -> validateFindings(valid, List.of()));
        var incidentOnly = new Turn(UUID.randomUUID(), 2, action(Tool.INCIDENT, "{}"),
                new Receipt("e2", "OK", data, List.of()));
        var missingRuntime = assertThrows(DecisionRejected.class, () -> validateFindings(valid,
                List.of(new Turn(UUID.randomUUID(), 1, read, new Receipt("e1", "OK", data, ranges)), incidentOnly)));
        assertEquals(Diagnostic.FINDINGS_RUNTIME_REQUIRED, missingRuntime.diagnostic);
        var invalidAbstention = new Findings(Disposition.ABSTAIN, List.of(), List.of(),
                List.of("The final document was not captured."), valid.plan());
        var badDisposition = assertThrows(DecisionRejected.class, () -> validateFindings(invalidAbstention, null));
        assertEquals(Diagnostic.FINDINGS_DISPOSITION_INVALID, badDisposition.diagnostic);
    }

    @Test void distinguishesContradictionFromTextLimitsAndUnsafeContent() {
        var range = new SourceCitation("e1", "f0", 2, 3);
        var contradictory = new Findings(Disposition.FINDINGS, List.of(new Fact("Fact", List.of("e1"))),
                List.of(new Hypothesis("Cause", "Impact", List.of("e1"), List.of("e1"), List.of(range))),
                List.of(), List.of(new RepairStep("Adapt lookup", "Exercise lookup", List.of(range))));
        var overlap = assertThrows(DecisionRejected.class, () -> validateFindings(contradictory, null));
        assertEquals(Diagnostic.FINDINGS_REFERENCE_INVALID, overlap.diagnostic);

        var oversized = new Findings(Disposition.ABSTAIN, List.of(), List.of(), List.of("é".repeat(161)), List.of());
        var byteLimit = assertThrows(DecisionRejected.class, () -> validateFindings(oversized, null));
        assertEquals(Diagnostic.FINDINGS_TEXT_INVALID, byteLimit.diagnostic);
        assertTrue(byteLimit.diagnostic.correctable());

        var credential = new Findings(Disposition.ABSTAIN, List.of(), List.of(),
                List.of("password = 'synthetic-secret-value'"), List.of());
        var unsafe = assertThrows(DecisionRejected.class, () -> validateFindings(credential, null));
        assertEquals(Diagnostic.FINDINGS_TEXT_UNSAFE, unsafe.diagnostic);
        assertFalse(unsafe.diagnostic.correctable());
        assertFalse(Diagnostic.TOOL_DECISION_INVALID.correctable());
        assertTrue(Diagnostic.INVESTIGATION_DUPLICATE_REQUEST.correctable());
    }

    private static Action action(Tool tool, String args) {
        return new Action(tool, FailureEvent.JSON.readTree(args));
    }
}
