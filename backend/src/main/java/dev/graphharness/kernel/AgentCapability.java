package dev.graphharness.kernel;

import dev.graphharness.turn.TurnLoop.*;
import java.util.List;
import tools.jackson.databind.JsonNode;

/** Service-side dispatch only. The caller derives context from the stored session for each action. */
interface AgentCapability {
    record Context(Scope scope, KernelModels.Project project, KernelModels.Run run, JsonNode agent, String userMessageId) {}
    List<Tool> tools(Context context);
    String execute(Context context,Call call);
    default void afterTurn(String project,String session) {}
}
