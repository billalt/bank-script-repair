package local.bankscriptrepair.incident;

import java.io.IOException;
import local.bankscriptrepair.observability.RepairTelemetry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;

import static local.bankscriptrepair.incident.InvestigationContract.*;

@RestController
@RequestMapping("/internal/v1/investigation")
@ConditionalOnProperty(name = "incident.investigation.enabled", havingValue = "true")
class InvestigationController {
    static final class Retry {
        private UUID requestId;
        private Boolean providerReady;
        public Retry() {}
        Retry(UUID requestId) { this(requestId, false); }
        Retry(UUID requestId, Boolean providerReady) { this.requestId=requestId; this.providerReady=providerReady; }
        UUID requestId() { return requestId; }
        Boolean providerReady() { return providerReady; }
        public UUID getRequestId() { return requestId; }
        public void setRequestId(UUID value) { requestId=value; }
        public Boolean getProviderReady() { return providerReady; }
        public void setProviderReady(Boolean value) { providerReady=value; }
    }
    record Stop(StopReason reason) {}
    record LimitCode(String code) {}
    private final InvestigationQueue queue;
    private final InvestigationEvidence evidence;
    private final OperationalIds identifiers;
    private final byte[] worker;
    private final byte[] operator;
    private final Semaphore readers = new Semaphore(4);
    private RepairKnowledge knowledge;

    @Autowired(required = false)
    void configureKnowledge(RepairKnowledge knowledge) {
        this.knowledge = knowledge;
    }

    InvestigationController(InvestigationQueue queue, InvestigationEvidence evidence, OperationalIds identifiers,
                            @Value("${incident.investigation.worker-token:}") String worker,
                            @Value("${incident.investigation.operator-token:}") String operator) {
        require(!worker.equals(operator));
        this.worker = token(worker);
        this.operator = token(operator);
        this.queue = queue;
        this.evidence = evidence;
        this.identifiers = identifiers;
    }

    @PostMapping("/admit/{diagnosis}")
    ResponseEntity<InvestigationQueue.Admission> admit(@PathVariable("diagnosis") UUID diagnosis, HttpServletRequest request) {
        authorize(request, operator);
        return noStore(queue.display(queue.admit(diagnosis)));
    }

    @PostMapping("/retry/{job}")
    ResponseEntity<InvestigationQueue.Admission> retry(@PathVariable("job") UUID job, HttpServletRequest request) {
        authorize(request, operator);
        var retry = body(request, Retry.class);
        return noStore(queue.display(queue.retry(job, retry.requestId(), Boolean.TRUE.equals(retry.providerReady()))));
    }

    @PostMapping("/java-repair/retry/{job}")
    ResponseEntity<InvestigationQueue.Admission> retryRepair(@PathVariable("job") UUID job, HttpServletRequest request) {
        authorize(request, operator);
        var retry = body(request, Retry.class);
        return noStore(queue.display(queue.retryRepair(job, retry.requestId(), Boolean.TRUE.equals(retry.providerReady()))));
    }

    @GetMapping("/{id}/status")
    ResponseEntity<InvestigationQueue.Status> status(@PathVariable("id") String id, HttpServletRequest request) {
        authorize(request, operator);
        return noStore(queue.status(identifiers.uuid(OperationalIds.Kind.JOB, id)));
    }

    @PostMapping("/claim")
    ResponseEntity<byte[]> claim(HttpServletRequest request) {
        authorize(request, worker);
        var claimed = nextClaim(false);
        return claimed == null ? ResponseEntity.noContent().build() : claimResponse(claimed.claim());
    }

    @PostMapping("/java-repair/admit/{investigation}")
    ResponseEntity<InvestigationQueue.Admission> admitRepair(@PathVariable("investigation") UUID investigation,
                                                            HttpServletRequest request) {
        authorize(request, operator);
        return noStore(queue.display(queue.admitRepair(investigation)));
    }

    @GetMapping("/java-repair/{id}/package-preview")
    ResponseEntity<Map<String, Object>> packagePreview(@PathVariable("id") UUID id, HttpServletRequest request) {
        authorize(request, operator);
        var task = queue.previewPackage(id);
        var summary = new java.util.LinkedHashMap<>(Map.of("readinessStatus", task.readinessStatus(),
                "missingEvidence", task.missingEvidence(), "sourceRevision", task.sourceRevision(),
                "artifactDigest", task.artifactDigest(), "activationEpoch", task.activationEpoch(),
                "investigationId", task.investigationId(), "preparedReads", task.additionalEvidence().size(),
                "findingsDigest", task.findingsDigest(), "requirementResolutions", task.requirementResolutions()));
        if (task.parserCompatibility() != null) summary.put("parserCompatibility", task.parserCompatibility());
        return noStore(summary);
    }

    @GetMapping("/java-repair/{id}/candidate")
    ResponseEntity<JavaRepairWorkspace.Candidate> candidate(@PathVariable("id") UUID id, HttpServletRequest request) {
        authorize(request, operator);
        return noStore(queue.candidate(id));
    }

    @PostMapping("/java-repair/claim")
    ResponseEntity<byte[]> claimRepair(HttpServletRequest request) {
        authorize(request, worker);
        var claimed = nextClaim(true);
        return claimed == null ? ResponseEntity.noContent().build() : claimResponse(claimed);
    }

    private RepairClaim nextClaim(boolean repair) {
        for (var id : queue.candidates(repair)) {
            var claim = queue.claim(id);
            if (claim != null) return claim;
        }
        return null;
    }

    @PostMapping("/{id}/reserve")
    ResponseEntity<Ticket> reserve(@PathVariable("id") UUID id, HttpServletRequest request) {
        var lease = lease(request);
        return noStore(queue.reserve(id, lease, request.getContentLengthLong() == 0 ? null
                : body(request, InvestigationQueue.RequestBinding.class, 2048)));
    }

    @PostMapping("/knowledge/pending")
    ResponseEntity<?> pendingKnowledge(HttpServletRequest request) {
        authorize(request, worker);
        return noStore(knowledge().pending(body(request, RepairKnowledge.Model.class)));
    }

    @PostMapping("/knowledge/{id}/store")
    ResponseEntity<?> storeKnowledge(@PathVariable("id") UUID id, HttpServletRequest request) {
        authorize(request, worker);
        boolean stored = knowledge().store(id, body(request, RepairKnowledge.Store.class, 16384));
        if (stored && RepairTelemetry.enabled()) {
            try (var span = RepairTelemetry.linked("knowledge.indexed", RepairTelemetry.anchor("candidate", id))) {
                span.identity(identifiers.display(OperationalIds.Kind.CANDIDATE, id), id);
            } catch (RuntimeException ignored) {
                // A successful knowledge write is already durable.
            }
        }
        return noStore(Map.of("stored", stored));
    }

    @PostMapping("/{id}/knowledge")
    ResponseEntity<?> knowledgeContext(@PathVariable("id") UUID id, HttpServletRequest request) {
        var lease = lease(request);
        return noStore(knowledge().context(id, lease, body(request, RepairKnowledge.Embedding.class, 16384)));
    }

    private RepairKnowledge knowledge() {
        if (knowledge == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return knowledge;
    }

    @PostMapping("/{id}/record")
    ResponseEntity<Rejection> record(@PathVariable("id") UUID id, HttpServletRequest request) {
        var lease = lease(request);
        var rejected = queue.record(id, lease, body(request, Decision.class));
        return rejected == null ? ResponseEntity.noContent().build() : noStore(rejected);
    }

    @PostMapping("/{id}/advance")
    ResponseEntity<byte[]> advance(@PathVariable("id") UUID id, HttpServletRequest request) {
        var lease = lease(request);
        var input = body(request, Advance.class);
        require(input.ticket() != null);
        if (!readers.tryAcquire()) throw unavailable();
        try {
            var work = queue.work(id, lease, input.ticket());
            if (work.turn().receipt() != null) return jsonResponse(InvestigationQueue.receiptBytes(work.turn().receipt()));
            var action = work.turn().action();
            var receipt = action.tool() == Tool.SUBMIT_PATCH
                    ? JavaRepairWorkspace.receipt("e" + work.turn().step(), action)
                    : evidence.execute(work);
            return jsonResponse(InvestigationQueue.receiptBytes(queue.complete(id, lease, work.turn().ticket(), receipt)));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } finally {
            readers.release();
        }
    }

    @PostMapping("/{id}/stop")
    ResponseEntity<Void> stop(@PathVariable("id") UUID id, HttpServletRequest request) {
        var stop = body(request, Stop.class);
        queue.stop(id, lease(request), stop.reason());
        return ResponseEntity.noContent().build();
    }

    private Lease lease(HttpServletRequest request) {
        authorize(request, worker);
        try {
            String id = request.getHeader("Investigation-Lease");
            String fence = request.getHeader("Investigation-Fence");
            require(id != null && id.length() == 36 && fence != null && fence.matches("[1-5]"));
            UUID key = UUID.fromString(id);
            require(id.equals(key.toString()));
            return new Lease(key, Long.parseLong(fence));
        } catch (IllegalArgumentException invalid) {
            throw RepairQueue.invalid();
        }
    }

    static byte[] token(String token) {
        require(token.matches("[A-Za-z0-9_-]{32,256}"));
        return ("Bearer " + token).getBytes(StandardCharsets.US_ASCII);
    }

    static void authorize(HttpServletRequest request, byte[] expected) {
        var headers = request.getHeaders("Authorization");
        String header = headers.hasMoreElements() ? headers.nextElement() : null;
        if (headers.hasMoreElements() || header == null || header.length() > 263
                || !MessageDigest.isEqual(header.getBytes(StandardCharsets.UTF_8), expected))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }

    static <T> T body(HttpServletRequest request, Class<T> type) {
        return body(request, type, 8192);
    }

    static <T> T body(HttpServletRequest request, Class<T> type, int limit) {
        try {
            byte[] bytes = request.getInputStream().readNBytes(limit + 1);
            if (bytes.length > limit) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
            T payload = FailureEvent.JSON.readValue(FailureEvent.utf8(bytes), type);
            require(payload != null);
            return payload;
        } catch (IOException | JacksonException error) {
            throw RepairQueue.invalid();
        }
    }

    private ResponseEntity<byte[]> claimResponse(Object claim) {
        byte[] encoded = FailureEvent.JSON.writeValueAsBytes(claim);
        if (encoded.length > CLAIM_RESPONSE_BYTES)
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "TRANSPORT_RESPONSE_LIMIT");
        var job = claim instanceof InvestigationContract.RepairClaim coding ? coding.claim() : (InvestigationContract.Claim) claim;
        String display = queue.observeClaim(job.job(), job.lease().fence());
        if (display == null) return jsonResponse(encoded);
        return ResponseEntity.ok().contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .header("Cache-Control", "no-store").header("X-Repair-Operational-Id", display).body(encoded);
    }

    private static ResponseEntity<byte[]> jsonResponse(byte[] encoded) {
        return ResponseEntity.ok().contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .header("Cache-Control", "no-store").body(encoded);
    }

    static <T> ResponseEntity<T> noStore(T value) {
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(value);
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String,String>> failure(ResponseStatusException error) {
        var response = ResponseEntity.status(error.getStatusCode()).header("Cache-Control", "no-store");
        if (error instanceof DecisionRejected rejected) {
            response.header("Investigation-Diagnostic", rejected.diagnostic.name());
            return response.body(Map.of("code", rejected.diagnostic.name()));
        }
        String reason = error.getReason();
        if ("TRANSPORT_RESPONSE_LIMIT".equals(reason) || "LEASE_EXPIRED".equals(reason)
                || "ABSOLUTE_DEADLINE_EXCEEDED".equals(reason))
            return response.header("Investigation-Diagnostic", reason).body(Map.of("code", reason));
        return response.body(Map.of("code", "INVESTIGATION_REQUEST_REJECTED"));
    }

    @ExceptionHandler(InvestigationQueue.LimitExceeded.class)
    ResponseEntity<LimitCode> limit(InvestigationQueue.LimitExceeded error) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).header("Cache-Control", "no-store")
                .body(new LimitCode(error.code));
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
    }
}
