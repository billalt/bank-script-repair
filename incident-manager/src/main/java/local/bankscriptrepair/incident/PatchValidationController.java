package local.bankscriptrepair.incident;

import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/v1/validation")
@ConditionalOnProperty(name = "incident.validation.enabled", havingValue = "true")
class PatchValidationController {
    record Submission(PatchValidation.Profile profile) {}

    private final PatchValidation jobs;
    private final byte[] operator;
    private final byte[] worker;

    PatchValidationController(PatchValidation jobs,
                              @Value("${incident.investigation.operator-token:}") String operator,
                              @Value("${incident.investigation.worker-token:}") String repairWorker,
                              @Value("${incident.validation.worker-token:}") String worker) {
        InvestigationContract.require(!operator.equals(worker) && !repairWorker.equals(worker));
        this.jobs = jobs;
        this.operator = InvestigationController.token(operator);
        this.worker = InvestigationController.token(worker);
    }

    @PostMapping("/{job}/submit")
    ResponseEntity<PatchValidation.Status> submit(@PathVariable("job") UUID job, HttpServletRequest request) {
        InvestigationController.authorize(request, operator);
        var input = InvestigationController.body(request, Submission.class);
        return InvestigationController.noStore(jobs.submit(job, input.profile()));
    }

    @PostMapping("/claim")
    ResponseEntity<PatchValidation.Claim> claim(HttpServletRequest request) {
        InvestigationController.authorize(request, worker);
        var claim = jobs.claim();
        return claim == null ? ResponseEntity.noContent().build() : InvestigationController.noStore(claim);
    }

    @PostMapping("/{job}/progress")
    ResponseEntity<PatchValidation.Status> progress(@PathVariable("job") UUID job, HttpServletRequest request) {
        InvestigationController.authorize(request, worker);
        return InvestigationController.noStore(jobs.progress(job,
                InvestigationController.body(request, PatchValidation.Progress.class)));
    }

    @PostMapping("/{job}/finish")
    ResponseEntity<PatchValidation.Status> finish(@PathVariable("job") UUID job, HttpServletRequest request) {
        InvestigationController.authorize(request, worker);
        return InvestigationController.noStore(jobs.finish(job,
                InvestigationController.body(request, PatchValidation.Finish.class)));
    }

    @GetMapping("/{job}/status")
    ResponseEntity<PatchValidation.Status> status(@PathVariable("job") UUID job, HttpServletRequest request) {
        InvestigationController.authorize(request, operator);
        return InvestigationController.noStore(jobs.status(job));
    }
}
