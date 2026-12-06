package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.hasColumn;
import static dev.graphharness.kernel.KernelDatabase.list;
import static dev.graphharness.kernel.KernelDatabase.one;
import static dev.graphharness.kernel.KernelStore.appendEvent;
import static dev.graphharness.kernel.KernelStore.insertMessage;
import static dev.graphharness.kernel.KernelStore.session;

import dev.graphharness.turn.TurnLoop;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Records a gateway attempt without owning a second model slot. */
final class TurnJournal {
    private static final JsonMapper JSON = new JsonMapper();
    static final String WORKER = UUID.randomUUID().toString();
    private final KernelStore store;
    private volatile boolean initialized;

    TurnJournal(KernelStore store) {
        this.store = store;
    }

    private synchronized void initialize() {
        if (initialized) {
            return;
        }
        store.database().write(connection -> {
            BoardSessions.initialize(connection);
            execute(connection, """
                CREATE TABLE IF NOT EXISTS session_turns (
                    project_id TEXT NOT NULL, session_id TEXT NOT NULL, agent_id TEXT NOT NULL, command_id TEXT NOT NULL,
                    prompt TEXT NOT NULL, worker TEXT NOT NULL, state TEXT NOT NULL, response TEXT,
                    message_id TEXT, native_messages TEXT, board_lease TEXT, private_calendar_context INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY(project_id, command_id),
                    FOREIGN KEY(project_id, session_id) REFERENCES sessions(project_id, id)
                )
                """);
            if (!hasColumn(connection, "session_turns", "agent_id")) {
                execute(connection, "ALTER TABLE session_turns ADD COLUMN agent_id TEXT");
                execute(connection, """
                    UPDATE session_turns SET agent_id = (
                        SELECT json_extract(s.content, '$.agentId') FROM sessions s
                        WHERE s.project_id = session_turns.project_id AND s.id = session_turns.session_id
                    )
                    """);
            }
            boolean legacy = !hasColumn(connection, "session_turns", "board_lease");
            if (legacy) {
                execute(connection, "ALTER TABLE session_turns ADD COLUMN board_lease TEXT");
            }
            if (!hasColumn(connection, "session_turns", "private_calendar_context")) {
                execute(connection, "ALTER TABLE session_turns ADD COLUMN private_calendar_context INTEGER NOT NULL DEFAULT 0");
            }
            // The board's partial unique index is the only slot constraint.
            execute(connection, "DROP INDEX IF EXISTS one_active_agent_turn");
            execute(connection, "DROP INDEX IF EXISTS one_active_turn");
            execute(connection, "CREATE INDEX IF NOT EXISTS turn_message ON session_turns(project_id, session_id, message_id)");
            recover(connection, legacy);
            return null;
        });
        initialized = true;
    }

    static boolean hasActiveTelegramTurn(Connection c) throws SQLException {
        return KernelRouting.hasTable(c, "session_turns") && KernelDatabase.one(c,
            "SELECT 1 FROM session_turns WHERE state='running' AND worker=? AND command_id LIKE 'telegram:%' LIMIT 1",
            row -> true, WORKER) != null;
    }

    private static void recover(Connection connection, boolean legacy) throws SQLException {
        var stranded = list(connection, """
            SELECT project_id, session_id, command_id, board_lease FROM session_turns
            WHERE state = 'running' AND worker IS DISTINCT FROM ?
            """, row -> new Stranded(row.getString(1), row.getString(2), row.getString(3), row.getString(4)), WORKER);
        for (var turn : stranded) {
            var slot = BoardSessions.state(connection, turn.projectId(), turn.sessionId());
            if (turn.leaseId() != null && turn.leaseId().equals(slot.leaseId())
                && turn.commandId().equals(slot.turnCommandId())) {
                BoardSessions.set(connection, turn.projectId(), turn.sessionId(), BoardSessions.OUTCOME_UNKNOWN);
            }
        }
        execute(connection, """
            UPDATE session_turns SET state = 'outcome_unknown' WHERE state = 'running' AND worker IS DISTINCT FROM ?
            """, WORKER);
        if (legacy) {
            // Previous releases could record an unknown turn while leaving its separate board row ready.
            var latestUnknown = list(connection, """
                SELECT t.project_id, t.session_id FROM session_turns t
                WHERE t.state = 'outcome_unknown' AND NOT EXISTS (
                    SELECT 1 FROM session_turns newer WHERE newer.project_id = t.project_id
                    AND newer.session_id = t.session_id AND newer.rowid > t.rowid
                )
                """, row -> new SessionKey(row.getString(1), row.getString(2)));
            for (var key : latestUnknown) {
                var slot = BoardSessions.state(connection, key.projectId(), key.sessionId());
                if (BoardSessions.READY.equals(slot.status())) {
                    BoardSessions.set(connection, key.projectId(), key.sessionId(), BoardSessions.OUTCOME_UNKNOWN);
                }
            }
        }
    }

    record History(List<TurnLoop.Message> all, List<TurnLoop.Message> withoutCalendar, boolean hasPrivateCalendar) {}
    record Reservation(SessionTurns.Outcome prior, History history, String leaseId, String taskId, String userMessageId, boolean discussionOnly) {}

    Reservation begin(String project, String sessionId, SessionTurns.Input input) {
        return begin(project, sessionId, input, false, null);
    }

    Reservation begin(String project, String sessionId, SessionTurns.Input input, boolean delegated,
                      KernelDatabase.Operation<String> resolveSession) {
        initialize();
        return store.database().write(connection -> {
            // Authorize retries and fresh turns against the same snapshot that owns the model slot.
            if (resolveSession != null && !sessionId.equals(resolveSession.run(connection))) {
                throw KernelProblem.conflict("task_unavailable", "Task assignment changed");
            }
            var session = session(connection, project, sessionId);
            var prior = one(connection, """
                SELECT session_id, prompt, state, response FROM session_turns WHERE project_id = ? AND command_id = ?
                """, row -> {
                    if (!sessionId.equals(row.getString(1)) || !input.text().equals(row.getString(2))) {
                        throw KernelProblem.conflict("command_conflict", "Command ID was already used");
                    }
                    String response = row.getString(4);
                    return response == null ? new SessionTurns.Outcome(row.getString(3), null, List.of())
                        : JSON.readValue(response, SessionTurns.Outcome.class);
                }, project, input.commandId());
            if (prior != null) {
                return new Reservation(prior, null, null, null, null, false);
            }

            if (delegated) {
                RunDelegation.requireTeamTurn(connection, project, session.runId(), sessionId);
            } else {
                RunDelegation.requireInteractiveSession(connection, project, sessionId, session.runId());
            }
            var slot = BoardSessions.attachTurn(connection, project, sessionId, input, delegated);
            String lease = slot.leaseId();
            execute(connection, """
                INSERT INTO session_turns (project_id, session_id, agent_id, command_id, prompt, worker, state, board_lease)
                VALUES (?, ?, ?, ?, ?, ?, 'running', ?)
                """, project, sessionId, session.agentId(), input.commandId(), input.text(), WORKER, lease);
            var userMessage = insertMessage(connection, project, sessionId, "user", input.text());
            String task = KernelRouting.hasTable(connection, "board_tasks")
                ? one(connection, """
                    SELECT id FROM board_tasks WHERE project_id = ? AND session_id = ? AND status = 'accepted'
                    LIMIT 1
                    """, row -> row.getString(1), project, sessionId) : null;
            return new Reservation(null, history(connection, project, sessionId), lease, task, userMessage.id(),
                input.ownerDirected() && input.leaseId() == null && slot.closeAfterTurn());
        });
    }

    void finish(String project, String sessionId, String command, String lease, SessionTurns.Outcome outcome,
                List<TurnLoop.Message> delta, boolean privateCalendar, TurnObservationStore.Correlation trace, long latencyMs) {
        store.database().write(connection -> {
            String next = BoardSessions.OUTCOME_UNKNOWN.equals(outcome.state()) ? BoardSessions.OUTCOME_UNKNOWN
                : BoardSessions.READY;
            BoardSessions.finish(connection, project, sessionId, lease, command, next);
            try (var claim = connection.prepareStatement("""
                UPDATE session_turns SET state = ?
                WHERE project_id = ? AND session_id = ? AND command_id = ?
                    AND worker = ? AND state = 'running' AND board_lease = ?
                """)) {
                claim.setString(1, outcome.state());
                claim.setString(2, project);
                claim.setString(3, sessionId);
                claim.setString(4, command);
                claim.setString(5, WORKER);
                claim.setString(6, lease);
                if (claim.executeUpdate() != 1) {
                    throw KernelProblem.conflict("turn_lease_lost", "Worker lost turn");
                }
            }
            String text = outcome.text() == null ? outcome.state() : outcome.text();
            var message = insertMessage(connection, project, sessionId, "assistant", text);
            execute(connection, """
                UPDATE session_turns SET response = ?, message_id = ?, native_messages = ?, private_calendar_context = ?
                WHERE project_id = ? AND session_id = ? AND command_id = ?
                """, JSON.writeValueAsString(outcome), message.id(), JSON.writeValueAsString(delta),
                privateCalendar ? 1 : 0, project, sessionId, command);
            TurnObservationStore.finish(connection, trace, outcome.state(), latencyMs);
            appendEvent(connection, project, "session.turn_finished", JSON.createObjectNode().put("sessionId", sessionId)
                .put("commandId", command).set("outcome", JSON.valueToTree(outcome)));
            return null;
        });
    }

    KernelModels.Graph graphUnderLease(String project, String sessionId, String command, String lease) {
        return store.database().read(connection -> {
            BoardSessions.active(connection, project, sessionId, lease, command);
            var active = one(connection, """
                SELECT 1 FROM session_turns
                WHERE project_id = ? AND session_id = ? AND command_id = ? AND worker = ?
                    AND state = 'running' AND board_lease = ?
                """, row -> row.getInt(1), project, sessionId, command, WORKER, lease);
            if (active == null) {
                throw KernelProblem.conflict("turn_lease_lost", "Worker lost turn");
            }
            return KernelStore.graphForRun(connection, project, session(connection, project, sessionId).runId());
        });
    }

    static boolean hasActiveTurn(Connection c, String projectId, String sessionId) throws SQLException {
        return KernelRouting.hasTable(c, "session_turns") && one(c, """
            SELECT 1 FROM session_turns WHERE project_id=? AND session_id=? AND state='running' AND worker=?
            """, r -> true, projectId, sessionId, WORKER) != null;
    }

    static List<SessionTurns.Outcome> outcomes(Connection connection, String projectId, String runId) throws SQLException {
        boolean initialized = one(connection, "SELECT 1 FROM sqlite_schema WHERE name = 'session_turns' AND type = 'table'",
            row -> row.getInt(1)) != null;
        return initialized ? list(connection, """
            SELECT t.response FROM session_turns t JOIN sessions s
                ON s.project_id = t.project_id AND s.id = t.session_id
            WHERE s.project_id = ? AND s.run_id = ? AND t.response IS NOT NULL ORDER BY t.rowid
            """, row -> JSON.readValue(row.getString(1), SessionTurns.Outcome.class), projectId, runId) : List.of();
    }

    List<TurnLoop.Message> history(String project, String sessionId) {
        initialize();
        return store.database().read(connection -> history(connection, project, sessionId).all());
    }

    private static History history(Connection connection, String project, String sessionId) throws SQLException {
        session(connection, project, sessionId);
        var all = new ArrayList<TurnLoop.Message>();
        var withoutCalendar = new ArrayList<TurnLoop.Message>();
        boolean hasPrivateCalendar = false;
        for (var batch : list(connection, """
            SELECT m.content, t.native_messages, t.private_calendar_context FROM messages m LEFT JOIN session_turns t
            ON t.project_id = m.project_id AND t.session_id = m.session_id AND t.message_id = json_extract(m.content, '$.id')
            WHERE m.project_id = ? AND m.session_id = ? AND json_extract(m.content, '$.role') <> 'delegation_report'
            ORDER BY m.sequence
            """, row -> {
                boolean includedCalendar = row.getBoolean(3);
                if (row.getString(2) != null) {
                    var nativeMessages = JSON.readValue(row.getString(2), new TypeReference<List<TurnLoop.Message>>() {});
                    if (!nativeMessages.isEmpty()) return new Batch(nativeMessages, includedCalendar);
                }
                var message = JSON.readValue(row.getString(1), KernelModels.Message.class);
                return new Batch(List.of("user".equals(message.role()) ? TurnLoop.Message.user(message.text())
                    : TurnLoop.Message.assistant(message.text(), List.of(), null)), includedCalendar);
            }, project, sessionId)) {
            all.addAll(batch.messages());
            if (batch.privateCalendar()) {
                hasPrivateCalendar = true;
            } else {
                withoutCalendar.addAll(batch.messages());
            }
        }
        return new History(List.copyOf(all), List.copyOf(withoutCalendar), hasPrivateCalendar);
    }

    private record Batch(List<TurnLoop.Message> messages, boolean privateCalendar) {}

    private record Stranded(String projectId, String sessionId, String commandId, String leaseId) {}
    private record SessionKey(String projectId, String sessionId) {}
}
