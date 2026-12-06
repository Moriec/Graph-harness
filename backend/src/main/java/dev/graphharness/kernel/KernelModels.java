package dev.graphharness.kernel;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import tools.jackson.databind.JsonNode;

public final class KernelModels {
    private KernelModels() {}

    public record Project(String id, String kind, String directory, String personalSessionId) {}
    public record Graph(long revision, String entryAgentId, List<JsonNode> agents, List<JsonNode> links,
                        PresetModels.Rules rules, PresetModels.Selection sourcePreset) {
        public Graph(long revision, String entryAgentId, List<JsonNode> agents, List<JsonNode> links) {
            this(revision, entryAgentId, agents, links, null, null);
        }
    }
    public record SaveGraph(
        String commandId, Long expectedRevision, String entryAgentId, List<JsonNode> agents, List<JsonNode> links,
        @JsonInclude(JsonInclude.Include.NON_NULL) PresetModels.Rules rules
    ) {
        public SaveGraph(String commandId, Long expectedRevision, String entryAgentId, List<JsonNode> agents,
                         List<JsonNode> links) {
            this(commandId, expectedRevision, entryAgentId, agents, links, null);
        }
    }
    public record StartRun(String commandId, String goal, List<String> criteria, String gitBase) {}
    public record Run(
        String id, String goal, List<String> criteria, String gitBase, long graphRevision,
        String responsibleAgentId, String entrySessionId, PresetModels.AtStart presetAtStart
    ) {
        public Run(String id, String goal, List<String> criteria, String gitBase, long graphRevision,
                   String responsibleAgentId, String entrySessionId) {
            this(id, goal, criteria, gitBase, graphRevision, responsibleAgentId, entrySessionId, null);
        }
    }
    public record Session(String id, String runId, String agentId) {
        boolean isPersonalConversation(Project project) {
            return runId == null && "personal".equals(project.kind());
        }
    }
    public record OpenPersonalSession(String commandId) {}
    public record OpenSession(String commandId, String agentId) {}
    public record AgentPosition(String agentId, double x, double y) {}
    public record SavePosition(String commandId, Double x, Double y) {}
    public record Message(String id, String role, String text) {}
    public record AppendMessage(String commandId, String role, String text) {}
    public record Event(String cursor, String type, JsonNode data) {}
    public record EventPage(String nextCursor, List<Event> events) {}
    public record Snapshot(
        Project project, Graph graph, List<Run> runs, List<Session> sessions, List<AgentPosition> layout, String cursor
    ) {}
}
