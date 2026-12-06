package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.hasColumn;
import static dev.graphharness.kernel.KernelDatabase.list;
import static dev.graphharness.kernel.KernelDatabase.one;
import static dev.graphharness.kernel.KernelStore.appendEvent;
import static dev.graphharness.kernel.KernelStore.graph;
import static dev.graphharness.kernel.KernelStore.graphForRun;
import static dev.graphharness.kernel.KernelStore.session;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

final class BoardSessions {
    static final String READY = "ready";
    static final String RUNNING = "running";
    static final String WAITING = "waiting";
    static final String COMPLETED = "completed";
    static final String OUTCOME_UNKNOWN = "outcome_unknown";
    static final Set<String> TURN_RESULTS = Set.of(READY, WAITING, COMPLETED);
    static final String WORKER = UUID.randomUUID().toString();

    private BoardSessions() {}

    static void initialize(Connection connection) throws SQLException {
        execute(connection, """
            CREATE TABLE IF NOT EXISTS board_sessions (
                sequence INTEGER PRIMARY KEY,
                project_id TEXT NOT NULL,
                session_id TEXT NOT NULL,
                agent_id TEXT NOT NULL,
                status TEXT NOT NULL CHECK (status IN ('ready', 'running', 'waiting', 'completed', 'outcome_unknown')),
                worker TEXT,
                lease_id TEXT,
                turn_command_id TEXT,
                close_after_turn INTEGER NOT NULL DEFAULT 0 CHECK (close_after_turn IN (0, 1)),
                UNIQUE (project_id, session_id),
                FOREIGN KEY (project_id, session_id) REFERENCES sessions(project_id, id)
            )
            """);
        execute(connection, """
            CREATE TABLE IF NOT EXISTS stopped_runs (
                project_id TEXT NOT NULL, run_id TEXT NOT NULL,
                PRIMARY KEY (project_id, run_id)
            )
            """);
        if (!hasColumn(connection, "board_sessions", "turn_command_id")) {
            execute(connection, "ALTER TABLE board_sessions ADD COLUMN turn_command_id TEXT");
        }
        execute(connection, """
            CREATE INDEX IF NOT EXISTS queue_session ON board_sessions(project_id, agent_id, status, sequence)
            """);
        execute(connection, """
            CREATE UNIQUE INDEX IF NOT EXISTS one_agent_model_slot ON board_sessions(project_id, agent_id)
            WHERE status = 'running'
            """);
        execute(connection, """
            INSERT OR IGNORE INTO board_sessions (project_id, session_id, agent_id, status)
            SELECT project_id, id, json_extract(content, '$.agentId'), 'ready' FROM sessions ORDER BY rowid
            """);
        execute(connection, """
            CREATE TRIGGER IF NOT EXISTS initialize_board_session AFTER INSERT ON sessions
            BEGIN
                INSERT INTO board_sessions (project_id, session_id, agent_id, status)
                VALUES (NEW.project_id, NEW.id, json_extract(NEW.content, '$.agentId'), 'ready');
            END
            """);
        ComparisonTiming.initialize(connection);
        // The background service owns the data directory. A reservation from its previous process expired.
        for (String[] stranded : list(connection, """
            SELECT project_id, session_id FROM board_sessions WHERE status = 'running' AND worker IS DISTINCT FROM ?
            """, row -> new String[] {row.getString(1), row.getString(2)}, WORKER)) {
            set(connection, stranded[0], stranded[1], OUTCOME_UNKNOWN);
        }
    }

    static boolean stopped(Connection connection, String projectId, String runId) throws SQLException {
        return runId != null && KernelRouting.hasTable(connection, "stopped_runs") && one(connection,
            "SELECT 1 FROM stopped_runs WHERE project_id = ? AND run_id = ?",
            row -> row.getInt(1), projectId, runId) != null;
    }

    static void requireRunning(Connection connection, String projectId, String runId) throws SQLException {
        if (stopped(connection, projectId, runId)) {
            throw KernelProblem.conflict("run_stopped", "Run was stopped by its owner");
        }
    }

    static void stop(Connection connection, String projectId, String runId) throws SQLException {
        stop(connection, projectId, runId, System.currentTimeMillis());
    }

    static void stop(Connection connection, String projectId, String runId, long now) throws SQLException {
        if (stopped(connection, projectId, runId)) return;
        ComparisonTiming.stop(connection, projectId, runId, now);
        execute(connection, "INSERT INTO stopped_runs (project_id, run_id) VALUES (?, ?)", projectId, runId);
        for (String id : list(connection, """
            SELECT s.id FROM sessions s JOIN board_sessions b ON b.project_id = s.project_id AND b.session_id = s.id
            WHERE s.project_id = ? AND json_extract(s.content, '$.runId') = ? AND b.status = 'ready'
            """, row -> row.getString(1), projectId, runId)) {
            set(connection, projectId, id, WAITING);
        }
        appendEvent(connection, projectId, "run.stopped", java.util.Map.of("runId", runId));
    }

    static boolean hasActiveLease(Connection c, String projectId, String sessionId) throws SQLException {
        return KernelRouting.hasTable(c, "board_sessions") && one(c, """
            SELECT 1 FROM board_sessions WHERE project_id=? AND session_id=? AND status='running' AND worker=?
            """, r -> true, projectId, sessionId, WORKER) != null;
    }

    static boolean modelBusy(Connection connection, String projectId, String agentId) throws SQLException {
        return one(connection, """
            SELECT 1 FROM board_sessions WHERE project_id = ? AND agent_id = ? AND status = 'running'
            """, row -> row.getInt(1), projectId, agentId) != null;
    }

    static String nextReady(Connection connection, String projectId, String agentId, String comparisonRunId)
        throws SQLException {
        if (ComparisonStore.hasPins(connection)) {
            return one(connection, """
                SELECT pending.session_id FROM board_sessions pending
                JOIN sessions s ON s.project_id = pending.project_id AND s.id = pending.session_id
                LEFT JOIN comparison_run_graphs pinned ON pinned.project_id = s.project_id AND pinned.run_id = s.run_id
                WHERE pending.project_id = ? AND pending.agent_id = ? AND pending.status = 'ready'
                    AND pinned.run_id IS NOT DISTINCT FROM ?
                    AND NOT EXISTS (SELECT 1 FROM stopped_runs x WHERE x.project_id = s.project_id AND x.run_id = s.run_id)
                ORDER BY pending.sequence LIMIT 1
                """, row -> row.getString(1), projectId, agentId, comparisonRunId);
        }
        return one(connection, """
            SELECT b.session_id FROM board_sessions b JOIN sessions s ON s.project_id = b.project_id AND s.id = b.session_id
            WHERE b.project_id = ? AND b.agent_id = ? AND b.status = 'ready'
            AND NOT EXISTS (SELECT 1 FROM stopped_runs x WHERE x.project_id = s.project_id AND x.run_id = json_extract(s.content, '$.runId'))
            ORDER BY sequence LIMIT 1
            """, row -> row.getString(1), projectId, agentId);
    }

    static State state(Connection connection, String projectId, String sessionId) throws SQLException {
        var current = one(connection, """
            SELECT status, lease_id, close_after_turn, turn_command_id FROM board_sessions WHERE project_id = ? AND session_id = ?
            """, row -> new State(row.getString(1), row.getString(2), row.getBoolean(3), row.getString(4)), projectId, sessionId);
        if (current == null) {
            throw KernelProblem.missing("Session");
        }
        return current;
    }

    static KernelBoard.WorkSession set(Connection connection, String projectId, String sessionId, String status)
        throws SQLException {
        if (READY.equals(status) && stopped(connection, projectId, session(connection, projectId, sessionId).runId())) {
            status = WAITING;
        }
        return set(connection, projectId, sessionId, status, System.currentTimeMillis());
    }

    static KernelBoard.WorkSession set(Connection connection, String projectId, String sessionId, String status, long now)
        throws SQLException {
        ComparisonTiming.transition(connection, projectId, sessionId, status, now);
        String lease = RUNNING.equals(status) ? UUID.randomUUID().toString() : null;
        if (READY.equals(status)) {
            execute(connection, """
                UPDATE board_sessions SET sequence = (SELECT COALESCE(MAX(sequence), 0) + 1 FROM board_sessions)
                WHERE project_id = ? AND session_id = ?
                """, projectId, sessionId);
        }
        execute(connection, """
            UPDATE board_sessions SET status = ?, worker = ?, lease_id = ?, turn_command_id = NULL,
                close_after_turn = CASE WHEN ? = 'outcome_unknown' THEN close_after_turn ELSE 0 END
            WHERE project_id = ? AND session_id = ?
            """, status, RUNNING.equals(status) ? WORKER : null, lease, status, projectId, sessionId);
        var saved = new KernelBoard.WorkSession(sessionId, status, lease);
        appendEvent(connection, projectId, "session.state_changed", new KernelBoard.WorkSession(sessionId, status, null));
        return saved;
    }

    private enum Selection { QUEUED, DIRECTED, PROJECT_CHAT }

    static KernelBoard.WorkSession begin(Connection connection, String projectId, String sessionId)
        throws SQLException {
        return begin(connection, projectId, session(connection, projectId, sessionId), Selection.QUEUED);
    }

    private static KernelBoard.WorkSession begin(Connection connection, String projectId, KernelModels.Session session,
                                                 Selection selection) throws SQLException {
        boolean followUp = requireAvailable(connection, projectId, session, selection);
        var turn = set(connection, projectId, session.id(), RUNNING);
        if (followUp) close(connection, projectId, session.id());
        return turn;
    }

    static void requireReady(Connection connection, String projectId, KernelModels.Session session) throws SQLException {
        requireAvailable(connection, projectId, session, Selection.QUEUED);
    }

    private static boolean requireAvailable(Connection connection, String projectId, KernelModels.Session session,
                                            Selection selection) throws SQLException {
        var sessionId = session.id();
        var current = state(connection, projectId, sessionId);
        if (OUTCOME_UNKNOWN.equals(current.status())) {
            throw KernelProblem.conflict("turn_outcome_unknown", "Previous turn outcome must be reconciled before resuming");
        }
        var pinned = ComparisonStore.pinnedGraph(connection, projectId, session.runId());
        GraphPermissions.agent(pinned == null ? graph(connection, projectId) : pinned, session.agentId());
        if (modelBusy(connection, projectId, session.agentId())) {
            throw KernelProblem.conflict("agent_model_busy", "Agent model slot is occupied");
        }
        String comparisonRunId = pinned == null ? null : session.runId();
        boolean projectChat = selection == Selection.PROJECT_CHAT && pinned == null && session.runId() != null
            && "repository".equals(KernelStore.project(connection, projectId).kind());
        if (projectChat && COMPLETED.equals(current.status())
                && RunDelegation.finishedParticipant(connection, projectId, session.runId(), sessionId)) return true;
        if (!READY.equals(current.status()) || (selection != Selection.DIRECTED && !projectChat
            && !sessionId.equals(nextReady(connection, projectId, session.agentId(), comparisonRunId)))) {
            throw KernelProblem.conflict("session_not_ready", "Session is not next in the ready queue");
        }
        return false;
    }

    static State attachTurn(Connection connection, String projectId, String sessionId, SessionTurns.Input input,
                            boolean delegated) throws SQLException {
        var session = session(connection, projectId, sessionId);
        requireRunning(connection, projectId, session.runId());
        String activeLease = input.leaseId();
        if (activeLease == null) {
            boolean interactivePersonal = session.runId() == null
                && session.isPersonalConversation(KernelStore.project(connection, projectId));
            Selection selection = Selection.QUEUED;
            if (interactivePersonal || delegated) selection = Selection.DIRECTED;
            else if (input.ownerDirected()) selection = Selection.PROJECT_CHAT;
            activeLease = begin(connection, projectId, session, selection).leaseId();
        }
        var current = active(connection, projectId, sessionId, activeLease, null);
        GraphPermissions.agent(graphForRun(connection, projectId, session.runId()), session.agentId());
        execute(connection, "UPDATE board_sessions SET turn_command_id = ? WHERE project_id = ? AND session_id = ?",
            input.commandId(), projectId, sessionId);
        return current;
    }

    static KernelBoard.WorkSession finish(Connection connection, String projectId, String sessionId,
                                          String lease, String command, String next) throws SQLException {
        var current = active(connection, projectId, sessionId, lease, command);
        if (OUTCOME_UNKNOWN.equals(next)) {
            return set(connection, projectId, sessionId, OUTCOME_UNKNOWN);
        }
        String prepared = GraphQuestions.consumeDeferred(connection, projectId, sessionId);
        String resolved = prepared == null ? next : prepared;
        boolean terminal = current.closeAfterTurn() || COMPLETED.equals(next);
        return set(connection, projectId, sessionId, terminal ? COMPLETED : resolved);
    }

    static State active(Connection connection, String projectId, String sessionId, String lease, String command)
        throws SQLException {
        var current = state(connection, projectId, sessionId);
        if (!RUNNING.equals(current.status()) || lease == null || !lease.equals(current.leaseId())) {
            throw KernelProblem.conflict("stale_turn_lease", "Turn lease is no longer active");
        }
        if (!Objects.equals(current.turnCommandId(), command)) {
            throw KernelProblem.conflict("turn_lease_owned", "The active lease belongs to another turn");
        }
        return current;
    }

    static void close(Connection connection, String projectId, String sessionId) throws SQLException {
        var current = state(connection, projectId, sessionId);
        if (RUNNING.equals(current.status()) || OUTCOME_UNKNOWN.equals(current.status())) {
            execute(connection, """
                UPDATE board_sessions SET close_after_turn = 1 WHERE project_id = ? AND session_id = ?
                """, projectId, sessionId);
        } else if (!COMPLETED.equals(current.status())) {
            set(connection, projectId, sessionId, COMPLETED);
        }
    }

    record State(String status, String leaseId, boolean closeAfterTurn, String turnCommandId) {}
}
