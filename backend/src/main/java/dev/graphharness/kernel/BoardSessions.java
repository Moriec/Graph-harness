package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.list;
import static dev.graphharness.kernel.KernelDatabase.one;
import static dev.graphharness.kernel.KernelStore.appendEvent;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Set;
import java.util.UUID;

final class BoardSessions {
    static final String READY = "ready";
    static final String RUNNING = "running";
    static final String WAITING = "waiting";
    static final String COMPLETED = "completed";
    static final String OUTCOME_UNKNOWN = "outcome_unknown";
    static final Set<String> TURN_RESULTS = Set.of(READY, WAITING, COMPLETED);
    private static final String WORKER = UUID.randomUUID().toString();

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
                close_after_turn INTEGER NOT NULL DEFAULT 0 CHECK (close_after_turn IN (0, 1)),
                UNIQUE (project_id, session_id),
                FOREIGN KEY (project_id, session_id) REFERENCES sessions(project_id, id)
            )
            """);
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
        // The background service owns the data directory. A reservation from its previous process expired.
        for (String[] stranded : list(connection, """
            SELECT project_id, session_id FROM board_sessions WHERE status = 'running' AND worker IS DISTINCT FROM ?
            """, row -> new String[] {row.getString(1), row.getString(2)}, WORKER)) {
            set(connection, stranded[0], stranded[1], OUTCOME_UNKNOWN);
        }
    }

    static boolean modelBusy(Connection connection, String projectId, String agentId) throws SQLException {
        return one(connection, """
            SELECT 1 FROM board_sessions WHERE project_id = ? AND agent_id = ? AND status = 'running'
            """, row -> row.getInt(1), projectId, agentId) != null;
    }

    static String nextReady(Connection connection, String projectId, String agentId) throws SQLException {
        return one(connection, """
            SELECT session_id FROM board_sessions WHERE project_id = ? AND agent_id = ? AND status = 'ready'
            ORDER BY sequence LIMIT 1
            """, row -> row.getString(1), projectId, agentId);
    }

    static State state(Connection connection, String projectId, String sessionId) throws SQLException {
        var current = one(connection, """
            SELECT status, lease_id, close_after_turn FROM board_sessions WHERE project_id = ? AND session_id = ?
            """, row -> new State(row.getString(1), row.getString(2), row.getBoolean(3)), projectId, sessionId);
        if (current == null) {
            throw KernelProblem.missing("Session");
        }
        return current;
    }

    static KernelBoard.WorkSession set(Connection connection, String projectId, String sessionId, String status)
        throws SQLException {
        String lease = RUNNING.equals(status) ? UUID.randomUUID().toString() : null;
        if (READY.equals(status)) {
            execute(connection, """
                UPDATE board_sessions SET sequence = (SELECT COALESCE(MAX(sequence), 0) + 1 FROM board_sessions)
                WHERE project_id = ? AND session_id = ?
                """, projectId, sessionId);
        }
        execute(connection, """
            UPDATE board_sessions SET status = ?, worker = ?, lease_id = ?,
                close_after_turn = CASE WHEN ? = 'outcome_unknown' THEN close_after_turn ELSE 0 END
            WHERE project_id = ? AND session_id = ?
            """, status, RUNNING.equals(status) ? WORKER : null, lease, status, projectId, sessionId);
        var saved = new KernelBoard.WorkSession(sessionId, status, lease);
        appendEvent(connection, projectId, "session.state_changed", new KernelBoard.WorkSession(sessionId, status, null));
        return saved;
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

    record State(String status, String leaseId, boolean closeAfterTurn) {}
}
