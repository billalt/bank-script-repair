package local.bankscriptrepair.incident;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.node.ObjectNode;

@RestController
@RequestMapping("/internal/v1/review")
@ConditionalOnProperty(name = "incident.review.enabled", havingValue = "true")
class PatchReviewController {
    private final PatchReview review;
    private final Map<String, byte[]> reviewers = new LinkedHashMap<>();
    private final byte[] publisher;

    PatchReviewController(PatchReview review,
                          @Value("${incident.review.reviewers:}") String reviewerConfig,
                          @Value("${incident.review.publisher-token:}") String publisher,
                          @Value("${incident.investigation.operator-token:}") String operator,
                          @Value("${incident.investigation.worker-token:}") String repair,
                          @Value("${incident.validation.worker-token:}") String validator) {
        this.review = review;
        var reserved = List.of(operator, repair, validator);
        InvestigationContract.require(!reserved.contains(publisher));
        this.publisher = InvestigationController.token(publisher);
        InvestigationContract.require(reviewerConfig.length() <= 4096);
        for (String entry : reviewerConfig.split(",")) {
            var parts = entry.split(":", -1);
            InvestigationContract.require(parts.length == 2 && parts[0].matches("[A-Za-z0-9_.-]{1,64}")
                    && !parts[1].equals(publisher) && !reserved.contains(parts[1]));
            var token = InvestigationController.token(parts[1]);
            InvestigationContract.require(!reviewers.containsKey(parts[0])
                    && reviewers.values().stream().noneMatch(value -> MessageDigest.isEqual(value, token)));
            reviewers.put(parts[0], token);
        }
        InvestigationContract.require(!reviewers.isEmpty());
    }

    @GetMapping
    ResponseEntity<List<PatchReview.Entry>> queue(HttpServletRequest request) {
        reviewer(request);
        return InvestigationController.noStore(review.queue());
    }

    @GetMapping("/{job}")
    ResponseEntity<PatchReview.Detail> detail(@PathVariable("job") String reference, HttpServletRequest request) {
        reviewer(request);
        return InvestigationController.noStore(review.detail(review.candidateUuid(reference)));
    }

    @GetMapping("/{job}/patch")
    ResponseEntity<byte[]> patch(@PathVariable("job") String reference, HttpServletRequest request) {
        reviewer(request);
        var candidate = review.patch(review.candidateUuid(reference));
        return ResponseEntity.ok().header("Cache-Control", "no-store")
                .header("Content-Type", "application/octet-stream")
                .header("Content-Disposition", "attachment; filename=\"repair-" + reference + ".patch\"")
                .header("X-Patch-SHA256", candidate.diffSha256())
                .header("X-Source-Commit", candidate.source().commit())
                .body(candidate.diff().getBytes(StandardCharsets.UTF_8));
    }

    @GetMapping(value = "/{job}/source", produces = "text/plain;charset=UTF-8")
    ResponseEntity<byte[]> source(@PathVariable("job") String reference, @RequestParam("path") String path,
                                  HttpServletRequest request) {
        reviewer(request);
        var bytes = review.pinnedSource(review.candidateUuid(reference), path).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 262144) throw RepairQueue.invalid();
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(bytes);
    }

    @PostMapping("/{job}/revalidate")
    ResponseEntity<PatchValidation.Status> revalidate(@PathVariable("job") UUID job, HttpServletRequest request) {
        reviewer(request);
        return InvestigationController.noStore(review.revalidate(job,
                InvestigationController.body(request, PatchReview.Repeat.class)));
    }

    @PostMapping("/{job}/revision")
    ResponseEntity<PatchValidation.Status> revise(@PathVariable("job") UUID job, HttpServletRequest request) {
        reviewer(request);
        return InvestigationController.noStore(review.revise(job,
                InvestigationController.body(request, PatchReview.Change.class, 65536)));
    }

    @PostMapping("/{job}/decision")
    ResponseEntity<PatchReview.Approval> decide(@PathVariable("job") UUID job, HttpServletRequest request) {
        String reviewer = reviewer(request);
        var body = InvestigationController.body(request, ObjectNode.class);
        if (!body.has("comment")) body.putNull("comment");
        if (!body.has("publicationMode")) body.putNull("publicationMode");
        if (!body.has("publicationRepository")) body.putNull("publicationRepository");
        try {
            var approval = review.decide(job, reviewer, FailureEvent.JSON.treeToValue(body, PatchReview.Decide.class));
            review.observe("review.decision", job, "validation:" + job, approval.run(),
                    approval.decision() == PatchReview.Decision.APPROVE ? "ok" : "rejected");
            return InvestigationController.noStore(approval);
        } catch (JacksonException badBody) {
            throw RepairQueue.invalid();
        }
    }

    @PostMapping("/{job}/publication/retry")
    ResponseEntity<PatchReview.Approval> retry(@PathVariable("job") UUID job, HttpServletRequest request) {
        reviewer(request);
        return InvestigationController.noStore(review.retry(job));
    }

    @PostMapping("/publisher/claim")
    ResponseEntity<PatchReview.Publication> claim(HttpServletRequest request,
            @RequestParam(name = "mode", defaultValue = "SIMULATED") PatchReview.PublicationMode mode,
            @RequestParam(name = "repository", required = false) String repository) {
        InvestigationController.authorize(request, publisher);
        if (!review.acceptsPublisher(mode, repository)) return ResponseEntity.noContent().build();
        for (var job : review.publicationQueue()) {
            var claim = review.claim(job);
            if (claim != null) return InvestigationController.noStore(claim);
        }
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/publisher/{job}/verify")
    ResponseEntity<Void> verify(@PathVariable("job") UUID job, HttpServletRequest request) {
        InvestigationController.authorize(request, publisher);
        review.verifyPublication(job, InvestigationController.body(request, PatchReview.Lease.class).key());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/publisher/{job}/finish")
    ResponseEntity<PatchReview.Approval> finish(@PathVariable("job") UUID job, HttpServletRequest request) {
        InvestigationController.authorize(request, publisher);
        var publication = review.finish(job, InvestigationController.body(request, PatchReview.Published.class));
        review.observe("publisher.finish", job, "validation:" + job, publication.run(),
                "PUBLISHED".equals(publication.publicationState()) ? "ok" : "failed");
        return InvestigationController.noStore(publication);
    }

    private String reviewer(HttpServletRequest request) {
        var headers = request.getHeaders("Authorization");
        String header = headers.hasMoreElements() ? headers.nextElement() : null;
        if (header == null || header.length() > 263 || headers.hasMoreElements())
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        byte[] value = header.getBytes(StandardCharsets.UTF_8);
        return reviewers.entrySet().stream().filter(entry -> MessageDigest.isEqual(entry.getValue(), value))
                .map(Map.Entry::getKey).findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
    }
}
