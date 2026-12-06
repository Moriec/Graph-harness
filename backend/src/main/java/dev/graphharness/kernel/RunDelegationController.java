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
        if (request.teamRequested()) throw KernelProblem.invalid("Use the team endpoint for a graph delegation");
        return delegation.start(projectId, runId, request);
    }

    @PostMapping("/team") @ResponseStatus(HttpStatus.ACCEPTED)
    RunDelegation.Status startTeam(@PathVariable String projectId, @PathVariable String runId,
                                   @RequestBody RunDelegation.Start request) {
        if (request.dispatcherId() == null || request.testerId() == null) {
            throw KernelProblem.invalid("Team delegation requires both a dispatcher and a tester");
        }
        return delegation.start(projectId, runId, request);
    }

    @PostMapping("/graph") @ResponseStatus(HttpStatus.ACCEPTED)
    RunDelegation.Status startGraph(@PathVariable String projectId, @PathVariable String runId,
                                    @RequestBody RunDelegation.GraphStart request) {
        return delegation.startGraph(projectId, runId, request);
    }

    record Retry(String commandId) {}

    @PostMapping("/graph/retry") @ResponseStatus(HttpStatus.ACCEPTED)
    RunDelegation.Status retry(@PathVariable String projectId, @PathVariable String runId, @RequestBody Retry input) {
        return delegation.retryGraph(projectId, runId, input.commandId());
    }

    @ExceptionHandler(KernelProblem.class) ResponseEntity<KernelController.Problem> problem(KernelProblem failure) {
        return KernelController.problem(failure);
    }
}
