package local.bankscriptrepair.snapshot;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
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
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.bankscript.api.BankOperationObserver.PageRole;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector;
import local.bankscriptrepair.hintsdk.SnapshotSubmission;

@RestController
@RequestMapping("/internal/v1/snapshots")
final class SnapshotController {
    private static final int MAX_REQUEST_BYTES = 512 * 1024;
    private static final Instant MAX_OBSERVED_AT = Instant.parse("9999-12-31T23:59:59.999999999Z");
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build();
    private final SnapshotStorage storage;
    private final SnapshotSettings settings;

    SnapshotController(SnapshotStorage storage, SnapshotSettings settings) {
        this.storage = storage;
        this.settings = settings;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    SnapshotObservation ingest(HttpServletRequest request) {
        var input = read(request);
        if (input == null || input.run() == null || input.observationNo() == null || input.observedAt() == null) {
            throw SnapshotFailure.invalid();
        }
        Instant observedAt;
        try {
            observedAt = Instant.parse(input.observedAt());
        } catch (DateTimeParseException error) {
            throw SnapshotFailure.invalid();
        }
        if (!validTime(observedAt)) throw SnapshotFailure.invalid();
        validateNumber(input.observationNo());
        var snapshot = HtmlSnapshotCollector.verifyForStorage(input.run(), observedAt, input.operation(),
                input.pageRole(), input.outcome(), input.projection(), input.structuralSha256(), settings.trustedSelectors())
                .orElseThrow(SnapshotFailure::invalid);
        return storage.ingest(snapshot, input.observationNo());
    }

    @GetMapping("/baseline")
    SnapshotObservation baseline(@RequestParam("bankId") String bank, @RequestParam("scriptVersion") String version,
            @RequestParam("artifactDigest") String digest, @RequestParam("operation") BankOperation operation,
            @RequestParam("pageRole") PageRole role, @RequestParam("before") Instant before) {
        if (!bank.matches("[a-z0-9][a-z0-9._-]{0,63}") || !version.matches("[a-z0-9][a-z0-9._-]{0,63}")
                || !digest.matches("[a-f0-9]{64}") || !validTime(before)) {
            throw SnapshotFailure.invalid();
        }
        return storage.baseline(new SnapshotObservation.Baseline(bank, version, digest, operation, role, before));
    }

    @GetMapping("/{runId}/{observationNo}/html")
    ResponseEntity<byte[]> html(@PathVariable("runId") UUID runId, @PathVariable("observationNo") int observationNo) {
        validateNumber(observationNo);
        byte[] html = storage.html(new SnapshotObservation.Id(runId, observationNo));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"snapshot.html\"")
                .header("Content-Security-Policy", "default-src 'none'; sandbox").body(html);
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
    ResponseEntity<Map<String, String>> failure(SnapshotFailure failure) {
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

    private static SnapshotSubmission read(HttpServletRequest request) {
        if (request.getContentLengthLong() > MAX_REQUEST_BYTES) throw tooLarge();
        try {
            byte[] body = request.getInputStream().readNBytes(MAX_REQUEST_BYTES + 1);
            if (body.length > MAX_REQUEST_BYTES) throw tooLarge();
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
            return JSON.readValue(json, SnapshotSubmission.class);
        } catch (IOException | tools.jackson.core.JacksonException error) {
            throw SnapshotFailure.invalid();
        }
    }

    private static SnapshotFailure tooLarge() {
        return new SnapshotFailure(HttpStatus.PAYLOAD_TOO_LARGE, "SNAPSHOT_REQUEST_TOO_LARGE");
    }

    private static boolean validTime(Instant time) {
        return time != null && !time.isBefore(Instant.EPOCH) && !time.isAfter(MAX_OBSERVED_AT);
    }

    private static void validateNumber(int observationNo) {
        if (observationNo < 0 || observationNo >= HtmlSnapshotCollector.MAX_SNAPSHOTS) {
            throw SnapshotFailure.invalid();
        }
    }

}
