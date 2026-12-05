package dev.graphharness.kernel;

import java.util.List;

public final class ComparisonModels {
    private ComparisonModels() {}

    public record Scenario(String goal, String base, List<AcceptanceModels.Criterion> criteria, String standVersion,
                           List<String> initialContext) {}
    public record Budget(Long tokens, Long costMicros, String currency) {}
    public record BudgetRequirement(String projectId, String comparisonId, String runId, Budget perSide, Budget total) {}
    public record Input(String commandId, PresetModels.Selection left, PresetModels.Selection right, Scenario scenario,
                        Budget perSide) {}
    public record Plan(Scenario scenario, PresetModels.AtStart left, PresetModels.AtStart right, Budget perSide, Budget total, long memoryBaselineSequence) {}
    public record Side(String runId, String entrySessionId, KernelModels.Graph graph) {}
    public record Comparison(String id, String projectId, Plan plan, Side left, Side right) {}
    public record Summary(String id, String goal, PresetModels.AtStart left, PresetModels.AtStart right) {}
    public record Observation(String criterionId, String status, String observation, String artifactRef) {}
    public record Usage(long gatewayTurns, long measuredInput, long measuredCachedInput, long measuredOutput,
                        Long inputTokens, Long cachedInputTokens, Long outputTokens, List<String> models) {}
    public record TurnTiming(long durationMs, long measuredTurns, long tracedTurns) {}
    public record SideReport(String side, String runId, Long patchVersion, List<Observation> observations,
                             String reviewState, AcceptanceModels.Application application, String budgetState, String turnState, Usage usage, Long costMicros,
                             Long workMs, Long waitMs, TurnTiming turnTiming) {}
    public record Report(Comparison comparison, SideReport left, SideReport right) {}
}
