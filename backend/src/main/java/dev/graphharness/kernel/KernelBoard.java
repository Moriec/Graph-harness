package dev.graphharness.kernel;

import static dev.graphharness.kernel.BoardSessions.COMPLETED;
import static dev.graphharness.kernel.BoardSessions.OUTCOME_UNKNOWN;
import static dev.graphharness.kernel.BoardSessions.READY;
import static dev.graphharness.kernel.BoardSessions.WAITING;
import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.list;
import static dev.graphharness.kernel.KernelDatabase.one;
import static dev.graphharness.kernel.KernelStore.appendEvent;
import static dev.graphharness.kernel.KernelStore.cursor;
import static dev.graphharness.kernel.KernelStore.insertSession;
import static dev.graphharness.kernel.KernelStore.project;
import static dev.graphharness.kernel.KernelStore.run;
import static dev.graphharness.kernel.KernelStore.session;
import static dev.graphharness.kernel.KernelStore.requireText;

import dev.graphharness.kernel.KernelModels.Graph;
import dev.graphharness.kernel.KernelModels.Session;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
final class KernelBoard {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String OPEN = "open";
    private static final String ACCEPTED = "accepted";
    private static final String VISIBLE_TASKS = """
        SELECT CASE WHEN x.run_id IS NOT NULL AND t.status <> 'completed'
            THEN json_set(t.content, '$.status', 'stopped') ELSE t.content END
        FROM board_tasks t LEFT JOIN stopped_runs x ON x.project_id = t.project_id AND x.run_id = t.run_id
        WHERE t.project_id = ?
        """;
    private final KernelStore store;
    private volatile boolean initialized;

    KernelBoard(KernelStore store) {
        this.store = store;
    }

    BoardSnapshot snapshot(String projectId) {
        initialize();
        return store.database().read(connection -> {
            project(connection, projectId);
            var tasks = list(connection, VISIBLE_TASKS + " ORDER BY t.sequence",
                row -> JSON.readValue(row.getString(1), Task.class), projectId);
            long position = one(connection, "SELECT COALESCE(MAX(sequence), 0) FROM events WHERE project_id = ?",
                row -> row.getLong(1), projectId);
            return new BoardSnapshot(tasks, cursor(projectId, position));
        });
    }

    Task openTask(String projectId, String runId, NewTask input) {
        initialize();
        return store.command(projectId, input.commandId(), "open_task", new ScopedRequest(runId, input), Task.class,
            (connection, project) -> {
                run(connection, projectId, runId);
                BoardSessions.requireRunning(connection, projectId, runId);
                var author = session(connection, projectId, input.authorSessionId());
                if (!Objects.equals(author.runId(), runId)) {
                    throw KernelProblem.missing("Session");
                }
                RunDelegation.requireInteractiveSession(connection, projectId, author.id(), runId);
                Graph currentGraph = KernelStore.graphForRun(connection, projectId, runId);
                GraphPermissions.agent(currentGraph, author.agentId());
                if (input.targetAgentId() != null) {
                    GraphPermissions.agent(currentGraph, input.targetAgentId());
                    requireTaskLink(currentGraph, author.agentId(), input.targetAgentId());
                }
                return insertTask(connection, projectId, runId, author, input.title(), input.expectedResult(),
                    input.targetAgentId(), input.dependencies());
            });
    }

    Task claim(String projectId, String taskId, String commandId, String agentId) {
        initialize();
        return store.command(projectId, commandId, "claim_task", new ScopedRequest(taskId, agentId), Task.class,
            (connection, project) -> claim(connection, projectId, taskId, agentId));
    }

    static Task claim(Connection connection, String projectId, String taskId, String agentId) throws SQLException {
        var current = task(connection, projectId, taskId);
        BoardSessions.requireRunning(connection, projectId, current.runId());
        Graph currentGraph = KernelStore.graphForRun(connection, projectId, current.runId());
        var agent = GraphPermissions.agent(currentGraph, agentId);
        boolean transfer = ACCEPTED.equals(current.status()) && agentId.equals(current.transferToAgentId());
        if (!OPEN.equals(current.status()) && !transfer) {
            throw KernelProblem.conflict("task_unavailable", "Task was already accepted or completed");
        }
        if (!transfer && current.targetAgentId() != null && !agentId.equals(current.targetAgentId())) {
            throw KernelProblem.conflict("task_addressed_elsewhere", "Task is addressed to another agent");
        }
        if (transfer) {
            requireTaskLink(currentGraph, current.assigneeAgentId(), agentId);
        } else if (current.targetAgentId() != null && current.authorAgentId() != null) {
            requireTaskLink(currentGraph, current.authorAgentId(), agentId);
        }
        if (!dependenciesComplete(connection, projectId, taskId)) {
            throw KernelProblem.conflict("task_dependencies_incomplete", "Task dependencies are incomplete");
        }
        if (!hasTaskCapacity(connection, projectId, agent)) {
            throw KernelProblem.conflict("task_capacity_exhausted", "Agent task capacity is exhausted");
        }
        var nextSession = new Session(id(), current.runId(), agentId);
        insertSession(connection, projectId, nextSession);
        if (transfer) {
            BoardSessions.close(connection, projectId, current.sessionId());
        }
        var assigned = current.withAssignment(ACCEPTED, agentId, nextSession.id(), null, null);
        saveTask(connection, projectId, assigned, transfer ? "task.transferred" : "task.claimed");
        return assigned;
    }

    Task proposeTransfer(String projectId, String taskId, String commandId, String sessionId, String toAgentId) {
        initialize();
        return store.command(projectId, commandId, "propose_task_transfer",
            new ScopedRequest(taskId, new TransferInput(sessionId, toAgentId)), Task.class, (connection, project) -> {
                var current = assignedTo(connection, projectId, taskId, sessionId);
                if (Objects.equals(current.assigneeAgentId(), toAgentId)) {
                    throw KernelProblem.invalid("Transfer requires a different agent");
                }
                Graph currentGraph = KernelStore.graphForRun(connection, projectId, current.runId());
                GraphPermissions.agent(currentGraph, toAgentId);
                requireTaskLink(currentGraph, current.assigneeAgentId(), toAgentId);
                var proposed = current.withAssignment(ACCEPTED, current.assigneeAgentId(), current.sessionId(),
                    toAgentId, null);
                saveTask(connection, projectId, proposed, "task.transfer_proposed");
                return proposed;
            });
    }

    Task complete(String projectId, String taskId, String commandId, String sessionId, String result) {
        initialize();
        return store.command(projectId, commandId, "complete_task",
            new ScopedRequest(taskId, new CompletionInput(sessionId, result)), Task.class, (connection, project) -> {
                requireText(result, "Task result is required");
                var current = assignedTo(connection, projectId, taskId, sessionId);
                GraphPermissions.agent(KernelStore.graphForRun(connection, projectId, current.runId()), current.assigneeAgentId());
                var completed = current.withAssignment(COMPLETED, current.assigneeAgentId(), current.sessionId(),
                    null, result);
                BoardSessions.close(connection, projectId, sessionId);
                saveTask(connection, projectId, completed, "task.completed");
                ProjectTransfers.completed(connection, projectId, completed);
                return completed;
            });
    }

    WorkOffer dispatch(String projectId, String agentId) {
        return dispatch(projectId, agentId, null);
    }

    WorkOffer dispatch(String projectId, String agentId, String comparisonRunId) {
        initialize();
        return store.database().read(connection -> {
            project(connection, projectId);
            Graph currentGraph = comparisonRunId == null ? KernelStore.graph(connection, projectId)
                : ComparisonStore.pinnedGraph(connection, projectId, comparisonRunId);
            if (currentGraph == null) {
                throw KernelProblem.missing("Comparison run");
            }
            var agent = GraphPermissions.agent(currentGraph, agentId);
            if (BoardSessions.modelBusy(connection, projectId, agentId)) {
                return new WorkOffer("idle", null, null);
            }
            String ready = BoardSessions.nextReady(connection, projectId, agentId, comparisonRunId);
            if (ready != null) {
                return new WorkOffer("session", ready, null);
            }
            if (!hasTaskCapacity(connection, projectId, agent)) {
                return new WorkOffer("idle", null, null);
            }
            var candidates = list(connection, """
                SELECT content FROM board_tasks candidate WHERE project_id = ?
                AND NOT EXISTS (SELECT 1 FROM stopped_runs x WHERE x.project_id = candidate.project_id AND x.run_id = candidate.run_id)
                AND (
                    (status = 'open' AND (target_agent_id IS NULL OR target_agent_id = ?))
                    OR (status = 'accepted' AND transfer_to_agent_id = ?)
                )
                AND NOT EXISTS (
                    SELECT 1 FROM board_dependencies d
                    JOIN board_tasks prerequisite ON prerequisite.project_id = d.project_id
                        AND prerequisite.id = d.prerequisite_id
                    WHERE d.project_id = candidate.project_id AND d.task_id = candidate.id
                        AND json_extract(prerequisite.content,'$.status') <> 'completed'
                )
                ORDER BY sequence
                """, row -> JSON.readValue(row.getString(1), Task.class), projectId, agentId, agentId);
            for (var candidate : candidates) {
                if (comparisonRunId == null ? ComparisonStore.pinnedGraph(connection, projectId, candidate.runId()) != null
                        : !comparisonRunId.equals(candidate.runId())) {
                    continue;
                }
                String source = OPEN.equals(candidate.status()) ? candidate.authorAgentId() : candidate.assigneeAgentId();
                if (source == null || (candidate.targetAgentId() == null && OPEN.equals(candidate.status()))
                    || allowsTask(currentGraph, source, agentId)) {
                    return new WorkOffer("task", null, candidate.id());
                }
            }
            return new WorkOffer("idle", null, null);
        });
    }

    WorkSession beginTurn(String projectId, String sessionId, String commandId) {
        initialize();
        return store.command(projectId, commandId, "begin_board_turn", sessionId, WorkSession.class,
            (connection, project) -> {
                RunDelegation.requireInteractiveSession(connection, projectId, sessionId, session(connection, projectId, sessionId).runId());
                return BoardSessions.begin(connection, projectId, sessionId);
            });
    }

    WorkSession finishTurn(String projectId, String sessionId, String commandId, String leaseId, String next) {
        initialize();
        return store.command(projectId, commandId, "finish_board_turn", new TurnFinish(sessionId, leaseId, next),
            WorkSession.class, (connection, project) -> {
                requireText(leaseId, "Turn lease ID is required");
                if (next == null || !BoardSessions.TURN_RESULTS.contains(next)) {
                    throw KernelProblem.invalid("Unknown session state");
                }
                return BoardSessions.finish(connection, projectId, sessionId, leaseId, null, next);
            });
    }

    WorkSession resume(String projectId, String sessionId, String commandId, boolean reconcileUnknown) {
        initialize();
        return store.command(projectId, commandId, "resume_board_session",
            new ScopedRequest(sessionId, reconcileUnknown), WorkSession.class, (connection, project) -> {
                var current = BoardSessions.state(connection, projectId, sessionId);
                if (OUTCOME_UNKNOWN.equals(current.status())) {
                    if (!reconcileUnknown) {
                        throw KernelProblem.conflict("turn_outcome_unknown",
                            "Previous turn outcome must be reconciled before resuming");
                    }
                    GraphQuestions.consumeDeferred(connection, projectId, sessionId);
                } else if (!WAITING.equals(current.status())) {
                    throw KernelProblem.conflict("session_not_waiting", "Session is not waiting");
                }
                return BoardSessions.set(connection, projectId, sessionId, current.closeAfterTurn() ? COMPLETED : READY);
            });
    }

    WorkSession work(String projectId, String sessionId) {
        initialize();
        return store.database().read(connection -> {
            project(connection, projectId);
            return new WorkSession(sessionId, BoardSessions.state(connection, projectId, sessionId).status(), null);
        });
    }

    void initialize() {
        if (!initialized) {
            initializeOnce();
        }
    }

    private synchronized void initializeOnce() {
        if (initialized) {
            return;
        }
        store.database().write(connection -> {
            execute(connection, """
                CREATE TABLE IF NOT EXISTS board_tasks (
                    sequence INTEGER PRIMARY KEY,
                    project_id TEXT NOT NULL,
                    id TEXT NOT NULL,
                    run_id TEXT NOT NULL,
                    target_agent_id TEXT,
                    assignee_agent_id TEXT,
                    transfer_to_agent_id TEXT,
                    session_id TEXT,
                    status TEXT NOT NULL CHECK(status IN ('open', 'accepted', 'completed')),
                    content TEXT NOT NULL,
                    UNIQUE (project_id, id),
                    FOREIGN KEY (project_id, run_id) REFERENCES runs(project_id, id),
                    FOREIGN KEY (project_id, session_id) REFERENCES sessions(project_id, id)
                )
                """);
            execute(connection, """
                CREATE INDEX IF NOT EXISTS board_assignment ON board_tasks(project_id, assignee_agent_id, status)
                """);
            execute(connection, """
                CREATE INDEX IF NOT EXISTS board_project_tasks ON board_tasks(project_id, sequence)
                """);
            execute(connection, """
                CREATE TABLE IF NOT EXISTS board_dependencies (
                    project_id TEXT NOT NULL, task_id TEXT NOT NULL, prerequisite_id TEXT NOT NULL,
                    PRIMARY KEY (project_id, task_id, prerequisite_id),
                    FOREIGN KEY (project_id, task_id) REFERENCES board_tasks(project_id, id),
                    FOREIGN KEY (project_id, prerequisite_id) REFERENCES board_tasks(project_id, id)
                )
                """);
            BoardSessions.initialize(connection);
            return null;
        });
        initialized = true;
    }

    static Task insertTask(Connection connection, String projectId, String runId, Session author, String title,
                           String expectedResult, String targetAgentId, List<String> prerequisites) throws SQLException {
        requireText(title, "Task title is required");
        requireText(expectedResult, "Expected task result is required");
        if (prerequisites != null) {
            prerequisites.forEach(value -> requireText(value, "Task dependency ID is required"));
        }
        var dependencies = prerequisites == null ? List.<String>of()
            : List.copyOf(new LinkedHashSet<>(prerequisites));
        for (String dependency : dependencies) {
            if (!runId.equals(task(connection, projectId, dependency).runId())) {
                throw KernelProblem.invalid("Task dependencies must belong to the same run");
            }
        }
        var task = new Task(id(), runId, author == null ? null : author.agentId(), author == null ? null : author.id(),
            title, expectedResult, targetAgentId, dependencies, OPEN, null, null, null, null);
        execute(connection, """
            INSERT INTO board_tasks (project_id, id, run_id, target_agent_id, status, content) VALUES (?, ?, ?, ?, ?, ?)
            """, projectId, task.id(), runId, targetAgentId, task.status(), JSON.writeValueAsString(task));
        for (var dependency : dependencies) {
            execute(connection, "INSERT INTO board_dependencies (project_id, task_id, prerequisite_id) VALUES (?, ?, ?)",
                projectId, task.id(), dependency);
        }
        appendEvent(connection, projectId, "task.opened", task);
        return task;
    }

    static Task task(Connection connection, String projectId, String taskId) throws SQLException {
        var task = one(connection, VISIBLE_TASKS + " AND t.id = ?",
            row -> JSON.readValue(row.getString(1), Task.class), projectId, taskId);
        if (task == null) {
            throw KernelProblem.missing("Task");
        }
        return task;
    }

    private static Task assignedTo(Connection connection, String projectId, String taskId, String sessionId)
        throws SQLException {
        var task = task(connection, projectId, taskId);
        if (!ACCEPTED.equals(task.status())) {
            throw KernelProblem.conflict("task_unavailable", "Task does not have an active assignment");
        }
        RunDelegation.requireInteractiveSession(connection, projectId, task.sessionId(), task.runId());
        if (!task.sessionId().equals(sessionId)) {
            throw KernelProblem.conflict("task_wrong_session", "Task belongs to another session");
        }
        return task;
    }

    static boolean hasTaskCapacity(Connection connection, String projectId, JsonNode agent) throws SQLException {
        var capacity = agent.path("taskLimit");
        int limit = capacity.isIntegralNumber() ? Math.max(0, capacity.asInt()) : 1;
        return limit > 0 && occupied(connection, projectId, agent.path("id").asString()) < limit;
    }

    private static long occupied(Connection connection, String projectId, String agentId) throws SQLException {
        return one(connection, """
            SELECT COUNT(*) FROM board_tasks t WHERE project_id = ? AND assignee_agent_id = ? AND status = 'accepted'
            AND NOT EXISTS (SELECT 1 FROM stopped_runs x WHERE x.project_id = t.project_id AND x.run_id = t.run_id)
            """, row -> row.getLong(1), projectId, agentId);
    }

    private static boolean dependenciesComplete(Connection connection, String projectId, String taskId)
        throws SQLException {
        return one(connection, """
            SELECT 1 FROM board_dependencies dependency
            JOIN board_tasks prerequisite
                ON prerequisite.project_id = dependency.project_id AND prerequisite.id = dependency.prerequisite_id
            WHERE dependency.project_id = ? AND dependency.task_id = ? AND json_extract(prerequisite.content,'$.status') <> 'completed'
            LIMIT 1
            """, row -> row.getInt(1), projectId, taskId) == null;
    }

    static void finishDelegation(Connection c, String project, String taskId, String sessionId, boolean passed,
                                 String result) throws SQLException {
        var task = task(c, project, taskId);
        if (!ACCEPTED.equals(task.status()) || !sessionId.equals(task.sessionId())) {
            if (passed) throw KernelProblem.conflict("task_unavailable", "Task assignment changed");
            return;
        }
        var finished = task.withAssignment(passed ? COMPLETED : "failed", task.assigneeAgentId(), sessionId, null, result);
        BoardSessions.close(c, project, sessionId);
        saveTask(c, project, finished, passed ? "task.completed" : "task.failed");
    }

    private static void saveTask(Connection connection, String projectId, Task task, String type) throws SQLException {
        // The legacy index column tracks queue lifecycle. A failed task is terminal, but does not satisfy dependencies.
        execute(connection, """
            UPDATE board_tasks SET status = ?, assignee_agent_id = ?, session_id = ?, transfer_to_agent_id = ?, content = ?
            WHERE project_id = ? AND id = ?
            """, "failed".equals(task.status()) ? COMPLETED : task.status(), task.assigneeAgentId(), task.sessionId(), task.transferToAgentId(),
            JSON.writeValueAsString(task), projectId, task.id());
        appendEvent(connection, projectId, type, task);
    }

    private static boolean allowsTask(Graph graph, String source, String target) {
        return source.equals(target) || GraphPermissions.allows(graph, source, target, "task");
    }

    private static void requireTaskLink(Graph graph, String source, String target) {
        if (!allowsTask(graph, source, target)) {
            throw KernelProblem.conflict("task_link_revoked", "Current graph does not allow this addressed task");
        }
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    record NewTask(String commandId, String authorSessionId, String title, String expectedResult, String targetAgentId,
                   List<String> dependencies) {}

    record Task(String id, String runId, String authorAgentId, String authorSessionId, String title,
                String expectedResult, String targetAgentId, List<String> dependencies, String status,
                String assigneeAgentId, String sessionId, String transferToAgentId, String result) {
        Task withAssignment(String status, String agent, String session, String transfer, String result) {
            return new Task(id, runId, authorAgentId, authorSessionId, title, expectedResult, targetAgentId,
                dependencies, status, agent, session, transfer, result);
        }
    }

    record BoardSnapshot(List<Task> tasks, String cursor) {}
    record WorkOffer(String kind, String sessionId, String taskId) {}
    record WorkSession(String sessionId, String status, String leaseId) {}
    private record ScopedRequest(String id, Object request) {}
    private record TransferInput(String sessionId, String agentId) {}
    private record CompletionInput(String sessionId, String result) {}
    private record TurnFinish(String sessionId, String leaseId, String next) {}
}
