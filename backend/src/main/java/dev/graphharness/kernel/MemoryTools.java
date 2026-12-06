package dev.graphharness.kernel;

import dev.graphharness.turn.TurnLoop.Call;
import dev.graphharness.turn.TurnLoop.Tool;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;

final class MemoryTools implements AgentCapability {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Tool SEARCH = new Tool("memory_search",
        "Find confirmed memory in this session's allowed scope. When asked to forget a fact, first search for it.",
        Map.of("type", "object", "properties", Map.of(
            "query", textSchema(1000), "id", textSchema(200), "taskId", textSchema(200)),
            "additionalProperties", false));
    private static final Tool PROPOSE = new Tool("memory_propose",
        "Propose a memory for owner confirmation. The current user message is the default source. "
            + "Omit messageId unless citing a known earlier message in this conversation.",
        Map.of("type", "object", "properties", Map.of(
            "messageId", textSchema(200), "kind", Map.of("type", "string", "enum", List.of("finding", "decision", "artifact")),
            "text", textSchema(4000), "taskId", textSchema(200)),
            "required", List.of("kind", "text"), "additionalProperties", false));
    private static final Tool FORGET = new Tool("memory_propose_forget",
        "When asked to forget something, use memory_search first. Propose forgetting exactly one matching saved "
            + "finding by its ID from the search results. If ambiguous, ask which finding. The owner must confirm "
            + "in the conversation before it is deleted.",
        Map.of("type", "object", "properties", Map.of("findingId", textSchema(200)),
            "required", List.of("findingId"), "additionalProperties", false));
    private final MemoryStore memory;

    MemoryTools(MemoryStore memory) {
        this.memory = memory;
    }

    private static Map<String, Object> textSchema(int maxLength) {
        return Map.of("type", "string", "maxLength", maxLength, "minLength", 1);
    }

    @Override public List<Tool> tools(Context context) {
        var grants = context.agent().path("permissions");
        if (!grants.isArray()) return List.of();
        var permitted = grants.valueStream().map(value -> value.asString("")).toList();
        if (permitted.contains(SEARCH.name()) && permitted.contains(PROPOSE.name())) return List.of(SEARCH, PROPOSE, FORGET);
        return List.of(SEARCH, PROPOSE).stream().filter(tool -> permitted.contains(tool.name())).toList();
    }

    @Override public String execute(Context context, Call call) {
        if (tools(context).stream().noneMatch(tool -> tool.name().equals(call.name()))) throw new SecurityException();
        var args = call.arguments();
        var project = context.scope().projectId();
        var session = context.scope().sessionId();
        if (call.name().equals(SEARCH.name())) {
            validate(args, Set.of("query", "id", "taskId"));
            return JSON.writeValueAsString(memory.search(project, session, (String) args.get("id"),
                (String) args.get("taskId"), (String) args.get("query"), 10));
        }
        var commandKey = UUID.nameUUIDFromBytes(("memory:" + session + ":" + call.callId())
            .getBytes(StandardCharsets.UTF_8)).toString();
        if (call.name().equals(FORGET.name())) {
            validate(args, Set.of("findingId"));
            var draft = memory.proposeForget(project, session, new MemoryStore.ProposeForget(commandKey,
                context.userMessageId(), (String) args.get("findingId")));
            return JSON.writeValueAsString(Map.of("proposalId", draft.id(), "state", "waiting_for_owner"));
        }
        validate(args, Set.of("messageId", "kind", "text", "taskId"));
        var sourceId = (String) args.getOrDefault("messageId", context.userMessageId());
        var pending = memory.propose(project, session, new MemoryStore.Propose(commandKey,
            sourceId, (String) args.get("kind"), (String) args.get("text"), (String) args.get("taskId")));
        return JSON.writeValueAsString(Map.of("proposalId", pending.id(), "state", "waiting_for_owner"));
    }

    private static void validate(Map<String, Object> args, Set<String> keys) {
        if (!keys.containsAll(args.keySet()) || args.values().stream().anyMatch(value -> !(value instanceof String))) {
            throw new IllegalArgumentException("Invalid memory arguments");
        }
    }
}
