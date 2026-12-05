package dev.graphharness.kernel;

import dev.graphharness.kernel.KernelModels.Graph;
import java.util.Objects;
import tools.jackson.databind.JsonNode;

final class GraphPermissions {
    private GraphPermissions() {}

    static JsonNode agent(Graph graph, String agentId) {
        return graph.agents().stream().filter(node -> Objects.equals(agentId, node.path("id").asString(null)))
            .findFirst().orElseThrow(() -> KernelProblem.missing("Agent"));
    }

    static boolean allows(Graph graph, String from, String to, String permission) {
        return graph.links().stream().anyMatch(link -> from.equals(link.path("fromAgentId").asString(""))
            && to.equals(link.path("toAgentId").asString(""))
            && link.path("permissions").valueStream().anyMatch(value -> permission.equals(value.asString(""))));
    }
}
