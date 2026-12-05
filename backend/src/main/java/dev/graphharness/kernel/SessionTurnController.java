package dev.graphharness.kernel;

import dev.graphharness.turn.TurnLoop;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/kernel/projects/{project}/sessions/{session}/turns")
final class SessionTurnController {
    private final SessionTurns turns;
    SessionTurnController(SessionTurns turns) { this.turns=turns; }

    @PostMapping SessionTurns.Outcome execute(@PathVariable String project,@PathVariable String session,
                                               @RequestBody SessionTurns.Input input) {
        return turns.execute(project,session,input);
    }
    @GetMapping("/history") List<TurnLoop.Message> history(@PathVariable String project,@PathVariable String session) {
        return turns.history(project,session);
    }
    @PostMapping("/{command}/cancel") ResponseEntity<Void> cancel(@PathVariable String project,
            @PathVariable String session,@PathVariable String command) {
        return turns.cancel(project,session,command) ? ResponseEntity.accepted().build() : ResponseEntity.notFound().build();
    }
    @ExceptionHandler(KernelProblem.class) ResponseEntity<KernelController.Problem> problem(KernelProblem e) {
        return ResponseEntity.status(e.status).body(new KernelController.Problem(e.code,e.getMessage()));
    }
}
