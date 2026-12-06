package dev.graphharness.kernel;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

public final class PresetModels {
    private PresetModels() {}

    public record Selection(String presetId, Long version) {}

    public record AtStart(Selection selection, String name) {}

    public record Preset(String id, String name, boolean builtIn, long version, Configuration configuration) {}

    public record Create(String commandId, String name, Selection sourcePreset, String sourceProjectId,
                         Configuration configuration) {
        public Create(String name, Selection sourcePreset, String sourceProjectId, Configuration configuration) {
            this(null, name, sourcePreset, sourceProjectId, configuration);
        }
    }

    public record Rename(String name) {}

    public record SaveVersion(Long expectedVersion, Configuration configuration) {}

    public record Apply(String commandId, Selection selection, Long expectedRevision, boolean confirmed) {}

    public record Preview(KernelModels.Graph before, KernelModels.Graph after, List<Reference> unresolved) {}

    public record Configuration(String entryAgentId, List<Agent> agents, List<Link> links, Rules rules) {}

    public record TemplateSource(String templateId, long version) {}

    public record Agent(String id, String name, String description, String instructions, Route route,
                         List<String> skillRefs, List<String> mcpRefs, List<String> permissions,
                        @JsonInclude(JsonInclude.Include.NON_NULL) List<String> fileRoots, Integer taskLimit,
                        @JsonInclude(JsonInclude.Include.NON_NULL) TemplateSource sourceTemplate) {
        public Agent(String id, String name, String description, String instructions, Route route, List<String> skillRefs,
                     List<String> mcpRefs, List<String> permissions, List<String> fileRoots, Integer taskLimit) {
            this(id, name, description, instructions, route, skillRefs, mcpRefs, permissions, fileRoots, taskLimit, null);
        }

        Agent copy(String nextId, Route nextRoute, TemplateSource source) {
            return new Agent(nextId, name, description, instructions, nextRoute, skillRefs, mcpRefs, permissions,
                fileRoots, taskLimit, source);
        }
    }

    public record Route(String connectionId, String model, String effort) {}

    public record Link(String fromAgentId, String toAgentId, List<String> permissions) {}

    public record Rules(Integer maxParallelTasks, Integer maxRunTokens, Integer maxToolCalls,
                        String taskOrder, boolean reviewCommands, Integer votesToApprove,
                        boolean requireNonAuthorApproval) {}

    public record Reference(String agentId, String type, String key) {}
}
