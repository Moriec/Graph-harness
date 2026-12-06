package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.one;
import static dev.graphharness.kernel.KernelRouting.hasTable;
import static dev.graphharness.kernel.KernelStore.appendEvent;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;

final class PersonalConversations {
    private static final JsonMapper JSON = new JsonMapper();

    private PersonalConversations() {}

    record Delete(String commandId, List<String> forgetMemoryIds) {}
    record Deleted(String deletedSessionId, String personalSessionId) {}
    private record Request(String sessionId, Delete input) {}

    static Deleted delete(KernelStore store, String projectId, String sessionId, Delete input) {
        if (input == null || input.forgetMemoryIds() == null) throw KernelProblem.invalid("Select memories to forget");
        return store.command(projectId, input.commandId(), "delete_personal_session", new Request(sessionId, input),
            Deleted.class, (c, project) -> {
                if (!KernelStore.session(c, projectId, sessionId).isPersonalConversation(project)) {
                    throw KernelProblem.missing("Personal conversation");
                }
                if (BoardSessions.hasActiveLease(c, projectId, sessionId) || TurnJournal.hasActiveTurn(c, projectId, sessionId)) {
                    throw KernelProblem.conflict("session_busy", "Дождитесь завершения ответа агента.");
                }

                OwnerChannel.forgetConversation(c, projectId, sessionId);
                for (String id : new HashSet<>(input.forgetMemoryIds())) {
                    try (var remove = c.prepareStatement("""
                        DELETE FROM memory_findings WHERE project_id=? AND source_session_id=? AND id=? AND scope_run_id IS NULL
                        """)) {
                        remove.setString(1, projectId);
                        remove.setString(2, sessionId);
                        remove.setString(3, id);
                        if (remove.executeUpdate() != 1) throw KernelProblem.missing("Saved memory in this conversation");
                    }
                }
                execute(c, """
                    UPDATE memory_findings SET source_session_id=NULL, source_message_id=NULL
                    WHERE project_id=? AND source_session_id=?
                    """, projectId, sessionId);
                String next = replaceDefault(c, project, sessionId);
                // Discard cached replies to old requests while reserving their idempotency keys.
                execute(c, """
                    UPDATE commands SET result='null' WHERE project_id=? AND (
                        (operation='append_message' AND json_extract(result,'$.id') IN (
                            SELECT json_extract(content,'$.id') FROM messages WHERE project_id=? AND session_id=?))
                        OR (operation IN ('propose_memory','propose_forget_memory') AND json_extract(result,'$.sessionId')=?)
                        OR (operation='open_personal_session' AND json_extract(result,'$.id')=?)
                        OR (operation='propose_calendar_event' AND id IN (
                            SELECT id FROM owner_calendar_drafts WHERE project_id=? AND session_id=?)))
                    """, projectId, projectId, sessionId, sessionId, sessionId, projectId, sessionId);
                // Keep existing stream cursors usable without replaying the deleted conversation.
                execute(c, "UPDATE events SET type='session.history_removed', content='{}' WHERE project_id=? "
                    + "AND (json_extract(content,'$.sessionId')=? "
                    + "OR (type='session.opened' AND json_extract(content,'$.id')=?))", projectId, sessionId, sessionId);
                ProviderTurnJournal.forgetConversation(c, projectId, sessionId);
                for (String table : List.of("session_turns", "board_sessions", "command_reviews", "messages",
                        "owner_calendar_drafts", "memory_proposals")) {
                    if (hasTable(c, table)) execute(c, "DELETE FROM " + table + " WHERE project_id=? AND session_id=?",
                        projectId, sessionId);
                }
                execute(c, "DELETE FROM sessions WHERE project_id=? AND id=?", projectId, sessionId);
                var result = new Deleted(sessionId, next);
                appendEvent(c, projectId, "session.deleted", result);
                return result;
            });
    }

    private static String replaceDefault(Connection c, KernelModels.Project project, String sessionId) throws SQLException {
        if (!sessionId.equals(project.personalSessionId())) return project.personalSessionId();
        String next = one(c, "SELECT id FROM sessions WHERE project_id=? AND run_id IS NULL AND id<>? ORDER BY rowid LIMIT 1",
            r -> r.getString(1), project.id(), sessionId);
        if (next == null) {
            var replacement = new KernelModels.Session(UUID.randomUUID().toString(), null, KernelStore.graph(c, project.id()).entryAgentId());
            KernelStore.insertSession(c, project.id(), replacement);
            appendEvent(c, project.id(), "session.opened", replacement);
            next = replacement.id();
        }
        execute(c, "UPDATE projects SET content=? WHERE id=?", JSON.writeValueAsString(
            new KernelModels.Project(project.id(), project.kind(), project.directory(), next)), project.id());
        if (hasTable(c, "project_transfers")) {
            execute(c, "UPDATE project_transfers SET source_session_id=? WHERE source_project_id=? AND source_session_id=?",
                next, project.id(), sessionId);
        }
        return next;
    }
}
