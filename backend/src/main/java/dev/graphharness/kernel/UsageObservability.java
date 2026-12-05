package dev.graphharness.kernel;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

final class UsageObservability {
    private UsageObservability() {}

    record Filter(String projectId, String connectionId, String runId, Instant from, Instant until) {
        Filter {
            if (from != null && until != null && !from.isBefore(until)) {
                throw KernelProblem.invalid("Period start must precede its end");
            }
        }

        boolean includes(CallUsage call) {
            return matches(projectId, call.projectId()) && matches(connectionId, call.connectionId())
                && matches(runId, call.runId())
                && (from == null || !call.observedAt().isBefore(from))
                && (until == null || call.observedAt().isBefore(until));
        }
    }

    record Charge(String currency, BigDecimal amount, String source) {
        Charge {
            if (currency == null || !currency.matches("[A-Z]{3}") || amount == null
                || source == null || source.isBlank()) {
                throw new IllegalArgumentException("Invalid gateway charge metadata");
            }
        }
    }
    record CallUsage(String requestId, String projectId, String runId, String connectionId, String model,
                     Instant observedAt, Long inputTokens, Long cachedInputTokens, Long outputTokens, Charge charge) {
        CallUsage {
            Objects.requireNonNull(requestId);
            Objects.requireNonNull(observedAt);
            if (negative(inputTokens) || negative(cachedInputTokens) || negative(outputTokens)
                || inputTokens != null && cachedInputTokens != null && cachedInputTokens > inputTokens) {
                throw new IllegalArgumentException("Invalid gateway token counts");
            }
        }

        private static boolean negative(Long value) {
            return value != null && value < 0;
        }
    }

    record ProviderQuota(String connectionId, String scope, String window, String unit, BigDecimal remaining,
                         Instant observedAt, Instant resetsAt) {
        ProviderQuota {
            Objects.requireNonNull(connectionId);
            Objects.requireNonNull(scope);
            Objects.requireNonNull(window);
            Objects.requireNonNull(unit);
            Objects.requireNonNull(remaining);
            Objects.requireNonNull(observedAt);
        }
    }

    record Budget(String projectId, String runId, String unit, BigDecimal limit, BigDecimal remaining, String source) {}
    record Cache(BigDecimal percentage, long measured, long total) {}
    record Amount(String currency, String source, BigDecimal amount) {}
    record Units(BigInteger inputTokens, BigInteger cachedInputTokens, BigInteger outputTokens) {}
    record Group(String key, long calls, Cache cache, List<Amount> money, long unknownPrices, Units usage) {}
    record Summary(long calls, Cache cache, List<Amount> money, long unknownPrices, Units usage,
                   List<Group> byModel, List<Group> byRun, List<ProviderQuota> providerQuotas, List<Budget> budgets) {}

    private record MoneyKey(String currency, String source) {}
    private record QuotaKey(String connection, String scope, String window, String unit) {}

    static Summary summarize(List<CallUsage> all, List<ProviderQuota> quotas, List<Budget> budgets, Filter filter) {
        var filtered = all.stream().filter(filter::includes).toList();
        return new Summary(filtered.size(), cache(filtered), amounts(filtered), unknownPrices(filtered), units(filtered),
            group(filtered, CallUsage::model), group(filtered, CallUsage::runId),
            quotaForFilter(all, quotas, filter), budgets.stream()
                .filter(budget -> matches(filter.projectId(), budget.projectId()))
                .filter(budget -> filter.runId() == null || budget.runId() == null
                    || filter.runId().equals(budget.runId())).toList());
    }

    private static List<Group> group(List<CallUsage> calls, Function<CallUsage, String> key) {
        return calls.stream()
            .collect(Collectors.groupingBy(call -> Objects.toString(key.apply(call), "")))
            .entrySet().stream().sorted(Map.Entry.comparingByKey())
            .map(entry -> {
                var records = entry.getValue();
                return new Group(entry.getKey(), records.size(), cache(records), amounts(records),
                    unknownPrices(records), units(records));
            }).toList();
    }

    private static Cache cache(List<CallUsage> calls) {
        var measured = calls.stream().filter(call -> call.inputTokens() != null && call.cachedInputTokens() != null).toList();
        var input = sum(measured, CallUsage::inputTokens);
        var cached = sum(measured, CallUsage::cachedInputTokens);
        BigDecimal percentage = input == null || input.signum() == 0 ? null
            : new BigDecimal(cached).multiply(BigDecimal.valueOf(100))
                .divide(new BigDecimal(input), 4, RoundingMode.HALF_UP).stripTrailingZeros();
        return new Cache(percentage, measured.size(), calls.size());
    }

    private static Units units(List<CallUsage> calls) {
        return new Units(sum(calls, CallUsage::inputTokens), sum(calls, CallUsage::cachedInputTokens),
            sum(calls, CallUsage::outputTokens));
    }

    private static BigInteger sum(List<CallUsage> calls, Function<CallUsage, Long> field) {
        return calls.stream().map(field).filter(Objects::nonNull).map(BigInteger::valueOf).reduce(BigInteger::add).orElse(null);
    }

    private static long unknownPrices(List<CallUsage> calls) {
        return calls.stream().filter(call -> call.charge() == null).count();
    }

    private static List<Amount> amounts(List<CallUsage> calls) {
        var sums = new LinkedHashMap<MoneyKey, BigDecimal>();
        for (var call : calls) {
            var charge = call.charge();
            if (charge != null) {
                sums.merge(new MoneyKey(charge.currency(), charge.source()), charge.amount(), BigDecimal::add);
            }
        }
        var result = new ArrayList<Amount>();
        sums.forEach((key, amount) -> result.add(new Amount(key.currency(), key.source(), amount)));
        return result.stream().sorted(Comparator.comparing(Amount::currency).thenComparing(Amount::source)).toList();
    }

    private static List<ProviderQuota> quotaForFilter(List<CallUsage> all, List<ProviderQuota> quotas, Filter filter) {
        var projectConnections = all.stream()
            .filter(call -> matches(filter.projectId(), call.projectId()))
            .map(CallUsage::connectionId).filter(Objects::nonNull).collect(Collectors.toSet());
        var latest = new LinkedHashMap<QuotaKey, ProviderQuota>();
        for (var quota : quotas) {
            if (matches(filter.connectionId(), quota.connectionId())
                && (filter.projectId() == null || projectConnections.contains(quota.connectionId()))) {
                var key = new QuotaKey(quota.connectionId(), quota.scope(), quota.window(), quota.unit());
                latest.merge(key, quota, (first, second) -> first.observedAt().isAfter(second.observedAt()) ? first : second);
            }
        }
        return List.copyOf(latest.values());
    }

    private static boolean matches(String selected, String value) {
        return selected == null || selected.equals(value);
    }
}
