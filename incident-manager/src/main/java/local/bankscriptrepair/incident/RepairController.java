package local.bankscriptrepair.incident;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;

import jakarta.servlet.http.HttpServletRequest;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import tools.jackson.core.JacksonException;

@RestController
@RequestMapping("/internal/v1/repair")
@ConditionalOnProperty(name = "incident.repair.enabled", havingValue = "true")
class RepairController {
    private final RepairQueue queue;
    private final RepairEvidence evidence;
    private final SnapshotEvidenceClient snapshots;
    private final byte[] authorization;
    private final MeterRegistry metrics;
    private final Semaphore readers = new Semaphore(4);

    RepairController(RepairQueue queue, RepairEvidence evidence, SnapshotEvidenceClient snapshots,
                     MeterRegistry metrics,
                     @Value("${incident.repair.token:}") String token) {
        if (!token.matches("[A-Za-z0-9_-]{32,256}")) throw new IllegalArgumentException("Invalid repair API token");
        this.queue = queue;
        this.evidence = evidence;
        this.snapshots = snapshots;
        this.metrics = metrics;
        authorization = ("Bearer " + token).getBytes(StandardCharsets.US_ASCII);
    }

    record Reservation(RepairQueue.Stage stage, String viewDigest) {}
    record Stop(String reason) {}
    record Receipt(String patchDigest) {}

    @Scheduled(fixedDelay = 10000)
    void recoverExpired() {
        for (String artifact : queue.expiredSlots()) queue.recover(artifact);
    }

    @PostMapping("/claim")
    ResponseEntity<RepairQueue.Claim> claim(HttpServletRequest request) {
        authorize(request);
        for (UUID id : queue.candidates()) {
            var claim = queue.claim(id);
            if (claim != null) {
                metrics.counter("incident.repair.requests", "action", "claim").increment();
                return ResponseEntity.ok().header("Cache-Control", "no-store").body(claim);
            }
        }
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{id}/evidence")
    ResponseEntity<RepairEvidence.Material> evidence(@PathVariable("id") UUID id, HttpServletRequest request) {
        var lease = lease(request);
        var material = open(id, lease);
        queue.bindView(id, lease, material.viewDigest());
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(material);
    }

    @PostMapping("/{id}/renew")
    ResponseEntity<Void> renew(@PathVariable("id") UUID id, HttpServletRequest request) {
        queue.renew(id, lease(request));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/reserve")
    RepairQueue.Ticket reserve(@PathVariable("id") UUID id, HttpServletRequest request) {
        var lease = lease(request);
        var body = body(request, Reservation.class);
        var ticket = queue.reserve(id, lease, body.stage(), body.viewDigest());
        metrics.counter("incident.repair.requests", "action", "reserve").increment();
        return ticket;
    }

    @PostMapping("/{id}/result")
    ResponseEntity<Void> result(@PathVariable("id") UUID id, HttpServletRequest request) {
        var lease = lease(request);
        var result = body(request, RepairQueue.ModelResult.class);
        queue.result(id, lease, result);
        metrics.counter("incident.repair.model_results", "outcome", result.outcome().name()).increment();
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/stop")
    ResponseEntity<Void> stop(@PathVariable("id") UUID id, HttpServletRequest request) {
        var lease = lease(request);
        var reason = body(request, Stop.class).reason();
        if (reason == null) throw RepairQueue.invalid();
        queue.stop(id, lease, reason);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/publish")
    Receipt publish(@PathVariable("id") UUID id, HttpServletRequest request) {
        var lease = lease(request);
        var prior = queue.receipt(id, lease);
        if (prior != null) return new Receipt(prior);
        var material = open(id, lease);
        if (!material.repairable()) throw RepairQueue.conflict();
        var digest = queue.publish(id, lease, material.viewDigest(), RepairEvidence.patch(material));
        metrics.counter("incident.repair.requests", "action", "publish").increment();
        return new Receipt(digest);
    }

    private RepairEvidence.Material open(UUID id, RepairQueue.Lease lease) {
        if (!readers.tryAcquire()) throw unavailable();
        try {
            var pin = queue.pin(id, lease);
            return evidence.open(pin.input(), pin.inputDigest(), pin.policyDigest(), snapshots);
        } catch (SnapshotEvidenceClient.EvidenceFailure error) {
            if (error.fault == SnapshotEvidenceClient.Fault.UNAVAILABLE) throw unavailable();
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
        } catch (IOException | IllegalArgumentException error) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } finally {
            readers.release();
        }
    }

    private void authorize(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || header.length() > 263
                || !MessageDigest.isEqual(authorization, header.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
    }

    private RepairQueue.Lease lease(HttpServletRequest request) {
        authorize(request);
        try {
            var key = request.getHeader("Repair-Lease");
            if (key == null || key.length() != 36) throw RepairQueue.invalid();
            long fence = Long.parseLong(request.getHeader("Repair-Fence"));
            if (fence < 1) throw RepairQueue.invalid();
            return new RepairQueue.Lease(UUID.fromString(key), fence);
        } catch (IllegalArgumentException error) {
            throw RepairQueue.invalid();
        }
    }

    private static <T> T body(HttpServletRequest request, Class<T> type) {
        try {
            byte[] bytes = request.getInputStream().readNBytes(8193);
            if (bytes.length > 8192) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
            T decoded = FailureEvent.JSON.readValue(FailureEvent.utf8(bytes), type);
            if (decoded == null) throw RepairQueue.invalid();
            return decoded;
        } catch (IOException | JacksonException error) {
            throw RepairQueue.invalid();
        }
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> failure(ResponseStatusException error) {
        String code = error.getReason();
        return ResponseEntity.status(error.getStatusCode()).body(Map.of("code",
                code != null && Set.of("JOB_MODEL_BUDGET","GLOBAL_MODEL_BUDGET").contains(code)
                        ? code : "REPAIR_REQUEST_REJECTED"));
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
    }
}
