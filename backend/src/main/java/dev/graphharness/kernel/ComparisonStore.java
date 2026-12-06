package dev.graphharness.kernel;

import static dev.graphharness.kernel.ComparisonModels.*;
import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.one;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import dev.graphharness.turn.TurnLoop;

@Component
public final class ComparisonStore {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final KernelStore kernel;
    private final AcceptanceStore acceptance;
    private final ComparisonBudgetAccess budgetAccess;
    private boolean installed;

    @Autowired
    ComparisonStore(KernelStore kernel, AcceptanceStore acceptance, ObjectProvider<ComparisonBudgetAccess> budgetAccess) {
        this(kernel, acceptance, budgetAccess.getIfAvailable(() -> ComparisonBudgetAccess.UNAVAILABLE));
    }

    public ComparisonStore(KernelStore kernel, AcceptanceStore acceptance) {
        this(kernel, acceptance, ComparisonBudgetAccess.UNAVAILABLE);
    }

    ComparisonStore(KernelStore kernel, AcceptanceStore acceptance, ComparisonBudgetAccess budgetAccess) {
        this.kernel = kernel;
        this.acceptance = acceptance;
        this.budgetAccess = budgetAccess;
    }

    public Plan preview(String projectId, Input input) {
        var scenario = verifiedScenario(projectId, input.scenario());
        return kernel.database().read(connection -> plan(connection, projectId, input, scenario));
    }

    public Comparison start(String projectId, Input input) {
        ensureInstalled();
        acceptance.ensureInstalled();
        var key = KernelStore.commandKey(projectId, input.commandId(), "start_comparison", input);
        var previous = kernel.database().read(connection -> {
            KernelStore.project(connection, projectId);
            return KernelStore.replay(connection, key, Comparison.class);
        });
        if (previous != null) {
            return previous;
        }
        var scenario = verifiedScenario(projectId, input.scenario());

        return kernel.command(projectId, input.commandId(), "start_comparison", input, Comparison.class, (connection, project) -> {
            var plan = plan(connection, projectId, input, scenario);
            long graphRevision = KernelStore.graph(connection, projectId).revision();
            var left = startSide(connection, project, input.left(), scenario, graphRevision, plan.memoryBaselineSequence());
            var right = startSide(connection, project, input.right(), scenario, graphRevision, plan.memoryBaselineSequence());
            var result = new Comparison(UUID.randomUUID().toString(), projectId, plan, left, right);
            execute(connection, """
                INSERT INTO comparisons (project_id, id, content) VALUES (?, ?, ?)
                """, projectId, result.id(), JSON.writeValueAsString(result));
            KernelStore.appendEvent(connection, projectId, "comparison.started", JSON.createObjectNode()
                .put("comparisonId", result.id()).put("leftRunId", left.runId()).put("rightRunId", right.runId()));
            return result;
        });
    }

    public List<Summary> list(String projectId) {
        ensureInstalled();
        return kernel.database().read(connection -> {
            KernelStore.project(connection, projectId);
            return KernelDatabase.list(connection, "SELECT content FROM comparisons WHERE project_id = ? ORDER BY rowid DESC",
                row -> {
                    var comparison = JSON.readValue(row.getString(1), Comparison.class);
                    var plan = comparison.plan();
                    return new Summary(comparison.id(), plan.scenario().goal(), plan.left(), plan.right());
                }, projectId);
        });
    }

    public Comparison get(String projectId, String comparisonId) {
        ensureInstalled();
        return kernel.database().read(connection -> {
            KernelStore.project(connection, projectId);
            var found = one(connection, "SELECT content FROM comparisons WHERE project_id = ? AND id = ?",
                row -> JSON.readValue(row.getString(1), Comparison.class), projectId, comparisonId);
            if (found == null) {
                throw KernelProblem.missing("Comparison");
            }
            return found;
        });
    }

    public Report report(String projectId, String comparisonId) {
        return report(projectId, comparisonId, System.currentTimeMillis());
    }

    Report report(String projectId, String comparisonId, long now) {
        var comparison = get(projectId, comparisonId);
        record TimingPair(ComparisonTiming.Durations left, ComparisonTiming.Durations right) {}
        var timing = kernel.database().read(connection -> new TimingPair(
            ComparisonTiming.read(connection, projectId, comparison.left().runId(), now),
            ComparisonTiming.read(connection, projectId, comparison.right().runId(), now)));
        return new Report(comparison, reportSide(comparison, "left", comparison.left().runId(), timing.left()),
            reportSide(comparison, "right", comparison.right().runId(), timing.right()));
    }

    static KernelModels.Graph pinnedGraph(Connection connection, String projectId, String runId) throws SQLException {
        if (runId == null || !hasPins(connection)) {
            return null;
        }
        return one(connection, "SELECT content FROM comparison_run_graphs WHERE project_id = ? AND run_id = ?",
            row -> JSON.readValue(row.getString(1), KernelModels.Graph.class), projectId, runId);
    }

    static BudgetRequirement requiredBudget(Connection connection, String projectId, String runId) throws SQLException {
        if (runId == null || !hasPins(connection)) {
            return null;
        }
        return one(connection, """
            SELECT id, json_extract(content, '$.plan.perSide'), json_extract(content, '$.plan.total')
            FROM comparisons WHERE project_id = ? AND (
                json_extract(content, '$.left.runId') = ? OR json_extract(content, '$.right.runId') = ?)
            """, row -> new BudgetRequirement(projectId, row.getString(1), runId,
                JSON.readValue(row.getString(2), Budget.class), JSON.readValue(row.getString(3), Budget.class)),
            projectId, runId, runId);
    }

    static List<String> initialContext(Connection connection, String projectId, String runId) throws SQLException {
        if (runId == null || !hasPins(connection)) {
            return List.of();
        }
        var context = one(connection, """
            SELECT json_extract(content, '$.plan.scenario.initialContext')
            FROM comparisons WHERE project_id = ? AND (
                json_extract(content, '$.left.runId') = ? OR json_extract(content, '$.right.runId') = ?)
            """, row -> JSON.readTree(row.getString(1)), projectId, runId, runId);
        return context == null ? List.of() : context.valueStream().map(JsonNode::stringValue).toList();
    }

    static String counterpart(Connection connection, String projectId, String runId) throws SQLException {
        if (!hasPins(connection)) {
            return null;
        }
        return one(connection, """
            SELECT CASE WHEN json_extract(content, '$.left.runId') = ?
                THEN json_extract(content, '$.right.runId') ELSE json_extract(content, '$.left.runId') END
            FROM comparisons WHERE project_id = ? AND (
                json_extract(content, '$.left.runId') = ? OR json_extract(content, '$.right.runId') = ?)
            """, row -> row.getString(1), runId, projectId, runId, runId);
    }

    static boolean hasPins(Connection connection) throws SQLException {
        return one(connection, "SELECT 1 FROM sqlite_schema WHERE name = 'comparison_run_graphs' AND type = 'table'",
            row -> row.getInt(1)) != null;
    }

    private Side startSide(Connection connection, KernelModels.Project project, PresetModels.Selection selection,
                           Scenario scenario, long graphRevision, long baselineSequence) throws SQLException {
        var template = KernelStore.graphFromPreset(KernelStore.selectedPreset(connection, selection), graphRevision);
        var prefix = UUID.randomUUID().toString() + "/";
        var agents = template.agents().stream().map(agent -> {
            var copy = ((ObjectNode) agent).deepCopy();
            copy.put("id", prefix + copy.path("id").stringValue());
            return (JsonNode) copy;
        }).toList();
        var links = template.links().stream().map(link -> {
            var copy = ((ObjectNode) link).deepCopy();
            copy.put("fromAgentId", prefix + copy.path("fromAgentId").stringValue());
            copy.put("toAgentId", prefix + copy.path("toAgentId").stringValue());
            return (JsonNode) copy;
        }).toList();
        var graph = new KernelModels.Graph(graphRevision, prefix + template.entryAgentId(), agents, links,
            template.rules(), template.sourcePreset());
        var run = kernel.insertRun(connection, project, graph, scenario.goal(),
            scenario.criteria().stream().map(AcceptanceModels.Criterion::expected).toList(), scenario.base());
        execute(connection, "INSERT INTO comparison_run_graphs (project_id, run_id, content) VALUES (?, ?, ?)",
            project.id(), run.id(), JSON.writeValueAsString(graph));
        ComparisonTiming.start(connection, project.id(), run.id());
        AcceptanceStore.seedCriteria(connection, project.id(), run.id(), scenario.criteria());
        execute(connection, "INSERT INTO comparison_memory_scopes (project_id, run_id, baseline_seq) VALUES (?, ?, ?)",
            project.id(), run.id(), baselineSequence);
        for (String material : scenario.initialContext()) {
            KernelStore.insertMessage(connection, project.id(), run.entrySessionId(), "user", material);
        }
        return new Side(run.id(), run.entrySessionId(), graph);
    }

    private static Plan plan(Connection connection, String projectId, Input input, Scenario scenario) throws SQLException {
        var left = KernelStore.selectedPreset(connection, input.left());
        var right = KernelStore.selectedPreset(connection, input.right());
        if (left.configuration().entryAgentId() == null || right.configuration().entryAgentId() == null) {
            throw KernelProblem.invalid("Both compared presets need an entry agent");
        }
        var leftLabel = new PresetModels.AtStart(input.left(), left.name());
        var rightLabel = new PresetModels.AtStart(input.right(), right.name());
        return new Plan(scenario, leftLabel, rightLabel, input.perSide(), total(input.perSide()),
            memoryCutoff(connection, projectId));
    }

    private static long memoryCutoff(Connection connection, String projectId) throws SQLException {
        boolean installed = one(connection, "SELECT 1 FROM sqlite_schema WHERE name = 'memory_findings' AND type = 'table'",
            row -> row.getInt(1)) != null;
        return installed ? one(connection, "SELECT COALESCE(MAX(seq), 0) FROM memory_findings WHERE project_id = ?",
            row -> row.getLong(1), projectId) : 0;
    }

    private Scenario verifiedScenario(String projectId, Scenario scenario) {
        if (scenario == null || blank(scenario.goal()) || blank(scenario.base()) || blank(scenario.standVersion())
                || scenario.initialContext() == null || scenario.initialContext().stream().anyMatch(ComparisonStore::blank)) {
            throw KernelProblem.invalid("Comparison requires a pinned goal, Git base, stand version and initial context");
        }
        AcceptanceStore.checkCriteria(scenario.criteria());
        var project = kernel.database().read(connection -> KernelStore.project(connection, projectId));
        if (project.directory() == null) {
            throw KernelProblem.invalid("Comparison requires a Git project");
        }
        String base = KernelGit.base(project.directory(), scenario.base());
        return new Scenario(scenario.goal(), base, List.copyOf(scenario.criteria()), scenario.standVersion(),
            List.copyOf(scenario.initialContext()));
    }

    private static Budget total(Budget limit) {
        if (limit == null || limit.tokens() != null && limit.tokens() <= 0
            || limit.costMicros() != null && (limit.costMicros() <= 0 || limit.currency() == null
                || !limit.currency().matches("[A-Z]{3}"))
            || limit.tokens() == null && limit.costMicros() == null) {
            throw KernelProblem.invalid("Set a positive limit shared by both attempts");
        }
        try {
            return new Budget(doubleLimit(limit.tokens()), doubleLimit(limit.costMicros()), limit.currency());
        } catch (ArithmeticException overflow) {
            throw KernelProblem.invalid("Combined comparison limit is too large");
        }
    }

    private static Long doubleLimit(Long value) {
        return value == null ? null : Math.multiplyExact(value, 2);
    }

    private SideReport reportSide(Comparison comparison, String side, String runId, ComparisonTiming.Durations timing) {
        var state = acceptance.snapshot(comparison.projectId(), runId);
        Long patchVersion = state.patches().isEmpty() ? null : state.patches().getLast().version();
        long criteriaVersion = 1;
        var observations = comparison.plan().scenario().criteria().stream().map(criterion -> {
            var latest = state.reports().reversed().stream().filter(report -> patchVersion != null
                && patchVersion == report.pair().patchVersion() && criteriaVersion == report.pair().criteriaVersion()
                && criterion.id().equals(report.criterionId())).findFirst().orElse(null);
            return latest == null ? new Observation(criterion.id(), "pending", null, null)
                : new Observation(criterion.id(), latest.status(), latest.observation(), latest.artifactRef());
        }).toList();
        String reviewState = state.rounds().reversed().stream().filter(round -> patchVersion != null
            && patchVersion == round.pair().patchVersion() && criteriaVersion == round.pair().criteriaVersion())
            .map(AcceptanceModels.Round::state).findFirst().orElse(null);
        var outcomes = kernel.database().read(connection -> TurnJournal.outcomes(connection, comparison.projectId(), runId));
        var trace = outcomes.stream().flatMap(outcome -> outcome.trace().stream()).toList();
        var usage = trace.stream().map(TurnLoop.Trace::telemetry).map(TurnLoop.Telemetry::usage).toList();
        var input = measured(usage, TurnLoop.Usage::inputTokens);
        var cached = measured(usage, TurnLoop.Usage::cachedInputTokens);
        var output = measured(usage, TurnLoop.Usage::outputTokens);
        var models = trace.stream().map(traceItem -> traceItem.telemetry().model()).filter(model -> model != null)
            .distinct().toList();
        var summary = new Usage(trace.size(), input.size(), cached.size(), output.size(),
            totalTokens(input), totalTokens(cached), totalTokens(output), models);
        var limits = new BudgetRequirement(comparison.projectId(), comparison.id(), runId, comparison.plan().perSide(),
            comparison.plan().total());
        return new SideReport(side, runId, patchVersion, observations, reviewState, state.application(),
            budgetAccess.registered(limits) ? "registered" : "registration_required",
            outcomes.isEmpty() ? null : outcomes.getLast().state(), summary,
            budgetAccess.billedMicros(comparison.projectId(), runId, comparison.plan().perSide().currency()),
            timing.workMs(), timing.waitMs(), timing.workMs() == null ? kernel.database().read(connection ->
                TurnObservationStore.measuredTime(connection, comparison.projectId(), runId)) : null);
    }

    private static List<Long> measured(List<TurnLoop.Usage> usage, Function<TurnLoop.Usage, Long> field) {
        return usage.stream().map(field).filter(value -> value != null).toList();
    }

    private static Long totalTokens(List<Long> values) {
        try {
            return values.stream().reduce(Math::addExact).orElse(null);
        } catch (ArithmeticException overflow) {
            return null;
        }
    }

    private static boolean blank(String text) {
        return text == null || text.isBlank();
    }

    private synchronized void ensureInstalled() {
        if (!installed) {
            kernel.database().write(connection -> {
                BoardSessions.initialize(connection);
                execute(connection, """
                    CREATE TABLE IF NOT EXISTS comparisons (
                        project_id TEXT NOT NULL REFERENCES projects(id),
                        id TEXT NOT NULL,
                        content TEXT NOT NULL,
                        PRIMARY KEY(project_id, id)
                    )
                    """);
                execute(connection, """
                    CREATE TABLE IF NOT EXISTS comparison_run_graphs (
                        project_id TEXT NOT NULL,
                        run_id TEXT NOT NULL,
                        content TEXT NOT NULL,
                        PRIMARY KEY(project_id, run_id),
                        FOREIGN KEY(project_id, run_id) REFERENCES runs(project_id, id)
                    )
                    """);
                execute(connection, """
                    CREATE TABLE IF NOT EXISTS comparison_memory_scopes (
                        project_id TEXT NOT NULL,
                        run_id TEXT NOT NULL,
                        baseline_seq INTEGER NOT NULL,
                        PRIMARY KEY(project_id, run_id),
                        FOREIGN KEY(project_id, run_id) REFERENCES runs(project_id, id)
                    )
                    """);
                return null;
            });
            installed = true;
        }
    }
}
