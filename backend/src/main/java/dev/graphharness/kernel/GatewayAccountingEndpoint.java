package dev.graphharness.kernel;

import dev.graphharness.kernel.GatewayAccounting.BudgetPolicy;
import dev.graphharness.kernel.GatewayAccounting.BudgetView;
import dev.graphharness.kernel.GatewayAccounting.Charge;
import dev.graphharness.kernel.GatewayAccounting.ComparisonCallBudget;
import dev.graphharness.kernel.GatewayAccounting.Entry;
import dev.graphharness.kernel.GatewayAccounting.RoutePolicy;
import dev.graphharness.kernel.GatewayAccounting.UsageEvidence;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** Owner API. The dedicated inference credential is not accepted by the kernel auth filter. */
@RestController
@RequestMapping("/api/v1/kernel/gateway-usage")
final class GatewayAccountingEndpoint {
    private final GatewayAccounting accounting;
    private final KernelStore store;

    GatewayAccountingEndpoint(GatewayAccounting accounting, KernelStore store) {
        this.accounting = accounting;
        this.store = store;
    }

    @GetMapping("/budget")
    ResponseEntity<BudgetView> budget(@RequestParam String projectId, @RequestParam(required = false) String runId) {
        verifyScope(projectId, runId);
        var view = accounting.budget(projectId, runId);
        return view == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(view);
    }

    record BudgetEdit(String projectId, String runId, long expectedVersion, Long tokenLimit,
                      GatewayAccounting.MoneyLimit moneyLimit, JsonNode callLimit) {}

    @PutMapping("/budget")
    Map<String, Long> budget(@RequestBody BudgetEdit body) {
        verifyScope(body.projectId(), body.runId());
        // A missing field is a legacy edit. Explicit JSON null clears the call limit.
        var calls = body.callLimit();
        if (calls != null && !calls.isNull() && (!calls.isIntegralNumber() || !calls.canConvertToLong()))
            throw KernelProblem.invalid("Call limit must be a nonnegative integer or null");
        var policy = new BudgetPolicy(body.projectId(), body.runId(), body.expectedVersion(), body.tokenLimit(),
            body.moneyLimit(), calls == null || calls.isNull() ? null : calls.longValue());
        return Map.of("version", accounting.register(policy, calls != null));
    }

    private void verifyScope(String projectId, String runId) {
        var snapshot = store.snapshot(projectId);
        if (runId != null && snapshot.runs().stream().noneMatch(run -> run.id().equals(runId))) {
            throw KernelProblem.missing("Run");
        }
    }

    record ComparisonScope(String projectId, String runId) {}

    @GetMapping("/comparison-budget")
    ResponseEntity<ComparisonCallBudget> comparisonBudget(@RequestParam String projectId, @RequestParam String runId) {
        var budget = accounting.comparisonCallBudget(projectId, runId);
        return budget == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(budget);
    }

    @PutMapping("/comparison-budget")
    ResponseEntity<Void> comparisonBudget(@RequestBody ComparisonScope scope) {
        accounting.registerComparison(scope.projectId(), scope.runId());
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/route")
    void route(@RequestBody RoutePolicy body) {
        accounting.putRoute(body);
    }

    @GetMapping("/calls")
    List<Entry> calls(@RequestParam(required = false) String projectId, @RequestParam(required = false) String connectionId,
                      @RequestParam(required = false) String runId, @RequestParam(required = false) Instant from,
                      @RequestParam(required = false) Instant until, @RequestParam(defaultValue = "100") int limit) {
        if (limit < 1 || limit > 1000) throw KernelProblem.invalid("Limit must be between 1 and 1000");
        return accounting.entries().reversed().stream()
            .filter(entry -> projectId == null || projectId.equals(entry.invocation().projectId()))
            .filter(entry -> connectionId == null || connectionId.equals(entry.invocation().connectionId()))
            .filter(entry -> runId == null || runId.equals(entry.invocation().runId()))
            .filter(entry -> from == null || !entry.observedAt().isBefore(from))
            .filter(entry -> until == null || entry.observedAt().isBefore(until))
            .limit(limit).toList();
    }

    @PutMapping("/calls/{requestId}/usage")
    Entry usage(@PathVariable String requestId, @RequestBody UsageEvidence body) {
        return accounting.reconcileUsage(requestId, body);
    }

    @PutMapping("/calls/{requestId}/billing")
    Entry bill(@PathVariable String requestId, @RequestBody Charge body) {
        return accounting.reconcile(requestId, body);
    }

    @ExceptionHandler(GatewayAccounting.Refusal.class)
    ResponseEntity<KernelController.Problem> refusal(GatewayAccounting.Refusal failure) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(new KernelController.Problem(failure.getMessage(), "Gateway accounting rejected the operation"));
    }

    @ExceptionHandler(KernelProblem.class)
    ResponseEntity<KernelController.Problem> problem(KernelProblem failure) {
        return ResponseEntity.status(failure.status).body(new KernelController.Problem(failure.code, failure.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<KernelController.Problem> invalid() {
        return ResponseEntity.badRequest().body(new KernelController.Problem("invalid_request", "Invalid gateway accounting request"));
    }
}
