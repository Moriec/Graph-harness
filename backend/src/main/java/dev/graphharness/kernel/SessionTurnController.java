package dev.graphharness.kernel;

import dev.graphharness.turn.HttpTurnGateway;
import dev.graphharness.turn.TurnLoop;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/kernel/projects/{project}/sessions/{session}/turns")
final class SessionTurnController {
    private final SessionTurns turns;
    private final HttpTurnGateway http;

    SessionTurnController(KernelStore store,@Value("${HARNESS_TURN_GATEWAY_URL:}") String url,
                          @Value("${HARNESS_TURN_GATEWAY_TOKEN:}") String token,
                          @Value("${harness.api.token}") String ownerToken,
                          @Value("${HARNESS_DEMO_TURNS:false}") boolean demo,
                          @Value("${HARNESS_KERNEL_DB_FILE:}") String database,
                          ObjectProvider<ComparisonBudgetAccess> comparisonBudgets) {
        if (!url.isBlank() && token.equals(ownerToken)) throw new IllegalArgumentException("Dedicated gateway token required");
        http = url.isBlank() ? null : new HttpTurnGateway(URI.create(url),token);
        var fixture = new DemoTurnGateway();
        List<AgentCapability> capabilities = database.isBlank() ? List.of() : List.of(
            new ProjectFileTools(new RunWorkspace(java.nio.file.Path.of(database).toAbsolutePath().getParent())));
        turns = new SessionTurns(store,r -> {
            if (demo && "fixture".equals(r.route().connectionId())) return fixture.complete(r);
            if (http == null) throw new TurnLoop.GatewayFailure("gateway_unavailable","not_sent",TurnLoop.Telemetry.unknown());
            return http.complete(r);
        }, capabilities, comparisonBudgets.getIfAvailable(() -> ComparisonBudgetAccess.UNAVAILABLE));
    }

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
    @PreDestroy void close() { if (http != null) http.close(); }
}
