package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.*;
import static dev.graphharness.kernel.KernelStore.*;
import dev.graphharness.turn.TurnLoop;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Reserves the command before contacting the gateway. A lost worker never redispatches it. */
final class TurnJournal {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String WORKER = UUID.randomUUID().toString();
    private final KernelStore store;
    private volatile boolean initialized;

    TurnJournal(KernelStore store) { this.store = store; }

    private synchronized void initialize() {
        if (initialized) return;
        store.database().write(c -> {
            execute(c,"""
                CREATE TABLE IF NOT EXISTS session_turns(
                  project_id TEXT NOT NULL, session_id TEXT NOT NULL, agent_id TEXT NOT NULL, command_id TEXT NOT NULL, prompt TEXT NOT NULL,
                  worker TEXT NOT NULL, state TEXT NOT NULL, response TEXT, message_id TEXT, native_messages TEXT,
                  PRIMARY KEY(project_id, command_id),
                  FOREIGN KEY(project_id,session_id) REFERENCES sessions(project_id,id))
                """);
            execute(c,"""
                CREATE UNIQUE INDEX IF NOT EXISTS one_active_agent_turn ON session_turns(project_id,agent_id)
                WHERE state='running'
                """);
            execute(c,"CREATE INDEX IF NOT EXISTS turn_message ON session_turns(project_id,session_id,message_id)");
            // GH-33 owns a single process lock for the data directory.
            execute(c,"UPDATE session_turns SET state='outcome_unknown' WHERE state='running' AND worker<>?", WORKER);
            return null;
        });
        initialized = true;
    }

    record Reservation(SessionTurns.Outcome prior,List<TurnLoop.Message> history) {}

    Reservation begin(String project, String sessionId, SessionTurns.Input input) {
        initialize();
        return store.database().write(c -> {
            var session = session(c,project,sessionId);
            var prior = one(c,"""
                SELECT session_id,prompt,state,response FROM session_turns WHERE project_id=? AND command_id=?
                """, row -> {
                    if (!sessionId.equals(row.getString(1)) || !input.text().equals(row.getString(2))) {
                        throw KernelProblem.conflict("command_conflict","Command ID was already used");
                    }
                    String response = row.getString(4);
                    return response == null ? new SessionTurns.Outcome(row.getString(3),null,List.of())
                            : JSON.readValue(response, SessionTurns.Outcome.class);
                },project,input.commandId());
            if (prior != null) return new Reservation(prior,List.of());
            if (one(c,"SELECT 1 FROM session_turns WHERE project_id=? AND agent_id=? AND state='running'",
                    row -> row.getInt(1),project,session.agentId()) != null) {
                throw KernelProblem.conflict("agent_busy","A turn is active for this agent");
            }
            execute(c,"INSERT INTO session_turns(project_id,session_id,agent_id,command_id,prompt,worker,state) VALUES(?,?,?,?,?,?,'running')",
                    project,sessionId,session.agentId(),input.commandId(),input.text(),WORKER);
            append(c,project,sessionId,"user",input.text());
            return new Reservation(null,history(c,project,sessionId));
        });
    }

    private static String append(Connection c,String project,String sessionId,String role,String text) throws SQLException {
        var message = new KernelModels.Message(UUID.randomUUID().toString(),role,text);
        execute(c,"INSERT INTO messages(project_id,session_id,content) VALUES(?,?,?)",
                project,sessionId,JSON.writeValueAsString(message));
        appendEvent(c,project,"session.message_appended",JSON.createObjectNode().put("sessionId",sessionId)
            .set("message",JSON.valueToTree(message)));
        return message.id();
    }

    void finish(String project,String sessionId,String command,SessionTurns.Outcome outcome,List<TurnLoop.Message> delta) {
        store.database().write(c -> {
            try (var claim = c.prepareStatement("""
                UPDATE session_turns SET state=? WHERE project_id=? AND session_id=? AND command_id=?
                AND worker=? AND state='running'
                """)) {
                claim.setString(1,outcome.state());
                claim.setString(2,project);
                claim.setString(3,sessionId);
                claim.setString(4,command);
                claim.setString(5,WORKER);
                if (claim.executeUpdate() != 1) throw KernelProblem.conflict("turn_lease_lost","Worker lost turn");
            }
            String id = append(c,project,sessionId,"assistant",outcome.text() == null ? outcome.state() : outcome.text());
            execute(c,"""
                UPDATE session_turns SET state=?,response=?,message_id=?,native_messages=?
                WHERE project_id=? AND session_id=? AND command_id=?
                """,outcome.state(),JSON.writeValueAsString(outcome),id,JSON.writeValueAsString(delta),
                project,sessionId,command);
            appendEvent(c,project,"session.turn_finished",JSON.createObjectNode().put("sessionId",sessionId)
                    .put("commandId",command).set("outcome",JSON.valueToTree(outcome)));
            return null;
        });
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

    List<TurnLoop.Message> history(String project,String sessionId) {
        initialize();
        return store.database().read(c -> history(c,project,sessionId));
    }

    private static List<TurnLoop.Message> history(Connection c,String project,String sessionId) throws SQLException {
            session(c,project,sessionId);
            var history = new ArrayList<TurnLoop.Message>();
            for (var batch : list(c,"""
                SELECT m.content,t.native_messages FROM messages m LEFT JOIN session_turns t
                ON t.project_id=m.project_id AND t.session_id=m.session_id AND t.message_id=json_extract(m.content,'$.id')
                WHERE m.project_id=? AND m.session_id=? ORDER BY m.sequence
                """, row -> {
                    if (row.getString(2) != null) return JSON.readValue(row.getString(2),
                        new TypeReference<List<TurnLoop.Message>>(){});
                    var message = JSON.readValue(row.getString(1),KernelModels.Message.class);
                    return List.of("user".equals(message.role()) ? TurnLoop.Message.user(message.text())
                            : TurnLoop.Message.assistant(message.text(),List.of(),null));
                },project,sessionId)) history.addAll(batch);
            return List.copyOf(history);
    }
}
