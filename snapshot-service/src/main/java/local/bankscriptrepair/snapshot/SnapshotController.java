package local.bankscriptrepair.snapshot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import software.amazon.awssdk.core.exception.SdkException;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.hintsdk.DomSanitizer;
import local.bankscriptrepair.hintsdk.SnapshotSubmission;

@RestController
@RequestMapping("/internal/v1/snapshots")
final class SnapshotController {
    private final SnapshotStorage storage;
    private final SnapshotIngestion ingestion;
    private final RunEvidenceStore runEvidence;
    private final SnapshotSettings settings;
    private final ExecutionIdentifiers identifiers;

    SnapshotController(SnapshotStorage storage, SnapshotIngestion ingestion, RunEvidenceStore runEvidence,
                       SnapshotSettings settings, ExecutionIdentifiers identifiers) {
        this.storage = storage;
        this.ingestion = ingestion;
        this.runEvidence = runEvidence;
        this.settings = settings;
        this.identifiers = identifiers;
    }

    @PostMapping("/runs/{runId}/identity")
    ExecutionIdentifiers.Identity registerExecution(@PathVariable("runId") UUID runId) {
        return identifiers.register(runId);
    }

    @GetMapping("/runs/{reference}/identity")
    ExecutionIdentifiers.Identity executionIdentity(@PathVariable("reference") String reference) {
        return identifiers.find(reference);
    }

    @GetMapping("/execution-identities")
    java.util.List<ExecutionIdentifiers.Identity> executionIdentities(@RequestParam("runId") java.util.List<UUID> runs) {
        return identifiers.findAll(runs);
    }

    @GetMapping("/runs/{runId}/evidence")
    RunEvidenceStore.View runEvidence(@PathVariable("runId") UUID runId) {
        return runEvidence.read(runId);
    }

    @GetMapping("/{runId}/{observationNo}")
    SnapshotObservation metadata(@PathVariable("runId") UUID runId, @PathVariable("observationNo") int observationNo) {
        SnapshotIngestion.validateNumber(observationNo);
        return storage.metadata(new SnapshotObservation.Id(runId, observationNo));
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    SnapshotObservation ingest(HttpServletRequest request) {
        return ingestion.store(SnapshotIngestion.decode(read(request), SnapshotSubmission.class), false);
    }

    @GetMapping("/baseline")
    SnapshotObservation baseline(@RequestParam("bankId") String bank, @RequestParam("scriptVersion") String version,
            @RequestParam("artifactDigest") String digest, @RequestParam("operation") BankOperation operation,
            @RequestParam("pageRole") PageRole role, @RequestParam("before") Instant before) {
        if (!bank.matches("[a-z0-9][a-z0-9._-]{0,63}") || !version.matches("[a-z0-9][a-z0-9._-]{0,63}")
                || !digest.matches("[a-f0-9]{64}") || !SnapshotIngestion.validTime(before)) {
            throw SnapshotFailure.invalid();
        }
        return storage.baseline(new SnapshotObservation.Baseline(bank, version, digest, operation, role, before));
    }

    @GetMapping("/{runId}/{observationNo}/html")
    ResponseEntity<byte[]> html(@PathVariable("runId") UUID runId, @PathVariable("observationNo") int observationNo) {
        SnapshotIngestion.validateNumber(observationNo);
        byte[] html = storage.html(new SnapshotObservation.Id(runId, observationNo));
        var response = ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"snapshot.html\"")
                .header("Content-Security-Policy", "default-src 'none'; sandbox");
        if (DomSanitizer.verifiesSelectorPolicy(new String(html, StandardCharsets.US_ASCII), settings.trustedSelectors()))
            response.header(DomSanitizer.SELECTOR_POLICY_HEADER, DomSanitizer.SELECTOR_POLICY_V1);
        return response.body(html);
    }

    @GetMapping("/orphans")
    SnapshotObjects.Page orphans(@RequestParam(value = "limit", defaultValue = "100") int limit,
                                 @RequestParam(value = "cursor", required = false) String cursor) {
        if (limit < 1 || limit > 100 || (cursor != null
                && (cursor.isBlank() || cursor.length() > 2048 || cursor.chars().anyMatch(Character::isISOControl)))) {
            throw SnapshotFailure.invalid();
        }
        return storage.orphans(limit, cursor);
    }

    @ExceptionHandler(SnapshotFailure.class)
    ResponseEntity<Map<String, String>> failure(SnapshotFailure failure, HttpServletRequest request) {
        if (failure.code.equals("SNAPSHOT_CONTENT_CORRUPT") || failure.code.equals("SNAPSHOT_CONTENT_MISSING")) {
            if (Boolean.TRUE.equals(request.getAttribute(SnapshotAccessFilter.EVIDENCE_READER))) {
                return ResponseEntity.status(failure.code.equals("SNAPSHOT_CONTENT_MISSING") ? 404 : 422)
                        .body(Map.of("code", failure.code));
            }
            return failure(SnapshotFailure.unavailable());
        }
        return failure(failure);
    }

    private ResponseEntity<Map<String, String>> failure(SnapshotFailure failure) {
        return ResponseEntity.status(failure.status).body(Map.of("code", failure.code));
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class, SdkException.class})
    ResponseEntity<Map<String, String>> backendFailure() {
        return failure(SnapshotFailure.unavailable());
    }

    @ExceptionHandler({MissingServletRequestParameterException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<Map<String, String>> invalidInput() {
        return failure(SnapshotFailure.invalid());
    }

    private static byte[] read(HttpServletRequest request) {
        if (request.getContentLengthLong() > SnapshotIngestion.MAX_REQUEST_BYTES) throw SnapshotIngestion.tooLarge();
        try {
            return request.getInputStream().readNBytes(SnapshotIngestion.MAX_REQUEST_BYTES + 1);
        } catch (IOException error) {
            throw SnapshotFailure.invalid();
        }
    }
}
