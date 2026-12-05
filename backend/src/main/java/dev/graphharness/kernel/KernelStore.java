package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.list;
import static dev.graphharness.kernel.KernelDatabase.one;
import static dev.graphharness.kernel.KernelModels.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

@Component
public final class KernelStore {
    private static final JsonMapper JSON = JsonMapper.builder().enable(JsonNodeFeature.WRITE_PROPERTIES_SORTED).build();
    private static final int EVENT_PAGE_SIZE = 100;
    private static final String PERSONAL = "personal";
    private static final Set<String> MESSAGE_ROLES = Set.of("user", "assistant");

    private final KernelDatabase storage;

    @Autowired
    KernelStore(@Value("${HARNESS_KERNEL_DB_FILE:}") String filename) {
        this(filename.isBlank() ? null : Path.of(filename));
    }

    public KernelStore(Path filename) {
        storage = filename == null ? null : new KernelDatabase(filename);
    }

    public Project openProject(String directory) {
        requireText(directory, "Directory is required");
        String canonical = KernelGit.repository(directory);
        return database().write(connection -> {
            var existing = one(connection, "SELECT content FROM projects WHERE directory = ?",
                row -> read(row, Project.class), canonical);
            if (existing != null) {
                return existing;
            }
            var project = new Project(id(), "repository", canonical, null);
            insertProject(connection, project, new Graph(0, null, List.of(), List.of()));
            return project;
        });
    }

    public Project openPersonal() {
        return database().write(connection -> {
            var existing = one(connection, "SELECT content FROM projects WHERE kind = 'personal'",
                row -> read(row, Project.class));
            if (existing != null) {
                return existing;
            }
            String agentId = id();
            var session = new Session(id(), null, agentId);
            var project = new Project(id(), PERSONAL, null, session.id());
            var agent = JSON.createObjectNode().put("id", agentId).put("name", "Assistant");
            insertProject(connection, project, new Graph(1, agentId, List.of(agent), List.of()));
            insertSession(connection, project.id(), session);
            return project;
        });
    }

    public Graph saveGraph(String projectId, SaveGraph input) {
        return command(projectId, input.commandId(), "save_graph", input, Graph.class, (connection, project) -> {
            var current = graph(connection, projectId);
            if (input.expectedRevision() == null || input.expectedRevision() < 0) {
                throw KernelProblem.invalid("Expected graph revision is required");
            }
            if (current.revision() != input.expectedRevision()) {
                throw KernelProblem.conflict("graph_revision_conflict", "Graph revision has changed");
            }
            var updated = validatedGraph(input, current.revision() + 1);
            if (PERSONAL.equals(project.kind()) && (updated.agents().size() != 1
                || !Objects.equals(updated.entryAgentId(), current.entryAgentId()) || !updated.links().isEmpty())) {
                throw KernelProblem.invalid("Personal graph must retain its single entry agent");
            }
            insertGraph(connection, projectId, updated);
            appendEvent(connection, projectId, "graph.saved", updated);
            return updated;
        });
    }

    public Run startRun(String projectId, StartRun input) {
        return command(projectId, input.commandId(), "start_run", input, Run.class, (connection, project) -> {
            requireText(input.goal(), "Run goal is required");
            var graph = graph(connection, projectId);
            if (graph.entryAgentId() == null) {
                throw KernelProblem.conflict("missing_entry_agent", "Graph has no entry agent");
            }
            var criteria = input.criteria() == null ? List.<String>of() : input.criteria();
            criteria.forEach(item -> requireText(item, "Run criteria must contain text"));
            String base = KernelGit.base(project.directory(), input.gitBase());
            String runId = id();
            var session = new Session(id(), runId, graph.entryAgentId());
            var run = new Run(runId, input.goal(), List.copyOf(criteria), base, graph.revision(), graph.entryAgentId(),
                session.id());
            execute(connection, "INSERT INTO runs (project_id, id, graph_revision, content) VALUES (?, ?, ?, ?)",
                projectId, run.id(), run.graphRevision(), JSON.writeValueAsString(run));
            insertSession(connection, projectId, session);
            appendEvent(connection, projectId, "run.started", JSON.createObjectNode()
                .set("run", JSON.valueToTree(run)).set("session", JSON.valueToTree(session)));
            return run;
        });
    }

    public Run getRun(String projectId, String runId) {
        return database().read(connection -> {
            project(connection, projectId);
            return run(connection, projectId, runId);
        });
    }

    public Snapshot snapshot(String projectId) {
        return database().read(connection -> new Snapshot(
            project(connection, projectId),
            graph(connection, projectId),
            list(connection, "SELECT content FROM runs WHERE project_id = ? ORDER BY rowid",
                row -> read(row, Run.class), projectId),
            list(connection, "SELECT content FROM sessions WHERE project_id = ? ORDER BY rowid",
                row -> read(row, Session.class), projectId),
            cursor(projectId, one(connection, "SELECT COALESCE(MAX(sequence), 0) FROM events WHERE project_id = ?",
                row -> row.getLong(1), projectId))));
    }

    public Message appendMessage(String projectId, String sessionId, AppendMessage input) {
        return command(projectId, input.commandId(), "append_message", new SessionMessage(sessionId, input),
            Message.class, (connection, project) -> {
                session(connection, projectId, sessionId);
                if (input.role() == null || !MESSAGE_ROLES.contains(input.role())) {
                    throw KernelProblem.invalid("Message role must be user or assistant");
                }
                requireText(input.text(), "Message text is required");
                var message = new Message(id(), input.role(), input.text());
                execute(connection, "INSERT INTO messages (project_id, session_id, content) VALUES (?, ?, ?)",
                    projectId, sessionId, JSON.writeValueAsString(message));
                appendEvent(connection, projectId, "session.message_appended", JSON.createObjectNode()
                    .put("sessionId", sessionId).set("message", JSON.valueToTree(message)));
                return message;
            });
    }

    public List<Message> messages(String projectId, String sessionId) {
        return database().read(connection -> {
            project(connection, projectId);
            session(connection, projectId, sessionId);
            return list(connection, "SELECT content FROM messages WHERE project_id = ? AND session_id = ? ORDER BY sequence",
                row -> read(row, Message.class), projectId, sessionId);
        });
    }

    public EventPage events(String projectId, String after) {
        return database().read(connection -> {
            project(connection, projectId);
            long position = eventPosition(connection, projectId, after);
            var events = list(connection, """
                SELECT sequence, type, content FROM events
                WHERE project_id = ? AND sequence > ? ORDER BY sequence LIMIT ?
                """, row -> new Event(cursor(projectId, row.getLong(1)), row.getString(2),
                    JSON.readTree(row.getString(3))), projectId, position, EVENT_PAGE_SIZE);
            String next = events.isEmpty() ? cursor(projectId, position) : events.getLast().cursor();
            return new EventPage(next, events);
        });
    }

    private <T> T command(String projectId, String commandId, String operation, Object input, Class<T> resultType,
                          Command<T> action) {
        requireText(commandId, "Command ID is required");
        if (commandId.length() > 200) {
            throw KernelProblem.invalid("Command ID is too long");
        }
        String fingerprint = fingerprint(input);
        return database().write(connection -> {
            var project = project(connection, projectId);
            var existing = one(connection, """
                SELECT operation, fingerprint, result FROM commands WHERE project_id = ? AND id = ?
                """, row -> new SavedCommand(row.getString(1), row.getString(2), row.getString(3)), projectId, commandId);
            if (existing != null) {
                if (!operation.equals(existing.operation()) || !fingerprint.equals(existing.fingerprint())) {
                    throw KernelProblem.conflict("command_id_conflict", "Command ID already used with different content");
                }
                return JSON.readValue(existing.result(), resultType);
            }
            T result = action.run(connection, project);
            execute(connection, """
                INSERT INTO commands (project_id, id, operation, fingerprint, result) VALUES (?, ?, ?, ?, ?)
                """, projectId, commandId, operation, fingerprint, JSON.writeValueAsString(result));
            return result;
        });
    }

    private KernelDatabase database() {
        if (storage == null) {
            throw KernelProblem.unavailable("Kernel storage is not configured", null);
        }
        return storage;
    }

    private static Project project(Connection connection, String id) throws SQLException {
        var project = one(connection, "SELECT content FROM projects WHERE id = ?", row -> read(row, Project.class), id);
        if (project == null) {
            throw KernelProblem.missing("Project");
        }
        return project;
    }

    private static void insertProject(Connection connection, Project project, Graph graph) throws SQLException {
        execute(connection, "INSERT INTO projects (id, kind, directory, content) VALUES (?, ?, ?, ?)",
            project.id(), project.kind(), project.directory(), JSON.writeValueAsString(project));
        insertGraph(connection, project.id(), graph);
        appendEvent(connection, project.id(), "project.opened", project);
    }

    private static Graph graph(Connection connection, String projectId) throws SQLException {
        return one(connection, "SELECT content FROM graphs WHERE project_id = ? ORDER BY revision DESC LIMIT 1",
            row -> read(row, Graph.class), projectId);
    }

    private static void insertGraph(Connection connection, String projectId, Graph graph) throws SQLException {
        execute(connection, "INSERT INTO graphs (project_id, revision, content) VALUES (?, ?, ?)",
            projectId, graph.revision(), JSON.writeValueAsString(graph));
    }

    private static Graph validatedGraph(SaveGraph input, long revision) {
        if (input.agents() == null || input.links() == null) {
            throw KernelProblem.invalid("Graph agents and links are required");
        }
        var agentIds = new HashSet<String>();
        for (var agent : input.agents()) {
            requireObject(agent, "Agent must be an object");
            String agentId = agent.path("id").stringValue(null);
            requireText(agentId, "Agent ID is required");
            requireText(agent.path("name").stringValue(null), "Agent name is required");
            if (!agentIds.add(agentId)) {
                throw KernelProblem.invalid("Agent IDs must be unique in a graph");
            }
            if (agent.has("x") || agent.has("y") || agent.has("position")) {
                throw KernelProblem.invalid("Agent coordinates belong to graph layout");
            }
        }
        if (input.entryAgentId() != null && !agentIds.contains(input.entryAgentId())) {
            throw KernelProblem.invalid("Entry agent must belong to the graph");
        }
        for (var link : input.links()) {
            requireObject(link, "Link must be an object");
            if (!agentIds.contains(link.path("fromAgentId").stringValue(null))
                || !agentIds.contains(link.path("toAgentId").stringValue(null))) {
                throw KernelProblem.invalid("Link endpoints must belong to the graph");
            }
        }
        return new Graph(revision, input.entryAgentId(), List.copyOf(input.agents()), List.copyOf(input.links()));
    }

    private static Run run(Connection connection, String projectId, String runId) throws SQLException {
        var result = one(connection, "SELECT content FROM runs WHERE project_id = ? AND id = ?",
            row -> read(row, Run.class), projectId, runId);
        if (result == null) {
            throw KernelProblem.missing("Run");
        }
        return result;
    }

    private static Session session(Connection connection, String projectId, String sessionId) throws SQLException {
        var result = one(connection, "SELECT content FROM sessions WHERE project_id = ? AND id = ?",
            row -> read(row, Session.class), projectId, sessionId);
        if (result == null) {
            throw KernelProblem.missing("Session");
        }
        return result;
    }

    private static void insertSession(Connection connection, String projectId, Session session) throws SQLException {
        execute(connection, "INSERT INTO sessions (project_id, id, run_id, content) VALUES (?, ?, ?, ?)",
            projectId, session.id(), session.runId(), JSON.writeValueAsString(session));
    }

    private static void appendEvent(Connection connection, String projectId, String type, Object content)
        throws SQLException {
        execute(connection, "INSERT INTO events (project_id, type, content) VALUES (?, ?, ?)",
            projectId, type, JSON.writeValueAsString(content));
    }

    private static long eventPosition(Connection connection, String projectId, String after) throws SQLException {
        if (after == null || after.equals(cursor(projectId, 0))) {
            return 0;
        }
        String prefix = projectId + ":";
        if (after.startsWith(prefix)) {
            try {
                long position = Long.parseLong(after.substring(prefix.length()));
                var present = one(connection, "SELECT sequence FROM events WHERE project_id = ? AND sequence = ?",
                    row -> row.getLong(1), projectId, position);
                if (present != null && after.equals(cursor(projectId, position))) {
                    return position;
                }
            } catch (NumberFormatException ignored) {
                // Invalid and expired cursors use the same snapshot recovery path.
            }
        }
        throw new KernelProblem(HttpStatus.GONE, "cursor_unavailable", "Event cursor unavailable");
    }

    private static String cursor(String projectId, long sequence) {
        return projectId + ":" + sequence;
    }

    private static String fingerprint(Object value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(JSON.writeValueAsString(value).getBytes(UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static <T> T read(ResultSet row, Class<T> type) throws SQLException {
        return JSON.readValue(row.getString(1), type);
    }

    private static void requireText(String value, String message) {
        if (value == null || value.isBlank()) {
            throw KernelProblem.invalid(message);
        }
    }

    private static void requireObject(JsonNode value, String message) {
        if (value == null || !value.isObject()) {
            throw KernelProblem.invalid(message);
        }
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    @FunctionalInterface
    private interface Command<T> {
        T run(Connection connection, Project project) throws SQLException;
    }

    private record SavedCommand(String operation, String fingerprint, String result) {}
    private record SessionMessage(String sessionId, AppendMessage message) {}
}
