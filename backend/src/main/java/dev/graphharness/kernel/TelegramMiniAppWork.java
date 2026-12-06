package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.list;
import static dev.graphharness.kernel.KernelDatabase.one;
import static dev.graphharness.kernel.KernelRouting.hasTable;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.springframework.http.HttpStatus;

final class TelegramMiniAppWork {
    private static final int LIMIT = 100;
    private static final int MESSAGE_CHARS = 12_000;
    private static final String TASK_SESSION = """
        FROM board_tasks t JOIN active_projects p ON p.id=t.project_id AND p.kind='repository'
        LEFT JOIN sessions s ON s.project_id=t.project_id AND s.run_id=t.run_id
          AND t.status IN ('accepted','completed') AND s.id=t.session_id
          AND json_extract(s.content,'$.agentId')=t.assignee_agent_id
          AND s.id=json_extract(t.content,'$.sessionId')
        """;

    record Task(String projectId, String projectName, String taskId, String title, String status, String agentName, boolean canOpen) {}
    record Decision(String projectId, String projectName, String title, String goal) {}
    record Overview(List<Decision> decisions, List<Task> tasks, boolean truncated) {}
    record Message(String role, String text) {}
    record Conversation(String projectName, String title, List<Message> messages, boolean truncated, boolean canWrite) {}
    private record Target(String projectName, String title, String session, boolean active) {}
    private record Excerpt(String role, String text, boolean truncated) {}

    private TelegramMiniAppWork() {}

    static Overview overview(Connection db) throws SQLException {
        var decisions = new ArrayList<Decision>();
        if (hasTable(db, "command_reviews")) {
            decisions.addAll(list(db, """
                SELECT p.id,p.directory,substr(json_extract(r.content,'$.goal'),1,280) FROM command_reviews q
                JOIN active_projects p ON p.id=q.project_id AND p.kind='repository'
                LEFT JOIN runs r ON r.project_id=q.project_id AND r.id=json_extract(q.content,'$.scope.runId')
                WHERE json_extract(q.content,'$.state')='owner' ORDER BY q.rowid DESC LIMIT ?
                """, row -> new Decision(row.getString(1), projectName(row.getString(2)),
                    "Разрешение на команду", row.getString(3)), LIMIT + 1));
        }
        if (decisions.size() <= LIMIT && hasTable(db, "acceptance_runs")) {
            String select = """
                WITH pending AS (
                    SELECT project_id,run_id,json_extract(content,'$.rounds[#-1].pair.patchVersion') AS version
                    FROM acceptance_runs AS r WHERE
                """ + AcceptanceStore.UNAPPLIED_ACCEPTED_PAIR + """
                )
                SELECT p.id,p.directory,pending.version,substr(json_extract(r.content,'$.goal'),1,280)
                FROM pending JOIN active_projects p ON p.id=pending.project_id AND p.kind='repository'
                JOIN runs r ON r.project_id=pending.project_id AND r.id=pending.run_id
                ORDER BY r.rowid DESC LIMIT ?
                """;
            decisions.addAll(list(db, select, row -> new Decision(row.getString(1), projectName(row.getString(2)),
                "Применение патча · версия " + row.getLong(3), row.getString(4)), LIMIT + 1 - decisions.size()));
        }
        List<Task> tasks = List.of();
        if (hasTable(db, "board_tasks")) {
            String graph = "(SELECT content FROM graphs WHERE project_id=p.id ORDER BY revision DESC LIMIT 1)";
            if (hasTable(db, "comparison_run_graphs")) {
                graph = "coalesce((SELECT content FROM comparison_run_graphs WHERE project_id=p.id AND run_id=t.run_id)," + graph + ")";
            }
            String sql = """
                SELECT p.id,p.directory,t.id,substr(json_extract(t.content,'$.title'),1,280),t.status,
                    (SELECT json_extract(a.value,'$.name') FROM
                      json_each(%s,'$.agents') a
                     WHERE json_extract(a.value,'$.id')=coalesce(t.assignee_agent_id,t.target_agent_id) LIMIT 1),s.id
                """.formatted(graph) + TASK_SESSION + """
                WHERE t.status IN ('open','accepted') AND NOT EXISTS (
                    SELECT 1 FROM stopped_runs x WHERE x.project_id=t.project_id AND x.run_id=t.run_id)
                ORDER BY t.sequence DESC LIMIT ?
                """;
            tasks = list(db, sql, row -> new Task(row.getString(1), projectName(row.getString(2)), row.getString(3),
                row.getString(4), row.getString(5), row.getString(6), row.getString(7) != null), LIMIT + 1);
        }
        return new Overview(firstPage(decisions), firstPage(tasks), decisions.size() > LIMIT || tasks.size() > LIMIT);
    }

    static Conversation conversation(Connection db, String project, String task) throws SQLException {
        var target = target(db, project, task);
        var excerpts = list(db, """
            SELECT json_extract(content,'$.role'),substr(json_extract(content,'$.text'),1,?),length(json_extract(content,'$.text'))>?
            FROM messages WHERE project_id=? AND session_id=? AND json_extract(content,'$.role') IN ('assistant','user')
            ORDER BY sequence DESC LIMIT ?
            """, row -> new Excerpt(row.getString(1), row.getString(2), row.getBoolean(3)),
            MESSAGE_CHARS, MESSAGE_CHARS, project, target.session(), LIMIT + 1);
        var page = firstPage(excerpts).reversed();
        boolean truncated = excerpts.size() > LIMIT || page.stream().anyMatch(Excerpt::truncated);
        var messages = page.stream().map(m -> new Message(m.role(), m.truncated() ? m.text() + "…" : m.text())).toList();
        return new Conversation(target.projectName(), target.title(), messages, truncated,
            target.active() && canBeginTurn(db, project, target.session()));
    }

    private static boolean canBeginTurn(Connection db, String project, String sessionId) throws SQLException {
        var session = KernelStore.session(db, project, sessionId);
        try {
            RunDelegation.requireInteractiveSession(db, project, sessionId, session.runId());
            BoardSessions.requireReady(db, project, session, false);
            return true;
        } catch (KernelProblem denied) {
            if (denied.status == HttpStatus.NOT_FOUND || denied.status == HttpStatus.CONFLICT) return false;
            throw denied;
        }
    }

    static String writableSession(Connection db, String project, String task) throws SQLException {
        var target = target(db, project, task);
        if (!target.active()) throw KernelProblem.conflict("task_unavailable", "Поручение закрыто для сообщений.");
        return target.session();
    }

    private static Target target(Connection db, String project, String task) throws SQLException {
        if (project == null || project.isBlank() || project.length() > 200 || task == null || task.isBlank() || task.length() > 200) {
            throw KernelProblem.invalid("Укажите проект и поручение.");
        }
        if (!hasTable(db, "board_tasks")) throw KernelProblem.missing("Task conversation");
        var target = one(db, """
            SELECT p.directory,substr(json_extract(t.content,'$.title'),1,280),s.id,
                t.status='accepted' AND NOT EXISTS (SELECT 1 FROM stopped_runs x
                    WHERE x.project_id=t.project_id AND x.run_id=t.run_id)
            """ + TASK_SESSION
            + " WHERE t.project_id=? AND t.id=?", row -> new Target(projectName(row.getString(1)), row.getString(2),
                row.getString(3), row.getBoolean(4)), project, task);
        if (target == null || target.session() == null) throw KernelProblem.missing("Task conversation");
        return target;
    }

    private static String projectName(String directory) {
        Path name = Path.of(directory).getFileName();
        return name == null ? "Проект" : name.toString();
    }

    private static <T> List<T> firstPage(List<T> items) {
        return items.subList(0, Math.min(LIMIT, items.size()));
    }
}
