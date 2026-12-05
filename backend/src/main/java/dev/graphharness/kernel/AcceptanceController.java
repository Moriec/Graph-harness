package dev.graphharness.kernel;

import static dev.graphharness.kernel.AcceptanceModels.*;

import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/kernel/projects/{projectId}/runs/{runId}/acceptance")
final class AcceptanceController {
    private final AcceptanceStore acceptance;

    AcceptanceController(AcceptanceStore acceptance) {
        this.acceptance = acceptance;
    }

    @GetMapping
    Snapshot snapshot(@PathVariable String projectId, @PathVariable String runId) {
        return acceptance.snapshot(projectId, runId);
    }

    @PutMapping("/criteria")
    Criteria criteria(@PathVariable String projectId, @PathVariable String runId, @RequestBody SetCriteria input) {
        return acceptance.setCriteria(projectId, runId, input);
    }

    @PostMapping("/patches")
    Patch patch(@PathVariable String projectId, @PathVariable String runId, @RequestBody PublishPatch input) {
        return acceptance.publishPatch(projectId, runId, input);
    }

    @PostMapping("/reports")
    CheckOutcome report(@PathVariable String projectId, @PathVariable String runId, @RequestBody RecordReport input) {
        return acceptance.recordReport(projectId, runId, input);
    }

    @PostMapping("/rounds")
    Round open(@PathVariable String projectId, @PathVariable String runId, @RequestBody OpenRound input) {
        return acceptance.openRound(projectId, runId, input);
    }

    @PostMapping("/rounds/{roundId}/votes")
    Round vote(@PathVariable String projectId, @PathVariable String runId, @PathVariable String roundId,
               @RequestBody CastVote input) {
        return acceptance.vote(projectId, runId, roundId, input);
    }

    @GetMapping("/rounds/{roundId}/sessions/{sessionId}")
    ReviewContext context(@PathVariable String projectId, @PathVariable String runId, @PathVariable String roundId,
                          @PathVariable String sessionId) {
        return acceptance.reviewContext(projectId, runId, roundId, sessionId);
    }

    @PostMapping("/apply")
    Application apply(@PathVariable String projectId, @PathVariable String runId, @RequestBody ConfirmApply input) {
        return acceptance.apply(projectId, runId, input);
    }

    @ExceptionHandler(KernelProblem.class)
    ResponseEntity<KernelController.Problem> problem(KernelProblem failure) {
        return ResponseEntity.status(failure.status).body(new KernelController.Problem(failure.code, failure.getMessage()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<KernelController.Problem> invalidJson() {
        return problem(KernelProblem.invalid("Request must contain valid JSON"));
    }
}
