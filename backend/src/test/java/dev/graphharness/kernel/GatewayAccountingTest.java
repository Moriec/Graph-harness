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
