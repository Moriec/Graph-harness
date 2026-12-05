package dev.graphharness.kernel;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/kernel/projects/{project}/command-reviews")
final class CommandGateController {
    private final CommandGate gate;

    CommandGateController(CommandGate gate) {
        this.gate = gate;
    }

    @GetMapping
    List<CommandGate.Ticket> list(@PathVariable String project) {
        return gate.listForOwner(project);
    }

    @GetMapping("/{id}")
    CommandGate.Ticket ticket(@PathVariable String project, @PathVariable String id) {
        return gate.forOwner(project, id);
    }

    @GetMapping("/policy")
    CommandGate.Policy policy(@PathVariable String project) {
        return gate.currentPolicy(project);
    }

    @PutMapping("/policy")
    CommandGate.Policy save(@PathVariable String project, @RequestBody CommandGate.Policy rules) {
        return gate.setPolicy(project, rules);
    }

    record Decision(Boolean approve) {}

    @PostMapping("/{id}/decision")
    CommandGate.Ticket decide(
            @PathVariable String project, @PathVariable String id, @RequestBody Decision input) {
        if (input.approve() == null)
            throw KernelProblem.invalid("An explicit owner decision is required");
        return gate.decide(project, id, input.approve());
    }

    @ExceptionHandler(KernelProblem.class)
    ResponseEntity<KernelController.Problem> problem(KernelProblem e) {
        return ResponseEntity.status(e.status)
                .body(new KernelController.Problem(e.code, e.getMessage()));
    }
}
