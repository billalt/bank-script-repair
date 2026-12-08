package local.bankscriptrepair.ngwi.worker.protocol;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Currency;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Outcome;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.Policy;
import local.bankscriptrepair.bankscript.api.BankScriptConfig;
import local.bankscriptrepair.bankscript.api.BankSnapshot;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector;
import local.bankscriptrepair.hintsdk.RunEvidence;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.EvidenceKind;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.FrameRole;

import static org.junit.jupiter.api.Assertions.*;

class SnapshotEvidenceTest {
    private static final Duration WINDOW = Duration.ofSeconds(10);
    private static final Policy POLICY = Policy.defaults(Set.of("loginForm"), new byte[32]);
    private static final String PROJECTION = "0\tbody\t\t\t\n1\tform\tloginForm\t\t";

    @Test void acceptsTimelineWithoutSnapshotsAndDoesNotDropSnapshotsForAnInvalidTimeline() {
        var legacy = request(Set.of(BankOperation.LOGIN));
        var request = new WorkerRequest(WorkerRequest.TIMELINE_PROTOCOL_VERSION, legacy.runId(), legacy.script(),
                legacy.implementationClass(), legacy.bundleLocation(), legacy.config(), legacy.evidence());
        var timeline = new RunEvidence.Trace(List.of(new RunEvidence.Event(0, request.evidence().issuedAt(),
                BankOperation.LOGIN, PageRole.LOGIN_FORM, FrameRole.MAIN, 0, EvidenceKind.NAVIGATION_STARTED, null)),
                false, false, null, List.of());
        var result = result(request, Outcome.SUCCESS);
        var onlyTimeline = result.withEvidence(SnapshotEvidence.encode(request, List.of(), timeline));
        assertEquals(timeline, SnapshotEvidence.decodeTrace(request, onlyTimeline));
        assertTrue(SnapshotEvidence.decodeCaptures(request, onlyTimeline).isEmpty());
        assertNull(SnapshotEvidence.decodeTrace(legacy, result(legacy, Outcome.SUCCESS)));

        var collector = new HtmlSnapshotCollector(SnapshotEvidence.identity(request), POLICY, () -> WINDOW.toNanos());
        collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, budget -> Optional.of(PROJECTION))
                .complete(Outcome.SUCCESS);
        var encoded = SnapshotEvidence.encode(request, collector.captures(), timeline);
        var corrupt = result.withEvidence(encoded.replace("NAVIGATION_STARTED", "synthetic-private-evidence"));
        assertNull(SnapshotEvidence.decodeTrace(request, corrupt));
        var missingSequence = result.withEvidence(encoded.replace("\\\"sequence\\\":0,", ""));
        assertNull(SnapshotEvidence.decodeTrace(request, missingSequence));
        assertEquals(1, SnapshotEvidence.decodeCaptures(request, missingSequence).size());
        assertEquals(1, SnapshotEvidence.decodeCaptures(request, corrupt).size());
    }

    @Test void roundTripsThePlanAndOptionalEvidenceWithoutChangingTheBankResult() throws Exception {
        var codec = new WorkerProtocol();
        var request = request(Set.of(BankOperation.LOGIN));
        var bytes = new ByteArrayOutputStream();
        codec.writeRequest(bytes, request);
        var received = codec.readRequest(new ByteArrayInputStream(bytes.toByteArray()));
        assertEquals(request.evidence().successes(), received.evidence().successes());
        assertEquals(request.evidence().issuedAt(), received.evidence().issuedAt());
        assertArrayEquals(POLICY.aliasKey(), received.evidence().policy().aliasKey());
        var result = result(received, Outcome.SUCCESS);
        bytes.reset();
        codec.writeResult(bytes, result);
        var decoded = codec.readResult(new ByteArrayInputStream(bytes.toByteArray()));
        var evidence = SnapshotEvidence.decode(request, decoded);
        assertEquals(1, evidence.size());
        assertEquals("<body><form id=\"loginForm\"></form></body>", evidence.getFirst().sanitizedHtml());
        assertEquals(result.snapshot(), decoded.snapshot());
        assertFalse(decoded.toString().contains("loginForm"));
    }

    @Test void rejectsEvidenceFromAnotherRunOrOutsideThePlanAndValidatesTheStructureAndHash() {
        var request = request(Set.of(BankOperation.LOGIN));
        var result = result(request, Outcome.SUCCESS);
        String evidence = result.evidence();
        assertNotNull(evidence);
        var damaged = evidence.replace("loginForm", "foreignToken");
        assertTrue(SnapshotEvidence.decode(request, result.withEvidence(damaged)).isEmpty());
        var first = WorkerProtocol.JSON.readTree(evidence).get("snapshots").get(0);
        String hash = first.get("hash").asString();
        assertTrue(SnapshotEvidence.decode(request, result.withEvidence(evidence.replace(hash, "z".repeat(64)))).isEmpty());
        String timestamp = first.get("observedAt").asString();
        assertTrue(SnapshotEvidence.decode(request, result.withEvidence(evidence.replace(timestamp,
                request.evidence().issuedAt().minusSeconds(1).toString()))).isEmpty());
        assertTrue(SnapshotEvidence.decode(request, result.withEvidence(evidence.replace(
                request.runId().toString(), UUID.randomUUID().toString()))).isEmpty());
        var failuresOnly = new WorkerRequest(request.protocolVersion(), request.runId(), request.script(),
                request.implementationClass(), request.bundleLocation(), request.config(),
                new SnapshotEvidence.Plan(POLICY, Set.of(), request.evidence().issuedAt(), WINDOW));
        assertTrue(SnapshotEvidence.decode(failuresOnly, result).isEmpty());
        assertEquals(1, SnapshotEvidence.decode(failuresOnly, result(failuresOnly, Outcome.FAILURE)).size());
        assertTrue(SnapshotEvidence.decode(request, result.withEvidence(evidence.repeat(4096))).isEmpty());
    }

    @Test void invalidOptionalShapeAndSizeDoNotReplaceTheBankResult() throws Exception {
        var request = request(Set.of(BankOperation.LOGIN));
        var result = result(request, Outcome.SUCCESS);
        var bytes = new ByteArrayOutputStream();
        new WorkerProtocol().writeResult(bytes, result.withEvidence(null));
        var codec = new WorkerProtocol(bytes.size() - Integer.BYTES);
        bytes.reset();
        codec.writeResult(bytes, result);
        var fallback = codec.readResult(new ByteArrayInputStream(bytes.toByteArray()));
        assertEquals(result.snapshot(), fallback.snapshot());
        assertNull(fallback.evidence());
        var tree = WorkerProtocol.JSON.valueToTree(result.withEvidence(null));
        String base = tree.toString();
        for (String optional : List.of("{\"bad\":true}", "{\"bad\":1e2147483648}", "9".repeat(1001))) {
            String bad = base.substring(0, base.length() - 1) + ",\"evidence\":" + optional + "}";
            bytes.reset();
            var payload = bad.getBytes(StandardCharsets.UTF_8);
            new DataOutputStream(bytes).writeInt(payload.length);
            bytes.write(payload);
            var decoded = new WorkerProtocol().readResult(new ByteArrayInputStream(bytes.toByteArray()));
            assertEquals(result.snapshot(), decoded.snapshot());
            assertNull(decoded.evidence());
        }
    }

    @Test void keepsFailureEvidenceWhenExistingFrameHasNoRoomForSuccessEvidence() throws Exception {
        var request = request(Set.of(BankOperation.LOGIN));
        var failure = result(request, Outcome.FAILURE);
        var collector = new HtmlSnapshotCollector(SnapshotEvidence.identity(request), POLICY, () -> WINDOW.toNanos(),
                request.evidence().successes());
        collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.SUCCESS, budget -> Optional.of(PROJECTION))
                .complete(Outcome.SUCCESS);
        collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, Outcome.FAILURE, budget -> Optional.of(PROJECTION))
                .complete(Outcome.FAILURE);
        var mixed = failure.withEvidence(SnapshotEvidence.encode(request, collector.captures()));
        var bytes = new ByteArrayOutputStream();
        new WorkerProtocol().writeResult(bytes, failure);
        var codec = new WorkerProtocol(bytes.size() - Integer.BYTES);
        bytes.reset();
        codec.writeResult(bytes, mixed);
        var decoded = codec.readResult(new ByteArrayInputStream(bytes.toByteArray()));
        assertEquals(failure.workerFailureCode(), decoded.workerFailureCode());
        assertEquals(List.of(Outcome.FAILURE), SnapshotEvidence.decode(request, decoded).stream()
                .map(snapshot -> snapshot.outcome()).toList());
    }

    private static WorkerRequest request(Set<BankOperation> successes) {
        var config = new BankScriptConfig(URI.create("https://bank.test"), "synthetic", "synthetic-pass",
                WINDOW, WINDOW, WINDOW);
        return new WorkerRequest(1, UUID.randomUUID(), new ScriptIdentity("bank", "v1", "r1", "a".repeat(64)),
                "bank.TestScript", "/bundle", config, new SnapshotEvidence.Plan(POLICY, successes, Instant.now(), WINDOW));
    }

    private static WorkerResult result(WorkerRequest request, Outcome outcome) {
        var collector = new HtmlSnapshotCollector(SnapshotEvidence.identity(request), POLICY, () -> WINDOW.toNanos(),
                request.evidence().successes());
        collector.capture(BankOperation.LOGIN, PageRole.LOGIN_FORM, outcome, budget -> Optional.of(PROJECTION))
                .complete(outcome);
        var result = outcome == Outcome.SUCCESS
                ? WorkerResult.success(request, new BankSnapshot(BigDecimal.ZERO, Currency.getInstance("USD"), List.of()))
                : WorkerResult.workerFailure(request, WorkerResult.WorkerFailureCode.SCRIPT_EXECUTION_FAILED);
        return result.withEvidence(SnapshotEvidence.encode(request, collector.captures()));
    }
}
