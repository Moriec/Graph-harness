package dev.graphharness.kernel;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/kernel/projects/{projectId}/runs/{runId}/delegation")
final class RunDelegationController {
    private final RunDelegation delegation;
    RunDelegationController(RunDelegation delegation) { this.delegation = delegation; }

    @GetMapping RunDelegation.Status status(@PathVariable String projectId, @PathVariable String runId) {
        return delegation.status(projectId, runId);
    }

    @PostMapping @ResponseStatus(HttpStatus.ACCEPTED)
    RunDelegation.Status start(@PathVariable String projectId, @PathVariable String runId,
                               @RequestBody RunDelegation.Start request) {
        return delegation.start(projectId, runId, request);
    }

    @ExceptionHandler(KernelProblem.class) ResponseEntity<KernelController.Problem> problem(KernelProblem failure) {
        return KernelController.problem(failure);
    }
}
