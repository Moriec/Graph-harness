package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GatewayAccountingTest {
    @TempDir Path temp;

    @Test
    void reservesAtomicallyAndKeepsUnknownUsageAcrossRestart() throws Exception {
        var db = temp.resolve("accounting.sqlite");
        var store = new KernelStore(db);
        var ledger = new GatewayAccounting(store);
        var first = new GatewayAccounting.Invocation("first", "project", "run", "agent", "session", "provider", "model");
        var second = new GatewayAccounting.Invocation("second", "project", "run", "agent", "session", "provider", "model");
        var observed = Instant.parse("2026-02-01T10:00:00Z");
        assertThatThrownBy(() -> ledger.reserve(first, "first-hash", 10, observed))
            .isInstanceOf(GatewayAccounting.Refusal.class).hasMessage("budget_policy_missing");
        ledger.register(new GatewayAccounting.BudgetPolicy("project", null, 0, 100L, null));
        ledger.register(new GatewayAccounting.BudgetPolicy("project", "run", 0, 100L, null));
        assertThatThrownBy(() -> ledger.reserve(first, "first-hash", 10, observed))
            .isInstanceOf(GatewayAccounting.Refusal.class).hasMessage("budget_unverifiable");
        ledger.putRoute(new GatewayAccounting.RoutePolicy("provider", "model", Instant.EPOCH, 60, null));
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = pool.submit(() -> tryReserve(ledger, first, observed));
            var b = pool.submit(() -> tryReserve(ledger, second, observed));
            assertThat(List.of(a.get(), b.get())).containsExactlyInAnyOrder("reserved", "budget_exhausted");
        }
        var call = ledger.entries().getFirst();
        assertThatThrownBy(() -> ledger.reserve(call.invocation(), "different-hash", 10, observed))
            .isInstanceOf(GatewayAccounting.Refusal.class).hasMessage("id_conflict");

        var restarted = new GatewayAccounting(new KernelStore(db));
        assertThat(restarted.entries()).hasSize(1);
        assertThat(restarted.entries().getFirst().state()).isEqualTo("outcome_unknown");
        var next = new GatewayAccounting.Invocation("next", "project", "run", "agent", "session", "provider", "model");
        assertThatThrownBy(() -> restarted.reserve(next, "next-hash", 10, observed))
            .isInstanceOf(GatewayAccounting.Refusal.class).hasMessage("budget_unverifiable");
        var evidence = new GatewayAccounting.UsageEvidence(10L, 0L, 3L, "provider report");
        assertThat(restarted.reconcileUsage(call.invocation().requestId(), evidence))
            .isEqualTo(restarted.reconcileUsage(call.invocation().requestId(), evidence));
        assertThat(restarted.entries().getFirst().measurement().outputTokens()).isEqualTo(3);
        assertThatThrownBy(() -> restarted.reconcileUsage(call.invocation().requestId(),
            new GatewayAccounting.UsageEvidence(20L, null, null, "provider report")))
            .isInstanceOf(GatewayAccounting.Refusal.class).hasMessage("id_conflict");
        assertThat(restarted.reserve(next, "next-hash", 10, observed).requestId()).isEqualTo(next.requestId());
    }

    @Test
    void runCallLimitCountsPendingAndUnknownAcrossConcurrentAdmissionAndRestart() throws Exception {
        var db = temp.resolve("call-cap.sqlite");
        var ledger = new GatewayAccounting(new KernelStore(db));
        ledger.register(new GatewayAccounting.BudgetPolicy("project", null, 0, null, null));
        ledger.register(new GatewayAccounting.BudgetPolicy("project", "run", 0, null, null, 12L));
        var now = Instant.now();
        for (int i = 0; i < 10; i++) {
            var reservation = ledger.reserve(call("run", "sent-" + i), "payload", null, now);
            ledger.finish(reservation, new GatewayAccounting.Measurement("reply", "sent", null, null, null, List.of()));
        }
        var unsent = ledger.reserve(call("run", "cancelled"), "payload", null, now);
        ledger.finish(unsent, new GatewayAccounting.Measurement("cancelled", "not_sent", null, null, null, List.of()));
        var unknown = ledger.reserve(call("run", "lost"), "payload", null, now);
        ledger.finish(unknown, new GatewayAccounting.Measurement("outcome_unknown", "unknown", null, null, null, List.of()));
        assertThat(ledger.budget("project", "run").remaining().calls()).isOne();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> tryReserve(ledger, call("run", "candidate-a"), now));
            var second = pool.submit(() -> tryReserve(ledger, call("run", "candidate-b"), now));
            assertThat(List.of(first.get(), second.get())).containsExactlyInAnyOrder("reserved", "budget_exhausted");
        }
        assertThat(ledger.budget("project", "run").remaining().calls()).isZero();
        var restarted = new GatewayAccounting(new KernelStore(db));
        assertThat(tryReserve(restarted, call("run", "thirteenth"), now)).isEqualTo("budget_exhausted");
        assertThat(restarted.entries()).hasSize(13); // 12 charged attempts plus the confirmed cancellation.
        restarted.register(new GatewayAccounting.BudgetPolicy("project", "sibling", 0, null, null));
        assertThat(tryReserve(restarted, call("sibling", "other-run"), now)).isEqualTo("reserved");
    }

    private static GatewayAccounting.Invocation call(String run, String requestId) {
        return new GatewayAccounting.Invocation(requestId, "project", run, "agent", "session", "provider", "model");
    }

    @Test
    void enablesACapOnALegacyBudgetIncludingPreviouslySentRequests() {
        var store = new KernelStore(temp.resolve("existing-run.sqlite"));
        var ledger = new GatewayAccounting(store);
        ledger.register(new GatewayAccounting.BudgetPolicy("project", null, 0, null, null));
        ledger.register(new GatewayAccounting.BudgetPolicy("project", "run", 0, null, null));
        store.database().write(c -> {
            KernelDatabase.execute(c, "UPDATE gateway_budgets SET content=json_remove(content,'$.callLimit')");
            return null;
        });
        var first = ledger.reserve(call("run", "before-cap"), "payload", null, Instant.now());
        ledger.finish(first, new GatewayAccounting.Measurement("reply", "sent", null, null, null, List.of()));
        assertThat(ledger.budget("project", "run").remaining().calls()).isNull();
        ledger.register(new GatewayAccounting.BudgetPolicy("project", "run", 1, null, null, 1L));
        assertThat(tryReserve(ledger, call("run", "after-cap"), Instant.now())).isEqualTo("budget_exhausted");
    }

    @Test
    void personalSessionUsesItsProjectBudgetAcrossTurns() {
        var store = new KernelStore(temp.resolve("personal.sqlite"));
        var ledger = new GatewayAccounting(store);
        var project = store.openPersonal();
        String agent = store.snapshot(project.id()).graph().entryAgentId();
        var first = new GatewayAccounting.Invocation("first", project.id(), "correlation-1", agent,
            project.personalSessionId(), "provider", "model");
        var sibling = store.openPersonalSession(project.id(), new KernelModels.OpenPersonalSession("open-sibling"));
        var second = new GatewayAccounting.Invocation("second", project.id(), "correlation-2", agent,
            sibling.id(), "provider", "model");
        ledger.putRoute(new GatewayAccounting.RoutePolicy("provider", "model", Instant.EPOCH, 60, null));
        assertThat(tryReserve(ledger, first, Instant.now())).isEqualTo("budget_policy_missing");
        ledger.register(new GatewayAccounting.BudgetPolicy(project.id(), null, 0, 100L, null));

        var unrelatedSession = new GatewayAccounting.Invocation("other", project.id(), "correlation-1", agent,
            "other-session", "provider", "model");
        assertThat(tryReserve(ledger, unrelatedSession, Instant.now())).isEqualTo("budget_policy_missing");
        assertThat(tryReserve(new GatewayAccounting(store, 10), first, Instant.now())).isEqualTo("budget_policy_missing");
        var run = store.startRun(project.id(), new KernelModels.StartRun("open-run", "Goal", List.of(), null));
        for (var invalid : List.of(
            new GatewayAccounting.Invocation("wrong-agent", project.id(), "correlation", "other-agent",
                sibling.id(), "provider", "model"),
            new GatewayAccounting.Invocation("real-run", project.id(), run.id(), agent, sibling.id(), "provider", "model"),
            new GatewayAccounting.Invocation("run-session", project.id(), "correlation", agent,
                run.entrySessionId(), "provider", "model"))) {
            assertThat(tryReserve(ledger, invalid, Instant.now())).isEqualTo("budget_policy_missing");
        }
        var reservation = ledger.reserve(second, "payload", 10, Instant.now());
        var entry = ledger.finish(reservation, new GatewayAccounting.Measurement("completed", "sent", 30L, 0L,
            1L, List.of(), "model", null));
        var reused = new GatewayAccounting.Invocation("second", project.id(), "different-correlation", agent,
            sibling.id(), "provider", "model");
        assertThatThrownBy(() -> ledger.reserve(reused, "payload", 10, Instant.now()))
            .isInstanceOf(GatewayAccounting.Refusal.class).hasMessage("id_conflict");
        assertThat(entry.invocation().runId()).isNull();
        assertThat(entry.invocation().sessionId()).isEqualTo(sibling.id());
        assertThat(tryReserve(ledger, first, Instant.now())).isEqualTo("budget_exhausted");
        assertThat(ledger.entries()).hasSize(1);
    }

    @Test
    void freezesTariffAndKeepsChargesAndQuotaSourceSeparate() {
        var ledger = new GatewayAccounting(new KernelStore(temp.resolve("tariffs.sqlite")));
        var observed = Instant.parse("2026-02-01T10:00:00Z");
        var keyed = new GatewayAccounting.Invocation("id", null, null, null, null, "provider", "model");
        var tariff = new GatewayAccounting.Tariff("USD", 5_000_000, 1_000_000, 10_000_000, "published sheet");
        ledger.putRoute(new GatewayAccounting.RoutePolicy("provider", "model", Instant.EPOCH, 100, tariff));
        var reserved = ledger.reserve(keyed, "hash", 10, observed);
        ledger.putRoute(new GatewayAccounting.RoutePolicy("provider", "model", observed.plusSeconds(1), 100,
            new GatewayAccounting.Tariff("USD", 20, 10, 30, "new sheet")));
        var measure = new GatewayAccounting.Measurement("reply", "sent", 100L, 20L, 4L, List.of());
        var changed = ledger.finish(reserved, measure);
        assertThat(changed.charge().amountMicros()).isEqualByComparingTo(BigDecimal.valueOf(460));
        assertThat(changed.charge().source()).isEqualTo("published sheet");
        assertThat(changed.cachePercentage()).isEqualByComparingTo(BigDecimal.valueOf(20));
        assertThat(ledger.finish(reserved, measure)).isEqualTo(changed);
        assertThatThrownBy(() -> ledger.reserve(keyed, "hash", 10, observed))
            .isInstanceOf(GatewayAccounting.Refusal.class).hasMessage("outcome_unknown");
    }

    private static String tryReserve(GatewayAccounting ledger, GatewayAccounting.Invocation entry, Instant observed) {
        try {
            ledger.reserve(entry, "first-hash", 10, observed);
            return "reserved";
        } catch (GatewayAccounting.Refusal refusal) {
            return refusal.getMessage();
        }
    }
}
