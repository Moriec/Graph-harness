package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.list;
import static dev.graphharness.kernel.KernelDatabase.one;

import dev.graphharness.turn.TurnLoop.Quota;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/** Durable provider-call journal and admission control shared by all LiteLLM callers. */
@Service
public final class GatewayAccounting {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final KernelStore store;
    private volatile boolean initialized;

    public GatewayAccounting(KernelStore store) {
        this.store = store;
    }

    public record Invocation(String requestId, String projectId, String runId, String agentId, String sessionId,
                             String connectionId, String model) {
        public Invocation {
            requireText(requestId);
            requireText(connectionId);
            requireText(model);
            if (runId != null && projectId == null) throw new IllegalArgumentException("Run requires a project");
        }
    }

    public record MoneyLimit(String currency, long amountMicros) {
        public MoneyLimit {
            requireCurrency(currency);
            if (amountMicros < 0) throw new IllegalArgumentException("Negative budget");
        }
    }

    public record BudgetPolicy(String projectId, String runId, long expectedVersion, Long tokenLimit, MoneyLimit moneyLimit) {
        public BudgetPolicy {
            requireText(projectId);
            if (runId != null) requireText(runId);
            if (expectedVersion < 0 || negative(tokenLimit)) throw new IllegalArgumentException("Negative budget or version");
        }
    }

    /** Prices in currency millionths per million tokens, supplied by the owner from a dated source. */
    public record Tariff(String currency, long input, long cachedInput, long output, String source) {
        public Tariff {
            requireCurrency(currency);
            requireText(source);
            if (input < 0 || cachedInput < 0 || output < 0) throw new IllegalArgumentException("Negative tariff");
        }

        BigDecimal estimate(long uncachedTokens, long cachedTokens, long outputTokens) {
            return product(uncachedTokens, input).add(product(cachedTokens, cachedInput))
                .add(product(outputTokens, output)).movePointLeft(6);
        }

        BigDecimal ceiling(long inputTokens, long outputTokens) {
            return product(inputTokens, Math.max(input, cachedInput)).add(product(outputTokens, output)).movePointLeft(6);
        }
    }

    public record RoutePolicy(String connectionId, String model, Instant effectiveFrom, int maxInputTokens, Tariff tariff) {
        public RoutePolicy {
            requireText(connectionId);
            requireText(model);
            Objects.requireNonNull(effectiveFrom);
            if (maxInputTokens < 1) throw new IllegalArgumentException("Route requires a verified upper input bound");
        }
    }

    public record Charge(String currency, BigDecimal amountMicros, String source, String kind) {
        public Charge {
            requireCurrency(currency);
            requireText(source);
            if (amountMicros == null || amountMicros.signum() < 0 || !List.of("estimated", "billed").contains(kind)) {
                throw new IllegalArgumentException("Invalid charge");
            }
        }
    }

    public record Measurement(String state, String dispatch, Long inputTokens, Long cachedInputTokens, Long outputTokens,
                              List<Quota> quotas, String reportedModel, String providerRequestId) {
        public Measurement(String state, String dispatch, Long inputTokens, Long cachedInputTokens, Long outputTokens,
                           List<Quota> quotas) {
            this(state, dispatch, inputTokens, cachedInputTokens, outputTokens, quotas, null, null);
        }
        public Measurement {
            requireText(state);
            if (!List.of("sent", "unknown", "not_sent").contains(dispatch) || negative(inputTokens)
                    || negative(cachedInputTokens) || negative(outputTokens)
                    || inputTokens != null && cachedInputTokens != null && cachedInputTokens > inputTokens) {
                throw new IllegalArgumentException("Invalid provider accounting data");
            }
            quotas = List.copyOf(quotas);
        }
    }

    public record Entry(Invocation invocation, Instant observedAt, String state, Measurement measurement, Charge charge,
                        BigDecimal cachePercentage) {}
    private record Row(Invocation invocation, String fingerprint, Instant observedAt, String state, Tariff tariff,
                       long tokenReservation, BigDecimal moneyReservation, Measurement measurement, Charge billed) {
        Row complete(Measurement next) {
            return new Row(invocation, fingerprint, observedAt, next.state(), tariff, tokenReservation, moneyReservation, next, billed);
        }
        Row reconcile(Charge actual) {
            return new Row(invocation, fingerprint, observedAt, state, tariff, tokenReservation, moneyReservation, measurement, actual);
        }
        Entry entry() {
            BigDecimal cache = null;
            Charge amount = billed;
            if (measurement != null && measurement.inputTokens() != null) {
                long input = measurement.inputTokens();
                Long cached = measurement.cachedInputTokens();
                if (input == 0) cached = 0L;
                if (cached != null && input > 0) {
                    cache = BigDecimal.valueOf(cached).scaleByPowerOfTen(2)
                        .divide(BigDecimal.valueOf(input), 4, RoundingMode.HALF_UP).stripTrailingZeros();
                }
                if (amount == null && tariff != null && measurement.outputTokens() != null
                    && (cached != null || tariff.input() == tariff.cachedInput())) {
                    long knownCached = cached == null ? 0 : cached;
                    var estimate = tariff.estimate(input - knownCached, knownCached, measurement.outputTokens());
                    amount = new Charge(tariff.currency(), estimate, tariff.source(), "estimated");
                }
            }
            return new Entry(invocation, observedAt, state, measurement, amount, cache);
        }
    }

    public record Reservation(String requestId) {}

    public static final class Refusal extends RuntimeException {
        public Refusal(String code) { super(code); }
    }

    public long register(BudgetPolicy policy) {
        return database().write(connection -> {
            var current = policy(connection, policy.projectId(), policy.runId());
            long version = current == null ? 0 : current.expectedVersion();
            if (policy.expectedVersion() != version) throw new Refusal("budget_version_conflict");
            var update = new BudgetPolicy(policy.projectId(), policy.runId(), Math.addExact(version, 1),
                policy.tokenLimit(), policy.moneyLimit());
            execute(connection, """
                INSERT INTO gateway_budgets(project_id, run_id, content) VALUES (?, ?, ?)
                ON CONFLICT(project_id, run_id) DO UPDATE SET content=excluded.content
                """, policy.projectId(), key(policy.runId()), JSON.writeValueAsString(update));
            return update.expectedVersion();
        });
    }

    public void putRoute(RoutePolicy route) {
        database().write(connection -> {
            var at = route.effectiveFrom();
            var existing = one(connection, """
                SELECT content FROM gateway_routes WHERE connection_id=? AND model=? AND epoch=? AND nanos=?
                """, row -> decode(row.getString(1), RoutePolicy.class), route.connectionId(), route.model(), at.getEpochSecond(), at.getNano());
            if (existing != null && !existing.equals(route)) throw new Refusal("route_version_conflict");
            execute(connection, "INSERT OR IGNORE INTO gateway_routes VALUES (?, ?, ?, ?, ?)",
                route.connectionId(), route.model(), at.getEpochSecond(), at.getNano(), JSON.writeValueAsString(route));
            return null;
        });
    }

    public Reservation reserve(Invocation call, String fingerprint, Integer maxOutputTokens, Instant now) {
        return database().write(connection -> {
            var previous = call(connection, call.requestId());
            if (previous != null) {
                if (!call.equals(previous.invocation()) || !fingerprint.equals(previous.fingerprint())) throw new Refusal("id_conflict");
                throw new Refusal(previous.state().equals("pending") ? "request_in_progress" : "outcome_unknown");
            }
            var route = route(connection, call, now);
            int maximumOutput = maxOutputTokens == null ? 0 : maxOutputTokens;
            long tokens = route == null || maximumOutput < 1 ? 0 : (long) route.maxInputTokens() + maximumOutput;
            var tariff = route == null ? null : route.tariff();
            BigDecimal money = tariff == null || tokens == 0 ? null : tariff.ceiling(route.maxInputTokens(), maximumOutput);
            if (call.projectId() != null) {
                admit(connection, call.projectId(), null, tokens, money, tariff);
                if (call.runId() != null) admit(connection, call.projectId(), call.runId(), tokens, money, tariff);
            }
            var row = new Row(call, fingerprint, now, "pending", tariff, tokens, money, null, null);
            execute(connection, "INSERT INTO gateway_calls VALUES (?, ?, ?, ?, ?)", call.requestId(),
                call.projectId(), call.runId(), call.connectionId(), JSON.writeValueAsString(row));
            return new Reservation(call.requestId());
        });
    }

    public Entry finish(Reservation reservation, Measurement measurement) {
        return database().write(connection -> {
            var previous = call(connection, reservation.requestId());
            if (previous == null) throw new Refusal("unknown_request");
            if (previous.measurement() != null) {
                if (previous.measurement().equals(measurement)) return previous.entry();
                throw new Refusal("id_conflict");
            }
            var updated = previous.complete(measurement);
            save(connection, updated);
            return updated.entry();
        });
    }

    public Entry reconcile(String requestId, Charge charge) {
        if (!"billed".equals(charge.kind())) throw new IllegalArgumentException("Actual billing evidence required");
        return database().write(connection -> {
            var call = call(connection, requestId);
            if (call == null || "pending".equals(call.state())) throw new Refusal("unknown_request");
            if (call.billed() != null) {
                if (call.billed().equals(charge)) return call.entry();
                throw new Refusal("id_conflict");
            }
            var updated = call.reconcile(charge);
            save(connection, updated);
            return updated.entry();
        });
    }

    public List<Entry> entries() {
        return database().read(connection -> list(connection, "SELECT content FROM gateway_calls ORDER BY rowid",
            row -> decode(row.getString(1), Row.class).entry()));
    }

    private static void admit(Connection connection, String project, String run, long tokens,
                              BigDecimal money, Tariff tariff) throws SQLException {
        var policy = policy(connection, project, run);
        if (policy == null) throw new Refusal("budget_policy_missing");
        if (policy.tokenLimit() == null && policy.moneyLimit() == null) return;
        var available = remaining(connection, policy);
        if (policy.tokenLimit() != null) {
            if (available.tokens() == null || tokens == 0) throw new Refusal("budget_unverifiable");
            if (available.tokens().compareTo(BigDecimal.valueOf(tokens)) < 0) throw new Refusal("budget_exhausted");
        }
        if (policy.moneyLimit() != null) {
            if (available.money() == null || money == null || !policy.moneyLimit().currency().equals(tariff.currency())) {
                throw new Refusal("budget_unverifiable");
            }
            if (available.money().compareTo(money) < 0) throw new Refusal("budget_exhausted");
        }
    }

    record Remaining(BigDecimal tokens, BigDecimal money) {}
    record BudgetView(BudgetPolicy policy, Remaining remaining) {}

    List<BudgetView> budgets() {
        return database().read(connection -> {
            var policies = list(connection, "SELECT content FROM gateway_budgets ORDER BY project_id, run_id",
                row -> decode(row.getString(1), BudgetPolicy.class));
            var result = new ArrayList<BudgetView>();
            for (var policy : policies) result.add(new BudgetView(policy, remaining(connection, policy)));
            return List.copyOf(result);
        });
    }

    private static Remaining remaining(Connection connection, BudgetPolicy policy) throws SQLException {
        var rows = list(connection, "SELECT content FROM gateway_calls WHERE project_id=? AND (?='' OR run_id=?)",
            row -> decode(row.getString(1), Row.class), policy.projectId(), key(policy.runId()), policy.runId());
        BigDecimal tokens = policy.tokenLimit() == null ? null : BigDecimal.valueOf(policy.tokenLimit());
        var limit = policy.moneyLimit();
        BigDecimal money = limit == null ? null : BigDecimal.valueOf(limit.amountMicros());
        for (var row : rows) {
            if (tokens != null) tokens = subtract(tokens, debitTokens(row));
            if (money != null) money = subtract(money, debitMoney(row, limit.currency()));
        }
        return new Remaining(tokens, money);
    }

    private static BigDecimal debitTokens(Row row) {
        if ("pending".equals(row.state())) return BigDecimal.valueOf(row.tokenReservation());
        var measurement = row.measurement();
        if (measurement != null && "not_sent".equals(measurement.dispatch())) return BigDecimal.ZERO;
        if (measurement == null || measurement.inputTokens() == null || measurement.outputTokens() == null) return null;
        return BigDecimal.valueOf(measurement.inputTokens()).add(BigDecimal.valueOf(measurement.outputTokens()));
    }

    private static BigDecimal debitMoney(Row row, String currency) {
        if ("pending".equals(row.state())) {
            return row.tariff() != null && currency.equals(row.tariff().currency()) ? row.moneyReservation() : null;
        }
        if (row.measurement() != null && "not_sent".equals(row.measurement().dispatch())) return BigDecimal.ZERO;
        var charge = row.entry().charge();
        return charge != null && currency.equals(charge.currency()) ? charge.amountMicros() : null;
    }

    private static BigDecimal subtract(BigDecimal remaining, BigDecimal debit) {
        return debit == null ? null : remaining.subtract(debit).max(BigDecimal.ZERO);
    }

    private static BudgetPolicy policy(Connection connection, String project, String run) throws SQLException {
        return one(connection, "SELECT content FROM gateway_budgets WHERE project_id=? AND run_id=?",
            row -> decode(row.getString(1), BudgetPolicy.class), project, key(run));
    }

    private static RoutePolicy route(Connection connection, Invocation call, Instant at) throws SQLException {
        return one(connection, """
            SELECT content FROM gateway_routes WHERE connection_id=? AND model=? AND (epoch<? OR (epoch=? AND nanos<=?))
            ORDER BY epoch DESC, nanos DESC LIMIT 1
            """, row -> decode(row.getString(1), RoutePolicy.class), call.connectionId(), call.model(),
            at.getEpochSecond(), at.getEpochSecond(), at.getNano());
    }

    private static Row call(Connection connection, String id) throws SQLException {
        return one(connection, "SELECT content FROM gateway_calls WHERE request_id=?", row -> decode(row.getString(1), Row.class), id);
    }

    private static void save(Connection connection, Row row) throws SQLException {
        execute(connection, "UPDATE gateway_calls SET content=? WHERE request_id=?",
            JSON.writeValueAsString(row), row.invocation().requestId());
    }

    private KernelDatabase database() {
        var database = store.database();
        if (!initialized) initialize(database);
        return database;
    }

    private synchronized void initialize(KernelDatabase database) {
        if (initialized) return;
        database.write(connection -> {
            execute(connection, """
                CREATE TABLE IF NOT EXISTS gateway_budgets(project_id TEXT NOT NULL, run_id TEXT NOT NULL,
                 content TEXT NOT NULL, PRIMARY KEY(project_id, run_id))
                """);
            execute(connection, """
                CREATE TABLE IF NOT EXISTS gateway_routes(connection_id TEXT NOT NULL, model TEXT NOT NULL,
                 epoch INTEGER NOT NULL, nanos INTEGER NOT NULL, content TEXT NOT NULL,
                 PRIMARY KEY(connection_id, model, epoch, nanos))
                """);
            execute(connection, """
                CREATE TABLE IF NOT EXISTS gateway_calls(request_id TEXT PRIMARY KEY, project_id TEXT, run_id TEXT,
                 connection_id TEXT NOT NULL, content TEXT NOT NULL)
                """);
            execute(connection, "CREATE INDEX IF NOT EXISTS gateway_calls_scope ON gateway_calls(project_id, run_id)");
            for (var pending : list(connection, "SELECT content FROM gateway_calls WHERE json_extract(content,'$.state')='pending'",
                    row -> decode(row.getString(1), Row.class))) {
                save(connection, pending.complete(new Measurement("outcome_unknown", "unknown", null, null, null, List.of())));
            }
            return null;
        });
        initialized = true;
    }

    private static <T> T decode(String content, Class<T> target) {
        return JSON.readValue(content, target);
    }

    private static BigDecimal product(long value, long rate) {
        return BigDecimal.valueOf(value).multiply(BigDecimal.valueOf(rate));
    }

    private static String key(String value) { return value == null ? "" : value; }
    private static boolean negative(Long value) { return value != null && value < 0; }
    private static void requireCurrency(String currency) {
        if (currency == null || !currency.matches("[A-Z]{3}")) throw new IllegalArgumentException("Invalid currency");
    }
    private static void requireText(String value) {
        if (value == null || value.isBlank() || value.length() > 256) throw new IllegalArgumentException("Invalid accounting identifier");
    }
}
