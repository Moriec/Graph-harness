package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.list;
import static dev.graphharness.kernel.KernelDatabase.one;
import static dev.graphharness.kernel.KernelRouting.hasTable;
import static dev.graphharness.kernel.KernelRouting.id;
import static dev.graphharness.kernel.KernelRouting.materials;
import static dev.graphharness.kernel.KernelRouting.prompt;
import static dev.graphharness.kernel.KernelStore.appendEvent;
import static dev.graphharness.kernel.KernelStore.insertMessage;
import static dev.graphharness.kernel.KernelStore.insertSession;
import static dev.graphharness.kernel.KernelStore.requireText;
import static dev.graphharness.kernel.KernelStore.session;

import dev.graphharness.kernel.KernelModels.Graph;
import dev.graphharness.kernel.KernelModels.Session;
import dev.graphharness.kernel.KernelRouting.Ask;
import dev.graphharness.kernel.KernelRouting.Question;
import dev.graphharness.kernel.KernelRouting.Reply;
import java.sql.Connection;
import java.sql.SQLException;
import tools.jackson.databind.json.JsonMapper;

final class GraphQuestions {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String OPEN = "waiting";
    private static final String BLOCKED = "blocked";
    private static final String ANSWERED = "answered";
    private static final String REVOKED = "question_link_revoked";

    private GraphQuestions() {}

    static void initialize(Connection connection) throws SQLException {
        execute(connection, """
            CREATE TABLE IF NOT EXISTS graph_questions (
                project_id TEXT NOT NULL, id TEXT NOT NULL, origin_session_id TEXT NOT NULL,
                answer_session_id TEXT NOT NULL, status TEXT NOT NULL, content TEXT NOT NULL,
                PRIMARY KEY (project_id, id),
                FOREIGN KEY (project_id, origin_session_id) REFERENCES sessions(project_id, id),
                FOREIGN KEY (project_id, answer_session_id) REFERENCES sessions(project_id, id)
            )
            """);
        execute(connection, """
            CREATE INDEX IF NOT EXISTS graph_open_questions ON graph_questions(project_id, status)
            """);
        execute(connection, """
            CREATE UNIQUE INDEX IF NOT EXISTS one_pending_origin_question
            ON graph_questions(project_id, origin_session_id) WHERE status IN ('waiting','blocked')
            """);
        execute(connection, """
            CREATE TABLE IF NOT EXISTS graph_deferred_session (
                project_id TEXT NOT NULL, session_id TEXT NOT NULL, next_state TEXT NOT NULL,
                PRIMARY KEY (project_id, session_id),
                FOREIGN KEY (project_id, session_id) REFERENCES sessions(project_id, id)
            )
            """);
    }

    static Question ask(Connection connection, String projectId, String originSessionId, Ask input)
        throws SQLException {
        requireText(input.text(), "Question text is required");
        var origin = session(connection, projectId, originSessionId);
        RunDelegation.requireInteractiveSession(connection, projectId, originSessionId, origin.runId());
        Graph currentGraph = KernelStore.graphForRun(connection, projectId, origin.runId());
        GraphPermissions.agent(currentGraph, origin.agentId());
        GraphPermissions.agent(currentGraph, input.targetAgentId());
        if (!GraphPermissions.allows(currentGraph, origin.agentId(), input.targetAgentId(), "question")) {
            throw KernelProblem.conflict(REVOKED, "Current graph does not allow this question");
        }
        if (one(connection, """
            SELECT 1 FROM graph_questions WHERE project_id = ? AND origin_session_id = ?
            AND status IN ('waiting', 'blocked')
            """, row -> row.getInt(1), projectId, originSessionId) != null) {
            throw KernelProblem.conflict("question_already_pending", "Session already has an unanswered question");
        }
        var state = BoardSessions.state(connection, projectId, originSessionId);
        if (state.closeAfterTurn() || (!BoardSessions.RUNNING.equals(state.status()) && !BoardSessions.READY.equals(state.status()))) {
            throw KernelProblem.conflict("question_session_unavailable", "Session is not ready to ask a question");
        }
        var context = materials(input.context());
        var recipient = new Session(id(), origin.runId(), input.targetAgentId());
        insertSession(connection, projectId, recipient);
        insertMessage(connection, projectId, recipient.id(), "user", prompt(input.text(), context));
        var question = new Question(id(), originSessionId, recipient.id(), origin.agentId(), input.targetAgentId(),
            input.text(), context, currentGraph.revision(), OPEN, null, null);
        execute(connection, """
            INSERT INTO graph_questions (project_id, id, origin_session_id, answer_session_id, status, content)
            VALUES (?, ?, ?, ?, ?, ?)
            """, projectId, question.id(), originSessionId, recipient.id(), question.status(), JSON.writeValueAsString(question));
        setOrDefer(connection, projectId, originSessionId, BoardSessions.WAITING);
        appendEvent(connection, projectId, "question.opened", question);
        return question;
    }

    static Question get(Connection connection, String projectId, String questionId) throws SQLException {
        KernelStore.project(connection, projectId);
        var question = one(connection, "SELECT content FROM graph_questions WHERE project_id = ? AND id = ?",
            row -> JSON.readValue(row.getString(1), Question.class), projectId, questionId);
        if (question == null) {
            throw KernelProblem.missing("Question");
        }
        return question;
    }

    static Question reply(Connection connection, String projectId, String questionId, Reply input)
        throws SQLException {
        requireText(input.text(), "Reply text is required");
        var question = get(connection, projectId, questionId);
        if (!question.answerSessionId().equals(input.sessionId())) {
            throw KernelProblem.missing("Question");
        }
        if (ANSWERED.equals(question.status())) {
            throw KernelProblem.conflict("question_answered", "Question already has an answer");
        }
        var origin = session(connection, projectId, question.originSessionId());
        if (BLOCKED.equals(question.status()) || !allowed(KernelStore.graphForRun(connection, projectId, origin.runId()), question)) {
            throw KernelProblem.conflict(REVOKED, "Question is blocked");
        }
        insertMessage(connection, projectId, question.originSessionId(), "user", input.text());
        var answered = question.transition(ANSWERED, null, input.text());
        save(connection, projectId, answered, "question.answered");
        BoardSessions.close(connection, projectId, question.answerSessionId());
        setOrDefer(connection, projectId, question.originSessionId(), BoardSessions.READY);
        return answered;
    }

    static void graphChanged(Connection connection, String projectId, Graph current) throws SQLException {
        if (!hasTable(connection, "graph_questions")) {
            return;
        }
        var pending = list(connection, """
            SELECT content FROM graph_questions WHERE project_id = ? AND status IN ('waiting','blocked')
            """, row -> JSON.readValue(row.getString(1), Question.class), projectId);
        for (var question : pending) {
            var origin = session(connection, projectId, question.originSessionId());
            var pinned = ComparisonStore.pinnedGraph(connection, projectId, origin.runId());
            boolean allowed = allowed(pinned == null ? current : pinned, question);
            if (OPEN.equals(question.status()) && !allowed) {
                save(connection, projectId, question.transition(BLOCKED, REVOKED, null), "question.blocked");
                setOrDefer(connection, projectId, question.answerSessionId(), BoardSessions.WAITING);
            } else if (BLOCKED.equals(question.status()) && allowed) {
                save(connection, projectId, question.transition(OPEN, null, null), "question.unblocked");
                setOrDefer(connection, projectId, question.answerSessionId(), BoardSessions.READY);
            }
        }
    }

    static String consumeDeferred(Connection connection, String projectId, String sessionId) throws SQLException {
        if (!hasTable(connection, "graph_deferred_session")) {
            return null;
        }
        var next = one(connection, """
            SELECT next_state FROM graph_deferred_session WHERE project_id = ? AND session_id = ?
            """, row -> row.getString(1), projectId, sessionId);
        if (next != null) {
            execute(connection, "DELETE FROM graph_deferred_session WHERE project_id = ? AND session_id = ?",
                projectId, sessionId);
        }
        return next;
    }

    private static void setOrDefer(Connection connection, String projectId, String sessionId, String next)
        throws SQLException {
        String current = BoardSessions.state(connection, projectId, sessionId).status();
        if (BoardSessions.RUNNING.equals(current)) {
            execute(connection, """
                INSERT INTO graph_deferred_session (project_id, session_id, next_state) VALUES (?, ?, ?)
                ON CONFLICT (project_id, session_id) DO UPDATE SET next_state = excluded.next_state
                """, projectId, sessionId, next);
        } else if (!next.equals(current) && (BoardSessions.READY.equals(current) || BoardSessions.WAITING.equals(current))) {
            BoardSessions.set(connection, projectId, sessionId, next);
        }
    }

    private static boolean allowed(Graph graph, Question question) {
        return GraphPermissions.allows(graph, question.originAgentId(), question.targetAgentId(), "question");
    }

    private static void save(Connection connection, String projectId, Question question, String event)
        throws SQLException {
        execute(connection, """
            UPDATE graph_questions SET status = ?, content = ? WHERE project_id = ? AND id = ?
            """, question.status(), JSON.writeValueAsString(question), projectId, question.id());
        appendEvent(connection, projectId, event, question);
    }
}
