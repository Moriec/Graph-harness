package dev.graphharness.kernel;

import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/kernel/projects/{projectId}/work-decisions")
final class WorkDecisionsController {
    record Overview(List<CommandGate.PendingCommand> commands, List<AcceptanceStore.PendingPatch> patches) {}

    private final CommandGate gate;
    private final AcceptanceStore acceptance;

    WorkDecisionsController(CommandGate gate, AcceptanceStore acceptance) {
        this.gate = gate;
        this.acceptance = acceptance;
    }

    @GetMapping
    Overview pending(@PathVariable String projectId) {
        return new Overview(gate.pendingOwnerCommands(projectId), acceptance.pendingOwnerPatches(projectId));
    }

    @ExceptionHandler(KernelProblem.class)
    ResponseEntity<KernelController.Problem> problem(KernelProblem failure) {
        return ResponseEntity.status(failure.status).body(new KernelController.Problem(failure.code, failure.getMessage()));
    }
}
