package local.bankscriptrepair.ngwi.execution;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Currency;
import java.util.List;
import java.util.UUID;

import local.bankscriptrepair.bankscript.api.AccountSnapshot;
import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankScriptException;
import local.bankscriptrepair.bankscript.api.BankScriptException.CleanupResource;
import local.bankscriptrepair.bankscript.api.BankSnapshot;
import local.bankscriptrepair.bankscript.api.FailureReason;
import local.bankscriptrepair.bankscript.api.Transaction;
import local.bankscriptrepair.bankscript.api.TransactionType;
import local.bankscriptrepair.ngwi.registry.BankScriptRegistry;
import local.bankscriptrepair.ngwi.registry.ScriptRegistration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExecutionModelsTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final UUID RUN_ID = UUID.fromString("11a09656-5b5a-4185-84b7-62020d9d30dd");
    private static final String DIGEST = "a".repeat(64);
    private static final Duration ELAPSED = Duration.ofMillis(123);
    private static final Currency USD = Currency.getInstance("USD");
    private static final ScriptRegistration SCRIPT = new ScriptRegistration("mock-bank", "v1",
            "local.bankscriptrepair.mockbank.v1.MockBankV1Script", "rev-1", Path.of("/tmp/bundle"), DIGEST);

    @Test
    void roundTripsExplicitAndDefaultVersionRequests() {
        var defaultVersion = new RunRequest("mock-bank", null);
        var explicitVersion = new RunRequest("mock-bank", "v1");

        assertEquals(defaultVersion, ExecutionJson.decodeRequest("{\"bankId\":\"mock-bank\"}"));
        assertEquals("{\"bankId\":\"mock-bank\"}", JSON.writeValueAsString(defaultVersion));
        assertEquals(explicitVersion, ExecutionJson.decodeRequest(JSON.writeValueAsString(explicitVersion)));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "MockBank", "../mock-bank", "mock bank"})
    void rejectsInvalidBankIds(String id) {
        assertThrows(IllegalArgumentException.class, () -> new RunRequest(id, null));
    }

    @Test
    void rejectsAnInvalidExplicitVersion() {
        assertThrows(IllegalArgumentException.class, () -> new RunRequest("mock-bank", ""));
        assertThrows(IllegalArgumentException.class, () -> new RunRequest("mock-bank", "../v1"));
    }

    @Test
    void acceptsExactlyThePayloadsAppropriateForEachStatus() {
        var snapshot = new BankSnapshot(BigDecimal.ZERO, USD, List.of());
        var scriptFailure = new ScriptFailure(BankOperation.GET_TRANSACTIONS, ":scope > tbody",
                FailureReason.SELECTOR_MISMATCH, "/accounts/acc-001/transactions", List.of());
        var infrastructureFailure = InfrastructureFailureCode.WORKER_START_FAILED;

        for (RunStatus status : RunStatus.values()) {
            for (int fields = 0; fields < 8; fields++) {
                var givenSnapshot = (fields & 1) != 0 ? snapshot : null;
                var givenScriptFailure = (fields & 2) != 0 ? scriptFailure : null;
                var givenInfrastructureFailure = (fields & 4) != 0 ? infrastructureFailure : null;
                int validFields = switch (status) {
                    case SUCCESS -> 1;
                    case SCRIPT_FAILURE -> 2;
                    case INFRASTRUCTURE_FAILURE -> 4;
                    case TIMEOUT -> 0;
                };
                if (fields == validFields) {
                    var result = outcome(status, givenSnapshot, givenScriptFailure, givenInfrastructureFailure);
                    assertEquals(result, ExecutionJson.decodeOutcome(JSON.writeValueAsString(result)));
                } else {
                    assertThrows(IllegalArgumentException.class,
                            () -> outcome(status, givenSnapshot, givenScriptFailure, givenInfrastructureFailure));
                }
            }
        }
    }

    @Test
    void requiresResolvedIdentityAndNonNegativeDuration() {
        assertThrows(IllegalArgumentException.class, () -> new RunOutcome(RUN_ID, "mock-bank", null,
                "rev-1", DIGEST, RunStatus.TIMEOUT, ELAPSED, null, null, null));
        assertThrows(IllegalArgumentException.class, () -> new RunOutcome(RUN_ID, "mock-bank", "v1",
                "rev-1", "not-a-digest", RunStatus.TIMEOUT, ELAPSED, null, null, null));
        assertThrows(IllegalArgumentException.class, () -> new RunOutcome(RUN_ID, "mock-bank", "v1",
                "rev-1", DIGEST, RunStatus.TIMEOUT, Duration.ofNanos(-1), null, null, null));
        assertThrows(NullPointerException.class, () -> new RunOutcome(null, "mock-bank", "v1",
                "rev-1", DIGEST, RunStatus.TIMEOUT, ELAPSED, null, null, null));
    }

    @Test
    void preservesImmutableSnapshotAndExactDecimalJson() {
        BigDecimal balance = new BigDecimal("9007199254740993.2300");
        BigDecimal amount = new BigDecimal("-123456789.012345678900");
        var transaction = new Transaction("tx-001", "acc-001", LocalDate.of(2026, 1, 2),
                "Synthetic transaction", amount, USD, TransactionType.DEBIT);
        var transactions = new ArrayList<>(List.of(transaction));
        var account = new AccountSnapshot("acc-001", "001", "Checking", balance, USD, transactions);
        var accounts = new ArrayList<>(List.of(account));
        var result = outcome(RunStatus.SUCCESS, new BankSnapshot(balance, USD, accounts), null, null);
        transactions.clear();
        accounts.clear();

        assertEquals(List.of(account), result.snapshot().accounts());
        assertEquals(List.of(transaction), result.snapshot().accounts().getFirst().transactions());
        assertThrows(UnsupportedOperationException.class, () -> result.snapshot().accounts().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> result.snapshot().accounts().getFirst().transactions().clear());

        String json = JSON.writeValueAsString(result);
        assertTrue(json.contains("\"totalBalance\":9007199254740993.2300"));
        assertTrue(json.contains("\"balance\":9007199254740993.2300"));
        assertTrue(json.contains("\"amount\":-123456789.012345678900"));
        assertTrue(json.contains("\"duration\":\"PT0.123S\""));
        assertFalse(JSON.readTree(json).has("scriptFailure"));
        assertFalse(JSON.readTree(json).has("infrastructureFailure"));
        assertEquals(result, ExecutionJson.decodeOutcome(json));
    }

    @Test
    void copiesOnlyStructuredScriptDiagnosticsAndCleanupLabels() {
        var exception = new BankScriptException("mock-bank", "v1", BankOperation.GET_ACCOUNTS,
                "#accountsList", FailureReason.SELECTOR_MISMATCH, "/accounts");
        exception.recordCleanupFailure(CleanupResource.BROWSER_CONTEXT);
        exception.setStackTrace(new StackTraceElement[]{
            new StackTraceElement("synthetic-secret-marker", "raw-cookie-marker", "RawDriver.java", 1)
        });
        var result = RunOutcome.scriptFailure(RUN_ID, SCRIPT, ELAPSED, exception);
        exception.recordCleanupFailure(CleanupResource.PLAYWRIGHT);

        assertEquals("mock-bank", result.bankId());
        assertEquals("v1", result.scriptVersion());
        assertEquals(new ScriptFailure(BankOperation.GET_ACCOUNTS, "#accountsList", FailureReason.SELECTOR_MISMATCH,
                "/accounts", List.of(CleanupResource.BROWSER_CONTEXT)), result.scriptFailure());
        String json = JSON.writeValueAsString(result);
        var tree = JSON.readTree(json);
        var failureJson = tree.get("scriptFailure");
        assertEquals(5, failureJson.size());
        assertFalse(tree.has("snapshot"));
        assertFalse(tree.has("infrastructureFailure"));
        assertFalse(json.contains("synthetic-secret-marker"));
        assertFalse(json.contains("raw-cookie-marker"));
        assertFalse(json.contains("stackTrace"));
        assertFalse(json.contains("cause"));
        assertEquals(result, ExecutionJson.decodeOutcome(json));
    }

    @Test
    void defensivelyCopiesCleanupLabels() {
        var labels = new ArrayList<>(List.of(CleanupResource.PAGE));
        var diagnostics = new ScriptFailure(BankOperation.CLEANUP, null, FailureReason.CLEANUP_FAILED, null, labels);
        labels.clear();

        assertEquals(List.of(CleanupResource.PAGE), diagnostics.cleanupFailures());
        assertThrows(UnsupportedOperationException.class, () -> diagnostics.cleanupFailures().clear());
        assertNull(diagnostics.selector());
        assertNull(diagnostics.safePagePath());
    }

    @Test
    void rejectsDiagnosticsForADifferentScript() {
        var exception = new BankScriptException("mock-bank", "v2", BankOperation.LOGIN,
                "#loginForm", FailureReason.SELECTOR_MISMATCH, "/login");

        assertThrows(IllegalArgumentException.class, () -> RunOutcome.scriptFailure(RUN_ID, SCRIPT, ELAPSED, exception));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "input[value=synthetic-secret]", "Cookie: mock_bank_session=synthetic",
            "#username\nat Driver.go", "https://example.test/login"})
    void rejectsSelectorsWithEmbeddedValuesOrRawErrorText(String selector) {
        var failure = assertThrows(IllegalArgumentException.class, () -> new ScriptFailure(BankOperation.LOGIN,
                selector, FailureReason.NAVIGATION_FAILED, "/login", List.of()));
        assertEquals("Invalid diagnostic selector", failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/login?password=synthetic", "/login#synthetic", "/login%3Fsecret",
            "//example.test/login", "/accounts/../login", "https://example.test/login"})
    void rejectsUnsafeDiagnosticPaths(String path) {
        var failure = assertThrows(IllegalArgumentException.class, () -> new ScriptFailure(BankOperation.LOGIN,
                null, FailureReason.NAVIGATION_FAILED, path, List.of()));
        assertEquals("Invalid diagnostic page path", failure.getMessage());
    }

    @Test
    void serializesOverallTimeoutWithoutAResultPayload() {
        var result = outcome(RunStatus.TIMEOUT, null, null, null);
        var json = JSON.readTree(JSON.writeValueAsString(result));

        assertEquals(7, json.size());
        assertEquals("TIMEOUT", json.get("status").asString());
    }

    @Test
    void preservesScriptLevelTimeoutAsAScriptFailure() {
        var exception = new BankScriptException("mock-bank", "v1", BankOperation.LOGIN,
                "#loginBtn", FailureReason.TIMEOUT, "/login");
        var result = RunOutcome.scriptFailure(RUN_ID, SCRIPT, ELAPSED, exception);

        assertEquals(RunStatus.SCRIPT_FAILURE, result.status());
        assertEquals(FailureReason.TIMEOUT, result.scriptFailure().failureReason());
    }

    @Test
    void serializesInfrastructureFailureAsASeparateCode() {
        var result = outcome(RunStatus.INFRASTRUCTURE_FAILURE, null, null,
                InfrastructureFailureCode.INVALID_WORKER_RESULT);
        var json = JSON.readTree(JSON.writeValueAsString(result));

        assertEquals("INVALID_WORKER_RESULT", json.get("infrastructureFailure").asString());
        assertFalse(json.has("snapshot"));
        assertFalse(json.has("scriptFailure"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"null", "{}", "[]", "{\"bankId\":null}", "{\"bankId\":123}",
            "{\"bankId\":true}", "{\"bankId\":[\"mock-bank\"]}",
            "{\"bankId\":\"mock-bank\",\"scriptVersion\":1}",
            "{\"bankId\":\"first\",\"bankId\":\"mock-bank\"}",
            "{\"bankId\":\"mock-bank\",\"password\":\"synthetic-marker\"}",
            "{\"bankId\":\"mock-bank\"}{}"})
    void strictlyDecodesExecutionRequestJson(String json) {
        var failure = assertThrows(IllegalArgumentException.class, () -> ExecutionJson.decodeRequest(json));

        assertEquals("Invalid execution request JSON", failure.getMessage());
        assertNull(failure.getCause());
    }

    @Test
    void acceptsExplicitNullVersionForDefaultResolution() {
        assertEquals(new RunRequest("mock-bank", null),
                ExecutionJson.decodeRequest("{\"bankId\":\"mock-bank\",\"scriptVersion\":null}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"runId", "bankId", "scriptVersion", "artifactRevision", "artifactDigest", "status", "duration"})
    void strictlyRequiresOutcomeMetadata(String name) {
        var json = (ObjectNode) JSON.readTree(JSON.writeValueAsString(RunOutcome.timeout(RUN_ID, SCRIPT, ELAPSED)));

        json.remove(name);
        assertInvalidOutcomeJson(json.toString());
        json.putNull(name);
        assertInvalidOutcomeJson(json.toString());
    }

    @Test
    void rejectsWrongOutcomeJsonTypesAndUnexpectedFields() {
        var amount = new BigDecimal("1.2300");
        var transaction = new Transaction("tx-001", "acc-001", LocalDate.of(2026, 1, 2),
                "Synthetic transaction", amount, USD, TransactionType.CREDIT);
        var account = new AccountSnapshot("acc-001", "001", "Checking", amount, USD, List.of(transaction));
        String json = JSON.writeValueAsString(RunOutcome.success(RUN_ID, SCRIPT, ELAPSED,
                new BankSnapshot(amount, USD, List.of(account))));

        for (String invalid : List.of(
                json.replace("\"status\":\"SUCCESS\"", "\"status\":0"),
                json.replace("\"status\":\"SUCCESS\"", "\"status\":\"0\""),
                json.replace("\"status\":\"SUCCESS\"", "\"status\":\"SUCCESS\",\"status\":\"SUCCESS\""),
                json.replace("\"duration\":\"PT0.123S\"", "\"duration\":0.123"),
                json.replace("\"totalBalance\":1.2300", "\"totalBalance\":\"1.2300\""),
                json.replace("\"date\":\"2026-01-02\"", "\"date\":[2026,1,2]"),
                json.replace("\"currency\":\"USD\"", "\"currency\":true"),
                json.replace("\"accounts\":[", "\"unknown\":\"synthetic-marker\",\"accounts\":["),
                json.replace("\"duration\":\"PT0.123S\"", "\"duration\":\"PT0.123S\",\"secret\":\"synthetic-marker\""),
                json + "{}", "null")) {
            assertFalse(json.equals(invalid), "Test must change the JSON");
            assertInvalidOutcomeJson(invalid);
        }
    }

    @Test
    void rejectsMissingNullOrDuplicateCleanupLabelsFromJson() {
        var exception = new BankScriptException("mock-bank", "v1", BankOperation.CLEANUP,
                null, FailureReason.CLEANUP_FAILED, null);
        exception.recordCleanupFailure(CleanupResource.PAGE);
        String json = JSON.writeValueAsString(RunOutcome.scriptFailure(RUN_ID, SCRIPT, ELAPSED, exception));
        var source = (ObjectNode) JSON.readTree(json);
        var failure = (ObjectNode) source.get("scriptFailure");

        failure.remove("cleanupFailures");
        assertInvalidOutcomeJson(source.toString());
        failure.putNull("cleanupFailures");
        assertInvalidOutcomeJson(source.toString());
        assertInvalidOutcomeJson(json.replace("[\"PAGE\"]", "[null]"));
        assertInvalidOutcomeJson(json.replace("[\"PAGE\"]", "[\"PAGE\",\"PAGE\"]"));
    }

    @Test
    void rejectsNullCleanupListsNullEntriesAndDuplicateLabelsInConstructor() {
        assertThrows(NullPointerException.class, () -> cleanupFailure(null));
        assertThrows(NullPointerException.class, () -> cleanupFailure(Arrays.asList(CleanupResource.PAGE, null)));
        var duplicate = assertThrows(IllegalArgumentException.class,
                () -> cleanupFailure(List.of(CleanupResource.PAGE, CleanupResource.PAGE)));

        assertEquals("Duplicate cleanup failure labels", duplicate.getMessage());
    }

    @Test
    void toStringIncludesOnlySafeExecutionMetadata() {
        var account = new AccountSnapshot("acc-001", "synthetic-account-number", "Checking",
                BigDecimal.ONE, USD, List.of());
        var success = RunOutcome.success(RUN_ID, SCRIPT, ELAPSED, new BankSnapshot(BigDecimal.ONE, USD, List.of(account)));
        var exception = new BankScriptException("mock-bank", "v1", BankOperation.GET_ACCOUNTS,
                "#synthetic-selector", FailureReason.SELECTOR_MISMATCH, "/synthetic-path");
        exception.recordCleanupFailure(CleanupResource.BROWSER_CONTEXT);
        var failed = RunOutcome.scriptFailure(RUN_ID, SCRIPT, ELAPSED, exception);

        assertFalse(success.toString().contains("snapshot"));
        assertFalse(success.toString().contains("synthetic-account-number"));
        assertFalse(failed.toString().contains("synthetic-selector"));
        assertFalse(failed.toString().contains("synthetic-path"));
        assertFalse(failed.scriptFailure().toString().contains("synthetic-selector"));
        assertFalse(failed.scriptFailure().toString().contains("synthetic-path"));
        assertTrue(failed.toString().contains(RUN_ID.toString()));
        assertTrue(failed.toString().contains("SCRIPT_FAILURE"));
        assertTrue(failed.toString().contains("PT0.123S"));
        assertTrue(failed.scriptFailure().toString().contains("GET_ACCOUNTS"));
        assertTrue(failed.scriptFailure().toString().contains("SELECTOR_MISMATCH"));
        assertTrue(failed.scriptFailure().toString().contains("BROWSER_CONTEXT"));
    }

    @Test
    void everyFactoryKeepsThePinnedArtifactIdentityAfterAtomicReplacement(@TempDir Path temp) throws IOException {
        Path artifacts = Files.createDirectory(temp.resolve("artifacts"));
        Files.createDirectories(artifacts.resolve("rev-1"));
        Files.createDirectories(artifacts.resolve("rev-2"));
        Path catalog = Files.writeString(temp.resolve("catalog.json"), catalog("rev-1", DIGEST));
        var registry = new BankScriptRegistry(catalog, artifacts);
        var pinned = registry.resolve("mock-bank");
        Path replacement = Files.writeString(temp.resolve("next.json"), catalog("rev-2", "b".repeat(64)));
        Files.move(replacement, catalog, ATOMIC_MOVE, REPLACE_EXISTING);
        var current = registry.resolve("mock-bank");
        assertEquals("rev-2", current.artifactRevision());
        assertEquals("b".repeat(64), current.artifactDigest());

        var exception = new BankScriptException(pinned.bankId(), pinned.scriptVersion(), BankOperation.LOGIN,
                "#loginForm", FailureReason.SELECTOR_MISMATCH, "/login");
        var outcomes = List.of(
                RunOutcome.success(RUN_ID, pinned, ELAPSED, new BankSnapshot(BigDecimal.ZERO, USD, List.of())),
                RunOutcome.scriptFailure(RUN_ID, pinned, ELAPSED, exception),
                RunOutcome.timeout(RUN_ID, pinned, ELAPSED),
                RunOutcome.infrastructureFailure(RUN_ID, pinned, ELAPSED, InfrastructureFailureCode.WORKER_START_FAILED));
        assertEquals(List.of(RunStatus.SUCCESS, RunStatus.SCRIPT_FAILURE, RunStatus.TIMEOUT,
                RunStatus.INFRASTRUCTURE_FAILURE), outcomes.stream().map(RunOutcome::status).toList());
        for (var outcome : outcomes) {
            assertEquals(pinned.bankId(), outcome.bankId());
            assertEquals(pinned.scriptVersion(), outcome.scriptVersion());
            assertEquals(pinned.artifactRevision(), outcome.artifactRevision());
            assertEquals(pinned.artifactDigest(), outcome.artifactDigest());
            assertEquals(outcome, ExecutionJson.decodeOutcome(JSON.writeValueAsString(outcome)));
        }
    }

    private static void assertInvalidOutcomeJson(String json) {
        var failure = assertThrows(IllegalArgumentException.class, () -> ExecutionJson.decodeOutcome(json));
        assertEquals("Invalid execution outcome JSON", failure.getMessage());
        assertNull(failure.getCause());
    }

    private static ScriptFailure cleanupFailure(List<CleanupResource> labels) {
        return new ScriptFailure(BankOperation.CLEANUP, null, FailureReason.CLEANUP_FAILED, null, labels);
    }

    private static String catalog(String revision, String digest) {
        return """
                {
                  "banks": [{
                    "bankId": "mock-bank", "defaultVersion": "v1",
                    "scripts": [{
                      "scriptVersion": "v1", "implementationClass": "%s", "artifactRevision": "%s",
                      "bundleLocation": "%s", "artifactDigest": "%s"
                    }]
                  }]
                }
                """.formatted(SCRIPT.implementationClass(), revision, revision, digest);
    }

    private static RunOutcome outcome(RunStatus status, BankSnapshot snapshot, ScriptFailure scriptFailure,
                                      InfrastructureFailureCode infrastructureFailure) {
        return new RunOutcome(RUN_ID, SCRIPT.bankId(), SCRIPT.scriptVersion(), SCRIPT.artifactRevision(),
                SCRIPT.artifactDigest(), status, ELAPSED, snapshot, scriptFailure, infrastructureFailure);
    }
}
