package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.list;
import static dev.graphharness.kernel.KernelDatabase.one;

import com.fasterxml.jackson.annotation.JsonAlias;
import dev.graphharness.kernel.ComparisonModels.Budget;
import dev.graphharness.kernel.ComparisonModels.BudgetRequirement;
import dev.graphharness.turn.TurnLoop.Quota;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/** Durable provider-call journal and admission control shared by all LiteLLM callers. */
@Service
public final class GatewayAccounting implements ComparisonBudgetAccess {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final KernelStore store;
    private final int comparisonCallsPerSide;
    private volatile boolean initialized;

    public GatewayAccounting(KernelStore store) {
        this(store, 0);
    }

    @Autowired
    public GatewayAccounting(KernelStore store, @Value("${HARNESS_COMPARISON_MAX_CALLS_PER_SIDE:0}") int comparisonCallsPerSide) {
        this.store = store;
        if (comparisonCallsPerSide < 0 || comparisonCallsPerSide > 1_000_000) {
            throw new IllegalArgumentException("Invalid comparison call cap");
        }
        this.comparisonCallsPerSide = comparisonCallsPerSide;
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

    public record BudgetPolicy(String projectId, String runId, long expectedVersion, Long tokenLimit, MoneyLimit moneyLimit,
                               Long callLimit) {
        public BudgetPolicy(String projectId, String runId, long expectedVersion, Long tokenLimit, MoneyLimit moneyLimit) {
            this(projectId, runId, expectedVersion, tokenLimit, moneyLimit, null);
        }
        public BudgetPolicy {
            requireText(projectId);
            if (runId != null) requireText(runId);
            if (expectedVersion < 0 || negative(tokenLimit) || negative(callLimit)) throw new IllegalArgumentException("Negative budget or version");
            if (runId == null && callLimit != null) throw new IllegalArgumentException("A call limit requires a run");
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

    public record ObservedQuota(String scope, String window, String unit, BigDecimal remaining, Instant observedAt,
                                Instant resetsAt) {
        public ObservedQuota {
            requireText(scope);
            if (window != null) requireText(window);
            if (!List.of("requests", "tokens", "percent", "credits").contains(unit)
                    || remaining == null || remaining.signum() < 0 || observedAt == null) {
                throw new IllegalArgumentException("Invalid provider quota");
            }
        }
    }

    public record Measurement(String state, String dispatch, Long inputTokens, Long cachedInputTokens, Long outputTokens,
                              @JsonAlias("quotas") List<ObservedQuota> observedQuotas,
                              String reportedModel, String providerRequestId) {
        public Measurement(String state, String dispatch, Long inputTokens, Long cachedInputTokens, Long outputTokens,
                           List<ObservedQuota> observedQuotas) {
            this(state, dispatch, inputTokens, cachedInputTokens, outputTokens, observedQuotas, null, null);
        }
        public Measurement {
            requireText(state);
            if (!List.of("sent", "unknown", "not_sent").contains(dispatch) || negative(inputTokens)
                    || negative(cachedInputTokens) || negative(outputTokens)
                    || inputTokens != null && cachedInputTokens != null && cachedInputTokens > inputTokens) {
                throw new IllegalArgumentException("Invalid provider accounting data");
            }
            observedQuotas = List.copyOf(observedQuotas);
        }

        public List<Quota> quotas() {
            return observedQuotas.stream().filter(quota -> quota.window() != null)
                .map(quota -> new Quota(quota.scope(), quota.window(), quota.unit(), quota.remaining(),
                    quota.observedAt(), quota.resetsAt())).toList();
        }
    }

    public record UsageEvidence(Long inputTokens, Long cachedInputTokens, Long outputTokens, String source) {
        public UsageEvidence {
            requireText(source);
            if (inputTokens == null && cachedInputTokens == null && outputTokens == null
                    || negative(inputTokens) || negative(cachedInputTokens) || negative(outputTokens)
                    || inputTokens != null && cachedInputTokens != null && cachedInputTokens > inputTokens) {
                throw new IllegalArgumentException("Invalid usage evidence");
            }
        }
    }

    public record Entry(Invocation invocation, Instant observedAt, String state, Measurement measurement, Charge charge,
                        BigDecimal cachePercentage, String usageEvidenceSource) {}
    private record ComparisonScope(String projectId, String comparisonId, List<String> runs, Budget perSide, Budget total) {}
    private record ComparisonRegistration(ComparisonScope scope, int callsPerSide) {}

    private record Row(Invocation invocation, String fingerprint, Instant observedAt, String state, Tariff tariff,
                       long tokenReservation, BigDecimal moneyReservation, Measurement measurement, Charge billed,
                       String usageEvidenceSource) {
        Row complete(Measurement next) {
            return new Row(invocation, fingerprint, observedAt, next.state(), tariff, tokenReservation, moneyReservation, next, billed, usageEvidenceSource);
        }
        Row reconcile(Charge actual) {
            return new Row(invocation, fingerprint, observedAt, state, tariff, tokenReservation, moneyReservation, measurement, actual, usageEvidenceSource);
        }
        Row supplement(UsageEvidence evidence) {
            var next = new Measurement(state, "sent", known(measurement.inputTokens(), evidence.inputTokens()),
                known(measurement.cachedInputTokens(), evidence.cachedInputTokens()),
                known(measurement.outputTokens(), evidence.outputTokens()), measurement.observedQuotas(),
                measurement.reportedModel(), measurement.providerRequestId());
            String source = next.equals(measurement) ? usageEvidenceSource : evidence.source();
            if (usageEvidenceSource != null && !usageEvidenceSource.equals(evidence.source()) && !next.equals(measurement)) {
                throw new Refusal("id_conflict");
            }
            return new Row(invocation, fingerprint, observedAt, state, tariff, tokenReservation, moneyReservation, next, billed, source);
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
            return new Entry(invocation, observedAt, state, measurement, amount, cache, usageEvidenceSource);
        }
    }

    public record Reservation(String requestId) {}

    public static final class Refusal extends RuntimeException {
        public Refusal(String code) { super(code); }
    }

    public long register(BudgetPolicy policy) {
        return register(policy, policy.callLimit() != null);
    }

    long register(BudgetPolicy policy, boolean replaceCallLimit) {
        return database().write(connection -> {
            var current = policy(connection, policy.projectId(), policy.runId());
            long version = current == null ? 0 : current.expectedVersion();
            if (policy.expectedVersion() != version) throw new Refusal("budget_version_conflict");
            var update = new BudgetPolicy(policy.projectId(), policy.runId(), Math.addExact(version, 1),
                policy.tokenLimit(), policy.moneyLimit(), replaceCallLimit || current == null ? policy.callLimit() : current.callLimit());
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

    public void registerComparison(String projectId, String runId) {
        database().write(connection -> {
            var requirement = ComparisonStore.requiredBudget(connection, projectId, runId);
            if (requirement == null) throw KernelProblem.missing("Comparison");
            var registration = new ComparisonRegistration(comparison(connection, requirement), comparisonCallsPerSide);
            if (comparisonCallsPerSide > 0) {
                var other = one(connection, """
                    SELECT 1 FROM gateway_comparison_budgets WHERE json_extract(content,'$.callsPerSide')>0
                    AND (project_id<>? OR comparison_id<>?) LIMIT 1
                    """, row -> row.getInt(1), projectId, requirement.comparisonId());
                if (other != null) throw new Refusal("budget_policy_missing");
            }
            execute(connection, "INSERT OR IGNORE INTO gateway_comparison_budgets VALUES (?, ?, ?)",
                projectId, requirement.comparisonId(), JSON.writeValueAsString(registration));
            if (registeredPolicy(connection, requirement) == null) throw new Refusal("budget_version_conflict");
            return null;
        });
    }

    @Override
    public boolean registered(BudgetRequirement requirement) {
        return database().read(connection -> registeredPolicy(connection, requirement) != null);
    }

    public record ComparisonCallBudget(String comparisonId, List<String> runIds, int callsPerSide,
                                       long totalCalls, long attemptsUsed) {}

    public ComparisonCallBudget comparisonCallBudget(String projectId, String runId) {
        return database().read(connection -> {
            var requirement = ComparisonStore.requiredBudget(connection, projectId, runId);
            if (requirement == null) return null;
            var registration = registeredPolicy(connection, requirement);
            if (registration == null) return null;
            var scope = registration.scope();
            var used = attempts(comparisonCalls(connection, projectId, scope.runs()));
            return new ComparisonCallBudget(scope.comparisonId(), scope.runs(), registration.callsPerSide(),
                registration.callsPerSide() * 2L, used);
        });
    }

    private ComparisonRegistration registeredPolicy(Connection connection, BudgetRequirement requirement) throws SQLException {
        var saved = one(connection, "SELECT content FROM gateway_comparison_budgets WHERE project_id=? AND comparison_id=?",
            row -> decode(row.getString(1), ComparisonRegistration.class), requirement.projectId(), requirement.comparisonId());
        if (saved == null || !Objects.equals(saved.scope(), comparison(connection, requirement))) return null;
        boolean capped = saved.callsPerSide() > 0 && saved.callsPerSide() <= comparisonCallsPerSide;
        return comparisonCallsPerSide == 0 || capped ? saved : null;
    }

    private static ComparisonScope comparison(Connection connection, BudgetRequirement requirement) throws SQLException {
        var peer = ComparisonStore.counterpart(connection, requirement.projectId(), requirement.runId());
        if (peer == null) throw new Refusal("budget_policy_missing");
        return new ComparisonScope(requirement.projectId(), requirement.comparisonId(),
            java.util.stream.Stream.of(requirement.runId(), peer).sorted().toList(), requirement.perSide(), requirement.total());
    }

    private static Invocation billingScope(Connection connection, Invocation request) throws SQLException {
        if (request.runId() == null) return request;
        // A personal turn still carries a correlation ID in the gateway protocol.
        // Charge runless personal conversations to their shared project budget.
        var personal = one(connection, """
            SELECT 1 FROM projects p JOIN sessions s ON s.project_id = p.id
            WHERE p.id = ? AND p.kind = 'personal'
              AND s.id = ?
              AND s.run_id IS NULL AND json_extract(s.content, '$.agentId') = ?
              AND NOT EXISTS (SELECT 1 FROM runs WHERE project_id = p.id AND id = ?)
            """, row -> true, request.projectId(), request.sessionId(), request.agentId(), request.runId());
        return personal == null ? request : new Invocation(request.requestId(), request.projectId(), null,
            request.agentId(), request.sessionId(), request.connectionId(), request.model());
    }

    public Reservation reserve(Invocation request, String fingerprint, Integer maxOutputTokens, Instant now) {
        return database().write(connection -> {
            var call = billingScope(connection, request);
            String scopedFingerprint = Objects.equals(call.runId(), request.runId()) ? fingerprint
                : JSON.writeValueAsString(List.of(request.runId(), fingerprint));
            var previous = call(connection, call.requestId());
            if (previous != null) {
                if (!call.equals(previous.invocation()) || !scopedFingerprint.equals(previous.fingerprint())) throw new Refusal("id_conflict");
                throw new Refusal(previous.state().equals("pending") ? "request_in_progress" : "outcome_unknown");
            }
            if (comparisonCallsPerSide > 0 && (call.projectId() == null || call.runId() == null
                    || ComparisonStore.requiredBudget(connection, call.projectId(), call.runId()) == null)) {
                throw new Refusal("budget_policy_missing");
            }
            var route = route(connection, call, now);
            int maximumOutput = maxOutputTokens == null ? 0 : maxOutputTokens;
            long tokens = route == null || maximumOutput < 1 ? 0 : (long) route.maxInputTokens() + maximumOutput;
            var tariff = route == null ? null : route.tariff();
            BigDecimal money = tariff == null || tokens == 0 ? null : tariff.ceiling(route.maxInputTokens(), maximumOutput);
            if (call.projectId() != null) {
                admit(connection, call.projectId(), null, tokens, money, tariff);
                if (call.runId() != null) admitRun(connection, call, tokens, money, tariff);
            }
            var row = new Row(call, scopedFingerprint, now, "pending", tariff, tokens, money, null, null, null);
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

    public Entry reconcileUsage(String requestId, UsageEvidence evidence) {
        return database().write(connection -> {
            var call = call(connection, requestId);
            if (call == null || call.measurement() == null || "not_sent".equals(call.measurement().dispatch())) {
                throw new Refusal("unknown_request");
            }
            var updated = call.supplement(evidence);
            if (!updated.equals(call)) save(connection, updated);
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

    private void admitRun(Connection connection, Invocation call, long tokens,
                                 BigDecimal money, Tariff tariff) throws SQLException {
        var requirement = ComparisonStore.requiredBudget(connection, call.projectId(), call.runId());
        var configured = policy(connection, call.projectId(), call.runId());
        if (requirement == null || configured != null) admit(connection, call.projectId(), call.runId(), tokens, money, tariff);
        if (requirement == null) return;
        var registration = registeredPolicy(connection, requirement);
        if (registration == null) throw new Refusal("budget_policy_missing");
        var scope = registration.scope();
        var both = comparisonCalls(connection, call.projectId(), scope.runs());
        var sideRows = both.stream().filter(row -> call.runId().equals(row.invocation().runId())).toList();
        if (registration.callsPerSide() > 0 && (attempts(both) >= registration.callsPerSide() * 2L
            || attempts(sideRows) >= registration.callsPerSide())) {
            throw new Refusal("budget_exhausted");
        }
        var side = requiredPolicy(call.projectId(), call.runId(), scope.perSide());
        var pair = requiredPolicy(call.projectId(), null, scope.total());
        validate(side, remaining(side, sideRows), tokens, money, tariff);
        validate(pair, remaining(pair, both), tokens, money, tariff);
    }

    private static List<Row> comparisonCalls(Connection connection, String projectId, List<String> runs) throws SQLException {
        return list(connection, "SELECT content FROM gateway_calls WHERE project_id=? AND run_id IN (?, ?)",
            row -> decode(row.getString(1), Row.class), projectId, runs.getFirst(), runs.getLast());
    }

    private static long attempts(List<Row> rows) {
        return rows.stream().filter(row -> row.measurement() == null || !"not_sent".equals(row.measurement().dispatch())).count();
    }

    private static BudgetPolicy requiredPolicy(String project, String run, Budget limit) {
        return new BudgetPolicy(project, run, 0, limit.tokens(),
            limit.costMicros() == null ? null : new MoneyLimit(limit.currency(), limit.costMicros()));
    }

    private static void admit(Connection connection, String project, String run, long tokens,
                              BigDecimal money, Tariff tariff) throws SQLException {
        var policy = policy(connection, project, run);
        if (policy == null) throw new Refusal("budget_policy_missing");
        if (policy.tokenLimit() == null && policy.moneyLimit() == null && policy.callLimit() == null) return;
        validate(policy, remaining(connection, policy), tokens, money, tariff);
    }

    private static void validate(BudgetPolicy policy, Remaining available, long tokens, BigDecimal money, Tariff tariff) {
        if (available.calls() != null && available.calls() == 0) throw new Refusal("budget_exhausted");
        if (policy.tokenLimit() != null) {
            if (available.tokens() != null && available.tokens().signum() == 0) throw new Refusal("budget_exhausted");
            if (available.tokens() == null || tokens == 0) throw new Refusal("budget_unverifiable");
            if (available.tokens().compareTo(BigDecimal.valueOf(tokens)) < 0) throw new Refusal("budget_exhausted");
        }
        if (policy.moneyLimit() != null) {
            if (available.money() != null && available.money().signum() == 0) throw new Refusal("budget_exhausted");
            if (available.money() == null || money == null || !policy.moneyLimit().currency().equals(tariff.currency())) {
                throw new Refusal("budget_unverifiable");
            }
            if (available.money().compareTo(money) < 0) throw new Refusal("budget_exhausted");
        }
    }

    public record Remaining(BigDecimal tokens, BigDecimal money, Long calls) {
        public Remaining(BigDecimal tokens, BigDecimal money) { this(tokens, money, null); }
    }
    public record BudgetView(BudgetPolicy policy, Remaining remaining) {}

    public BudgetView budget(String project, String run) {
        return database().read(connection -> {
            var policy = policy(connection, project, run);
            return policy == null ? null : new BudgetView(policy, remaining(connection, policy));
        });
    }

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
        return remaining(policy, rows);
    }

    private static Remaining remaining(BudgetPolicy policy, List<Row> rows) {
        BigDecimal tokens = policy.tokenLimit() == null ? null : BigDecimal.valueOf(policy.tokenLimit());
        var limit = policy.moneyLimit();
        BigDecimal money = limit == null ? null : BigDecimal.valueOf(limit.amountMicros());
        for (var row : rows) {
            if (tokens != null) tokens = subtract(tokens, debitTokens(row));
            if (money != null) money = subtract(money, debitMoney(row, limit.currency()));
        }
        Long calls = policy.callLimit() == null ? null : Math.max(0, policy.callLimit() - attempts(rows));
        return new Remaining(tokens, money, calls);
    }

    @Override
    public Long billedMicros(String project, String run, String currency) {
        if (currency == null) return null;
        return database().read(connection -> {
            var rows = list(connection, "SELECT content FROM gateway_calls WHERE project_id=? AND run_id=?",
                row -> decode(row.getString(1), Row.class), project, run);
            BigDecimal amount = null;
            for (var row : rows) {
                var measurement = row.measurement();
                if (measurement != null && "not_sent".equals(measurement.dispatch())) continue;
                var billed = row.billed();
                if (billed == null || !currency.equals(billed.currency())) return null;
                amount = amount == null ? billed.amountMicros() : amount.add(billed.amountMicros());
            }
            if (amount == null) return null;
            try {
                return amount.longValueExact();
            } catch (ArithmeticException unrepresentable) {
                return null;
            }
        });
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
            execute(connection, """
                CREATE TABLE IF NOT EXISTS gateway_comparison_budgets(project_id TEXT NOT NULL, comparison_id TEXT NOT NULL,
                 content TEXT NOT NULL, PRIMARY KEY(project_id, comparison_id))
                """);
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

    private static Long known(Long observed, Long reported) {
        if (observed != null && reported != null && !observed.equals(reported)) throw new Refusal("id_conflict");
        return observed == null ? reported : observed;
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
