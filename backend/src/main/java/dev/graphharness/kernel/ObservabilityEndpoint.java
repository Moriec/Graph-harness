package dev.graphharness.kernel;

import static dev.graphharness.kernel.UsageObservability.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/api/v1/kernel/observability")
final class ObservabilityEndpoint {
    private static final JsonMapper JSON = new JsonMapper();
    private static final int MAX_REPORT_BYTES = 2 * 1024 * 1024;
    private final TurnObservationStore store;
    private final Path gatewayReport;
    private final GatewayAccounting accounting;

    ObservabilityEndpoint(KernelStore kernel, String report) {
        this(kernel, new GatewayAccounting(kernel), report);
    }

    @Autowired
    ObservabilityEndpoint(KernelStore kernel, GatewayAccounting accounting,
                          @Value("${HARNESS_GATEWAY_USAGE_REPORT:}") String report) {
        store = new TurnObservationStore(kernel);
        this.accounting = accounting;
        gatewayReport = report.isBlank() ? null : Path.of(report);
    }

    record GatewayReport(String source, List<CallUsage> calls, List<ProviderQuota> providerQuotas, List<Budget> budgets) {
        GatewayReport {
            if (source == null || source.isBlank()) throw new IllegalArgumentException("Report source is required");
            calls = calls == null ? List.of() : List.copyOf(calls);
            providerQuotas = providerQuotas == null ? List.of() : List.copyOf(providerQuotas);
            budgets = budgets == null ? List.of() : List.copyOf(budgets);
        }
    }

    record SummaryView(String gatewaySource, String gatewayState, List<String> connections, Summary summary) {}

    @GetMapping("/summary")
    SummaryView summary(@RequestParam(required = false) String projectId,
                        @RequestParam(required = false) String connectionId,
                        @RequestParam(required = false) String runId,
                        @RequestParam(required = false) Instant from,
                        @RequestParam(required = false) Instant until) {
        GatewayReport report = readReport();
        var calls = new LinkedHashMap<String, CallUsage>();
        var quotas = new ArrayList<ProviderQuota>();
        for (var entry : store.gatewaySpans()) {
            var span = entry.span();
            var context = entry.context();
            var telemetry = span.telemetry();
            if (telemetry == null) continue;
            if (context.connectionId() != null) {
                for (var quota : telemetry.quotas()) {
                    quotas.add(new ProviderQuota(context.connectionId(), quota.scope(), quota.window(), quota.unit(),
                        quota.remaining(), quota.observedAt(), quota.resetsAt()));
                }
            }
            if (!"sent".equals(span.dispatch())) continue;
            var usage = telemetry.usage();
            Long input = usage.inputTokens();
            Long cached = usage.cachedInputTokens();
            if (input != null && cached != null && cached > input) cached = null;
            var model = telemetry.model() == null ? context.model() : telemetry.model();
            calls.put(span.id(), new CallUsage(span.id(), context.projectId(), context.runId(), context.connectionId(),
                model, span.startedAt(), input, cached, usage.outputTokens(), null));
        }
        var ledger = accounting.entries();
        var budgets = new ArrayList<Budget>();
        addManagedBudgets(budgets);
        for (var entry : ledger) {
            var usage = entry.measurement();
            if (usage == null || "not_sent".equals(usage.dispatch())) continue;
            var call = entry.invocation();
            var amount = entry.charge();
            var charge = amount == null ? null : new Charge(amount.currency(), amount.amountMicros().movePointLeft(6),
                amount.kind() + ": " + amount.source());
            var model = usage.reportedModel() == null ? call.model() : usage.reportedModel();
            calls.put(call.requestId(), new CallUsage(call.requestId(), call.projectId(), call.runId(), call.connectionId(),
                model, entry.observedAt(), usage.inputTokens(), usage.cachedInputTokens(), usage.outputTokens(), charge));
            for (var quota : usage.observedQuotas()) {
                quotas.add(new ProviderQuota(call.connectionId(), quota.scope(), quota.window(), quota.unit(),
                    quota.remaining(), quota.observedAt(), quota.resetsAt()));
            }
        }
        if (report != null) {
            var external = new LinkedHashMap<String, CallUsage>();
            var conflicts = new HashSet<String>();
            for (var call : report.calls()) {
                var previous = external.putIfAbsent(call.requestId(), call);
                if (previous != null && !previous.equals(call)) conflicts.add(call.requestId());
            }
            conflicts.forEach(external::remove);
            var managedIds = ledger.stream().map(entry -> entry.invocation().requestId()).collect(java.util.stream.Collectors.toSet());
            external.forEach((id, call) -> {
                if (!managedIds.contains(id)) calls.merge(id, call, ObservabilityEndpoint::combine);
            });
            quotas.addAll(report.providerQuotas());
            budgets.addAll(report.budgets());
        }
        var filter = new Filter(projectId, connectionId, runId, from, until);
        var connections = calls.values().stream()
            .filter(call -> projectId == null || projectId.equals(call.projectId()))
            .map(CallUsage::connectionId).filter(Objects::nonNull)
            .distinct().sorted().toList();
        String source = report == null ? null : report.source();
        String state = report != null ? "loaded" : gatewayReport == null ? "not_configured" : "unavailable";
        if (!ledger.isEmpty()) {
            source = source == null ? "Managed LiteLLM" : "Managed LiteLLM, " + source;
            if (gatewayReport == null) state = "loaded";
        }
        return new SummaryView(source, state, connections, summarize(List.copyOf(calls.values()), quotas, budgets, filter));
    }

    private void addManagedBudgets(List<Budget> target) {
        for (var view : accounting.budgets()) {
            var policy = view.policy();
            if (policy.tokenLimit() != null) {
                target.add(new Budget(policy.projectId(), policy.runId(), "tokens", java.math.BigDecimal.valueOf(policy.tokenLimit()),
                    view.remaining().tokens(), "Managed LiteLLM"));
            }
            var money = policy.moneyLimit();
            if (money != null) {
                target.add(new Budget(policy.projectId(), policy.runId(), money.currency(),
                    java.math.BigDecimal.valueOf(money.amountMicros(), 6),
                    view.remaining().money() == null ? null : view.remaining().money().movePointLeft(6), "Managed LiteLLM"));
            }
        }
    }

    private static CallUsage combine(CallUsage observed, CallUsage reported) {
        if (conflicts(observed.projectId(), reported.projectId()) || conflicts(observed.runId(), reported.runId())
            || conflicts(observed.connectionId(), reported.connectionId())) {
            return observed;
        }
        Long input = value(reported.inputTokens(), observed.inputTokens());
        Long cached = value(reported.cachedInputTokens(), observed.cachedInputTokens());
        if (input != null && cached != null && cached > input) cached = null;
        return new CallUsage(observed.requestId(), value(observed.projectId(), reported.projectId()),
            value(observed.runId(), reported.runId()), value(observed.connectionId(), reported.connectionId()),
            value(reported.model(), observed.model()), observed.observedAt(),
            input, cached,
            value(reported.outputTokens(), observed.outputTokens()), reported.charge());
    }

    private static boolean conflicts(String observed, String reported) {
        return observed != null && reported != null && !observed.equals(reported);
    }

    private static <T> T value(T preferred, T fallback) {
        return preferred == null ? fallback : preferred;
    }

    @GetMapping("/traces")
    List<TurnObservationStore.Trace> traces(@RequestParam String projectId, @RequestParam String runId) {
        return store.traces(projectId, runId);
    }

    @GetMapping("/checks")
    List<TurnObservationStore.CheckTrace> checks(@RequestParam String projectId, @RequestParam String runId) {
        return store.checks(projectId, runId);
    }

    private GatewayReport readReport() {
        if (gatewayReport == null) return null;
        try (var input = Files.newInputStream(gatewayReport)) {
            var data = input.readNBytes(MAX_REPORT_BYTES + 1);
            if (data.length > MAX_REPORT_BYTES) return null;
            return JSON.readValue(data, GatewayReport.class);
        } catch (IOException | RuntimeException unavailable) {
            return null;
        }
    }

    @ExceptionHandler(KernelProblem.class)
    ResponseEntity<KernelController.Problem> problem(KernelProblem failure) {
        return ResponseEntity.status(failure.status).body(new KernelController.Problem(failure.code, failure.getMessage()));
    }
}
