package dev.graphharness.kernel;

import java.util.List;

public final class AcceptanceModels {
    private AcceptanceModels() {}

    public record Pair(long patchVersion, long criteriaVersion) {}
    public record Criterion(String id, String expected, String method) {}
    public record Criteria(long version, List<Criterion> items) {}
    public record Patch(long version, String base, String branch, String contentHash, String diff, String diffBase64,
                        List<String> authorIds) {}
    public record Report(Pair pair, String criterionId, String checkId, String status, String observation, String artifactRef) {}
    public record Reviewer(String agentId, String sessionId) {}
    public record Vote(String agentId, String sessionId, String decision, String reason, boolean author) {}
    public record Round(String id, Pair pair, int threshold, List<Reviewer> reviewers, List<Vote> votes, String state) {}
    public record CheckOutcome(Report report, String admission) {}
    public record ReviewContext(String roundId, Pair pair, Reviewer reviewer, Criteria criteria, Patch patch,
                                List<Report> reports, List<Vote> visibleVotes) {}
    public record Snapshot(List<Criteria> criteria, List<Patch> patches, List<Report> reports, List<Round> rounds,
                           String admission, Application application, Pair reviewedPair) {}

    public record Application(String id, Pair pair, String roundId, String state, String message) {}
    public record ConfirmApply(String commandId, Pair pair, String roundId, boolean confirmed) {}

    public record SetCriteria(String commandId, Long expectedVersion, List<Criterion> criteria) {}
    public record PublishPatch(String commandId, Long expectedVersion, String base, String branch, String diff,
                               String diffBase64, List<String> authorIds) {}
    public record RecordReport(String commandId, Pair pair, String criterionId, String checkId, String status,
                               String observation, String artifactRef) {}
    public record OpenRound(String commandId, Pair pair, List<String> reviewerIds, String replaceRoundId) {}
    public record CastVote(String commandId, String sessionId, String decision, String reason) {}
}
