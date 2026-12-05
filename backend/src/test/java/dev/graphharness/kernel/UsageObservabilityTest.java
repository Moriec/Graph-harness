package dev.graphharness.kernel;

import static dev.graphharness.kernel.UsageObservability.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class UsageObservabilityTest {
    private static final Instant NOW = Instant.parse("2026-12-05T20:00:00Z");
    private static final String PROJECT = "project";
    private static final String CONNECTION = "connection";

    @Test
    void weightsCacheShareByInputTokensOnlyForMeasuredCalls() {
        var summary = summarize(List.of(call(100L, 20L, null), call(900L, 0L, null), call(null, null, null)),
            List.of(), List.of(), new Filter(null, null, null, null, null));

        assertThat(summary.calls()).isEqualTo(3);
        assertThat(summary.cache().percentage()).isEqualByComparingTo("2");
        assertThat(summary.cache().measured()).isEqualTo(2);
        assertThat(summary.cache().total()).isEqualTo(3);
    }

    @Test
    void distinguishesKnownZeroFromAnUnmeasuredRatio() {
        var filter = new Filter(null, null, null, null, null);
        assertThat(summarize(List.of(call(30L, 0L, null)), List.of(), List.of(), filter)
            .cache().percentage()).isEqualByComparingTo("0");
        var missing = summarize(List.of(call(0L, 0L, null), call(22L, null, null)), List.of(), List.of(), filter);
        assertThat(missing.cache().measured()).isEqualTo(1);
        assertThat(missing.cache().percentage()).isNull();
    }

    @Test
    void separatesCurrenciesAndKeepsSharedProviderQuotaForAProject() {
        var usd = new Charge("USD", new BigDecimal("0.12"), "Gateway estimate");
        var eur = new Charge("EUR", new BigDecimal("0.06"), "Provider bill");
        var earlier = new ProviderQuota(CONNECTION, "account", "hour", "requests",
            new BigDecimal("10"), NOW.minusSeconds(10), NOW.plusSeconds(50));
        var latest = new ProviderQuota(CONNECTION, "account", "hour", "requests",
            new BigDecimal("8"), NOW, NOW.plusSeconds(50));
        var budget = new Budget(PROJECT, null, "USD", new BigDecimal("1"), new BigDecimal("0.5"), "Gateway");
        var summary = summarize(List.of(call(100L, 50L, usd), call(100L, 50L, eur), call(100L, 50L, null)),
            List.of(earlier, latest), List.of(budget), new Filter(PROJECT, CONNECTION, null, null, null));

        assertThat(summary.money()).extracting(Amount::currency).containsExactly("EUR", "USD");
        assertThat(summary.unknownPrices()).isEqualTo(1);
        assertThat(summary.providerQuotas()).containsExactly(latest);
        assertThat(summary.budgets()).containsExactly(budget);
        assertThat(summary.byRun()).singleElement().satisfies(group -> assertThat(group.key()).isEqualTo("run"));
    }

    private static CallUsage call(Long input, Long cached, Charge charge) {
        return new CallUsage(UUID.randomUUID().toString(), PROJECT, "run", CONNECTION, "model", NOW,
            input, cached, 1L, charge);
    }
}
