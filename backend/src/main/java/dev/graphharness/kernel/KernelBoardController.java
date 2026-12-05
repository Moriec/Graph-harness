package dev.graphharness.kernel;

import dev.graphharness.kernel.KernelBoard.BoardSnapshot;
import dev.graphharness.kernel.KernelBoard.NewTask;
import dev.graphharness.kernel.KernelBoard.Task;
import dev.graphharness.kernel.KernelBoard.WorkOffer;
import dev.graphharness.kernel.KernelBoard.WorkSession;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/kernel/projects/{projectId}")
final class KernelBoardController {
    private final KernelBoard board;

    KernelBoardController(KernelBoard board) {
        this.board = board;
    }

    @GetMapping("/board")
    BoardSnapshot snapshot(@PathVariable String projectId) {
        return board.snapshot(projectId);
    }

    @PostMapping("/runs/{runId}/tasks")
    @ResponseStatus(HttpStatus.CREATED)
    Task openTask(@PathVariable String projectId, @PathVariable String runId, @RequestBody NewTask input) {
        return board.openTask(projectId, runId, input);
    }

    @PostMapping("/tasks/{taskId}/claim")
    Task claim(@PathVariable String projectId, @PathVariable String taskId, @RequestBody Claim input) {
        return board.claim(projectId, taskId, input.commandId(), input.agentId());
    }

    @PostMapping("/tasks/{taskId}/transfer")
    Task proposeTransfer(@PathVariable String projectId, @PathVariable String taskId, @RequestBody Transfer input) {
        return board.proposeTransfer(projectId, taskId, input.commandId(), input.sessionId(), input.toAgentId());
    }

    @PostMapping("/tasks/{taskId}/complete")
    Task complete(@PathVariable String projectId, @PathVariable String taskId, @RequestBody Completion input) {
        return board.complete(projectId, taskId, input.commandId(), input.sessionId(), input.result());
    }

    @GetMapping("/agents/{agentId}/next-work")
    WorkOffer next(@PathVariable String projectId, @PathVariable String agentId,
                   @RequestParam(required = false) String comparisonRunId) {
        return board.dispatch(projectId, agentId, comparisonRunId);
    }

    @GetMapping("/sessions/{sessionId}/work")
    WorkSession work(@PathVariable String projectId, @PathVariable String sessionId) {
        return board.work(projectId, sessionId);
    }

    @PostMapping("/sessions/{sessionId}/work/begin")
    WorkSession begin(@PathVariable String projectId, @PathVariable String sessionId, @RequestBody Command input) {
        return board.beginTurn(projectId, sessionId, input.commandId());
    }

    @PostMapping("/sessions/{sessionId}/work/finish")
    WorkSession finish(@PathVariable String projectId, @PathVariable String sessionId, @RequestBody FinishTurn input) {
        return board.finishTurn(projectId, sessionId, input.commandId(), input.leaseId(), input.nextState());
    }

    @PostMapping("/sessions/{sessionId}/work/resume")
    WorkSession resume(@PathVariable String projectId, @PathVariable String sessionId, @RequestBody Resume input) {
        return board.resume(projectId, sessionId, input.commandId(), Boolean.TRUE.equals(input.reconcileUnknown()));
    }

    @ExceptionHandler(KernelProblem.class)
    ResponseEntity<KernelController.Problem> problem(KernelProblem failure) {
        return KernelController.problem(failure);
    }

    private record Command(String commandId) {}
    private record Claim(String commandId, String agentId) {}
    private record Transfer(String commandId, String sessionId, String toAgentId) {}
    private record Completion(String commandId, String sessionId, String result) {}
    private record FinishTurn(String commandId, String leaseId, String nextState) {}
    private record Resume(String commandId, Boolean reconcileUnknown) {}
}
