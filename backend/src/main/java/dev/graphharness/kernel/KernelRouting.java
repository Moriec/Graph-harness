package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.one;
import static dev.graphharness.kernel.KernelStore.appendEvent;
import static dev.graphharness.kernel.KernelStore.graph;
import static dev.graphharness.kernel.KernelStore.insertMessage;
import static dev.graphharness.kernel.KernelStore.insertSession;
import static dev.graphharness.kernel.KernelStore.project;
import static dev.graphharness.kernel.KernelStore.requireText;
import static dev.graphharness.kernel.KernelStore.run;
import static dev.graphharness.kernel.KernelStore.session;

import dev.graphharness.kernel.KernelModels.Graph;
import dev.graphharness.kernel.KernelModels.Message;
import dev.graphharness.kernel.KernelModels.Run;
import dev.graphharness.kernel.KernelModels.Session;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
final class KernelRouting {
    private static final JsonMapper JSON = new JsonMapper();
    private final KernelStore store;
    private final KernelBoard board;
    private volatile boolean initialized;

    KernelRouting(KernelStore store, KernelBoard board) {
        this.store = store;
        this.board = board;
    }

    Peers peers(String projectId, String agentId) {
        return store.database().read(connection -> {
            project(connection, projectId);
            Graph current = graph(connection, projectId);
            GraphPermissions.agent(current, agentId);
            var grants = new LinkedHashMap<String, LinkedHashSet<String>>();
            for (var link : current.links()) {
                if (agentId.equals(link.path("fromAgentId").asString(""))) {
                    var permissions = grants.computeIfAbsent(link.path("toAgentId").asString(), key -> new LinkedHashSet<>());
                    link.path("permissions").valueStream().map(permission -> permission.asString(""))
                        .filter(permission -> !permission.isBlank()).forEach(permissions::add);
                }
            }
            var peers = grants.entrySet().stream().filter(entry -> !entry.getValue().isEmpty()).map(entry -> {
                var agent = GraphPermissions.agent(current, entry.getKey());
                return new Peer(entry.getKey(), agent.path("name").asString(), List.copyOf(entry.getValue()));
            }).toList();
            return new Peers(current.revision(), peers);
        });
    }

    Conversation conversation(String projectId, String runId) {
        initialize();
        return store.database().read(connection -> {
            var run = run(connection, projectId, runId);
            var owner = currentSession(connection, projectId, run);
            return new Conversation(owner.id(), owner.agentId());
        });
    }

    Conversation handoff(String projectId, String runId, Handoff input) {
        initialize();
        return store.command(projectId, input.commandId(), "handoff_conversation", new TargetRequest(runId, input),
            Conversation.class, (connection, project) -> {
                requireText(input.reason(), "Handoff reason is required");
                var run = run(connection, projectId, runId);
                var source = currentSession(connection, projectId, run);
                requireResponder(source, input.sessionId());
                var live = KernelStore.graphForRun(connection, projectId, runId);
                GraphPermissions.agent(live, source.agentId());
                GraphPermissions.agent(live, input.toAgentId());
                if (source.agentId().equals(input.toAgentId())
                    || !GraphPermissions.allows(live, source.agentId(), input.toAgentId(), "handoff")) {
                    throw KernelProblem.conflict("handoff_link_revoked", "Current graph does not allow this handoff");
                }
                var moved = move(connection, projectId, run, source, input.toAgentId());
                appendEvent(connection, projectId, "conversation.handed_off", JSON.createObjectNode()
                    .put("runId", runId).put("fromSessionId", source.id()).put("reason", input.reason())
                    .put("graphRevision", live.revision()).set("conversation", JSON.valueToTree(moved)));
                return moved;
            });
    }

    RoutedMessage message(String projectId, String runId, ConversationMessage input) {
        initialize();
        return store.command(projectId, input.commandId(), "conversation_message", new TargetRequest(runId, input),
            RoutedMessage.class, (connection, project) -> {
                requireText(input.text(), "Conversation message is required");
                var run = run(connection, projectId, runId);
                var current = currentSession(connection, projectId, run);
                var live = KernelStore.graphForRun(connection, projectId, runId);
                String role = input.sessionId() == null ? "user" : "assistant";
                String destinationId = current.id();
                if (input.sessionId() != null) {
                    requireResponder(current, input.sessionId());
                    GraphPermissions.agent(live, current.agentId());
                } else {
                    if (live.agents().stream().noneMatch(agent -> current.agentId().equals(agent.path("id").asString()))) {
                        if (live.entryAgentId() == null) {
                            throw KernelProblem.conflict("conversation_blocked", "The graph has no available entry agent");
                        }
                        var replacement = move(connection, projectId, run, current, live.entryAgentId());
                        destinationId = replacement.sessionId();
                        appendEvent(connection, projectId, "conversation.returned_to_entry", JSON.createObjectNode()
                            .put("runId", runId).set("conversation", JSON.valueToTree(replacement)));
                    }
                    execute(connection, """
                        INSERT INTO graph_conversations (project_id, run_id, session_id, last_user_text) VALUES (?, ?, ?, ?)
                        ON CONFLICT (project_id, run_id) DO UPDATE SET last_user_text = excluded.last_user_text
                        """, projectId, runId, destinationId, input.text());
                }
                var message = insertMessage(connection, projectId, destinationId, role, input.text());
                appendEvent(connection, projectId, "conversation.message", JSON.createObjectNode()
                    .put("runId", runId).put("sessionId", destinationId).set("message", JSON.valueToTree(message)));
                return new RoutedMessage(destinationId, message);
            });
    }

    Question ask(String projectId, String sessionId, Ask input) {
        initialize();
        return store.command(projectId, input.commandId(), "ask_question", new TargetRequest(sessionId, input),
            Question.class, (connection, project) -> GraphQuestions.ask(connection, projectId, sessionId, input));
    }

    Question question(String projectId, String questionId) {
        initialize();
        return store.database().read(connection -> GraphQuestions.get(connection, projectId, questionId));
    }

    Question reply(String projectId, String questionId, Reply input) {
        initialize();
        return store.command(projectId, input.commandId(), "reply_question", new TargetRequest(questionId, input),
            Question.class, (connection, project) -> GraphQuestions.reply(connection, projectId, questionId, input));
    }

    Transfer transfer(String projectId, String sessionId, TransferInput input) {
        initialize();
        return ProjectTransfers.open(store, projectId, sessionId, input);
    }

    Transfer transferStatus(String projectId, String sessionId, String taskId) {
        initialize();
        return store.database().read(connection -> ProjectTransfers.status(connection, projectId, sessionId, taskId));
    }

    private void initialize() {
        if (!initialized) {
            initializeOnce();
        }
    }

    private synchronized void initializeOnce() {
        if (initialized) {
            return;
        }
        board.initialize();
        store.database().write(connection -> {
            execute(connection, """
                CREATE TABLE IF NOT EXISTS graph_conversations (
                    project_id TEXT NOT NULL, run_id TEXT NOT NULL, session_id TEXT NOT NULL, last_user_text TEXT,
                    PRIMARY KEY (project_id, run_id),
                    FOREIGN KEY (project_id, run_id) REFERENCES runs(project_id, id),
                    FOREIGN KEY (project_id, session_id) REFERENCES sessions(project_id, id)
                )
                """);
            GraphQuestions.initialize(connection);
            ProjectTransfers.initialize(connection);
            return null;
        });
        initialized = true;
    }

    private static Conversation move(Connection connection, String projectId, Run run, Session source, String targetAgent)
        throws SQLException {
        var next = new Session(id(), run.id(), targetAgent);
        insertSession(connection, projectId, next);
        var original = one(connection, """
            SELECT last_user_text FROM graph_conversations WHERE project_id = ? AND run_id = ?
            """, row -> row.getString(1), projectId, run.id());
        insertMessage(connection, projectId, next.id(), "user", original == null ? run.goal() : original);
        execute(connection, """
            INSERT INTO graph_conversations (project_id, run_id, session_id) VALUES (?, ?, ?)
            ON CONFLICT (project_id, run_id) DO UPDATE SET session_id = excluded.session_id
            """, projectId, run.id(), next.id());
        BoardSessions.close(connection, projectId, source.id());
        return new Conversation(next.id(), targetAgent);
    }

    private static Session currentSession(Connection connection, String projectId, Run run) throws SQLException {
        String routed = one(connection, """
            SELECT session_id FROM graph_conversations WHERE project_id = ? AND run_id = ?
            """, row -> row.getString(1), projectId, run.id());
        return session(connection, projectId, routed == null ? run.entrySessionId() : routed);
    }

    private static void requireResponder(Session current, String sessionId) {
        if (!Objects.equals(current.id(), sessionId)) {
            throw KernelProblem.conflict("conversation_responder_changed", "Session is no longer the conversation responder");
        }
    }

    static boolean hasTable(Connection connection, String name) throws SQLException {
        return one(connection, "SELECT 1 FROM sqlite_schema WHERE type = 'table' AND name = ?",
            row -> row.getInt(1), name) != null;
    }

    static List<String> materials(List<String> values) {
        if (values == null) {
            return List.of();
        }
        values.forEach(value -> requireText(value, "Selected material must contain text"));
        return List.copyOf(values);
    }

    static String prompt(String text, List<String> material) {
        return material.isEmpty() ? text : text + "\n\nSelected context:\n" + String.join("\n", material);
    }

    static String id() {
        return UUID.randomUUID().toString();
    }

    record Peer(String agentId, String name, List<String> permissions) {}
    record Peers(long graphRevision, List<Peer> peers) {}
    record Handoff(String commandId, String sessionId, String toAgentId, String reason) {}
    record Conversation(String sessionId, String agentId) {}
    record ConversationMessage(String commandId, String sessionId, String text) {}
    record RoutedMessage(String sessionId, Message message) {}
    record Ask(String commandId, String targetAgentId, String text, List<String> context) {}
    record Reply(String commandId, String sessionId, String text) {}
    record Question(String id, String originSessionId, String answerSessionId, String originAgentId,
                    String targetAgentId, String text, List<String> context, long graphRevision, String status,
                    String blockReason, String answer) {
        Question transition(String status, String reason, String answer) {
            return new Question(id, originSessionId, answerSessionId, originAgentId, targetAgentId, text, context,
                graphRevision, status, reason, answer);
        }
    }
    record TransferInput(String commandId, String targetProjectId, String text, List<String> materials) {}
    record Transfer(String projectId, String runId, String taskId, String targetAgentId, String status, String result) {}
    private record TargetRequest(String target, Object input) {}
}
