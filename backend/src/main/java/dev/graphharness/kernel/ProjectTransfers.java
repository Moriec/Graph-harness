package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.one;
import static dev.graphharness.kernel.KernelRouting.hasTable;
import static dev.graphharness.kernel.KernelRouting.materials;
import static dev.graphharness.kernel.KernelRouting.prompt;
import static dev.graphharness.kernel.KernelStore.appendEvent;
import static dev.graphharness.kernel.KernelStore.commandKey;
import static dev.graphharness.kernel.KernelStore.graph;
import static dev.graphharness.kernel.KernelStore.insertMessage;
import static dev.graphharness.kernel.KernelStore.project;
import static dev.graphharness.kernel.KernelStore.replay;
import static dev.graphharness.kernel.KernelStore.requireText;

import dev.graphharness.kernel.KernelBoard.Task;
import dev.graphharness.kernel.KernelModels.Graph;
import dev.graphharness.kernel.KernelModels.Project;
import dev.graphharness.kernel.KernelRouting.Transfer;
import dev.graphharness.kernel.KernelRouting.TransferInput;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

final class ProjectTransfers {
    private ProjectTransfers() {}

    static void initialize(Connection connection) throws SQLException {
        execute(connection, """
            CREATE TABLE IF NOT EXISTS project_transfers (
                source_project_id TEXT NOT NULL, source_session_id TEXT NOT NULL,
                target_project_id TEXT NOT NULL, task_id TEXT NOT NULL,
                PRIMARY KEY (target_project_id, task_id),
                FOREIGN KEY (source_project_id, source_session_id) REFERENCES sessions(project_id, id),
                FOREIGN KEY (target_project_id, task_id) REFERENCES board_tasks(project_id, id)
            )
            """);
        execute(connection, """
            CREATE INDEX IF NOT EXISTS source_transfers ON project_transfers(source_project_id, source_session_id, task_id)
            """);
    }

    static Transfer open(KernelStore store, String sourceProjectId, String sourceSessionId, TransferInput input) {
        requireText(input.targetProjectId(), "Choose a target project by ID");
        requireText(input.text(), "Transfer text is required");
        var material = materials(input.materials());
        var key = commandKey(sourceProjectId, input.commandId(), "transfer_to_project",
            new SourceRequest(sourceSessionId, input));
        var prepared = store.database().read(connection -> {
            personal(project(connection, sourceProjectId), sourceSessionId);
            var destination = project(connection, input.targetProjectId());
            var prior = replay(connection, key, Transfer.class);
            if (prior != null) {
                return new Prepared(null, null, prior);
            }
            if (!"repository".equals(destination.kind())) {
                throw KernelProblem.missing("Target project");
            }
            var graph = graph(connection, destination.id());
            if (graph.entryAgentId() == null) {
                throw KernelProblem.conflict("missing_target_entry", "Target project has no entry agent");
            }
            return new Prepared(destination, graph, null);
        });
        if (prepared.prior() != null) {
            return prepared.prior();
        }

        String base;
        try {
            base = KernelGit.base(prepared.project().directory(), null);
        } catch (KernelProblem failure) {
            var concurrent = store.database().read(connection -> replay(connection, key, Transfer.class));
            if (concurrent != null) {
                return concurrent;
            }
            throw failure;
        }

        return store.command(key, Transfer.class, (connection, source) -> {
            String destinationId = prepared.project().id();
            var graph = graph(connection, destinationId);
            if (graph.revision() != prepared.graph().revision()) {
                throw KernelProblem.conflict("graph_revision_conflict", "Target graph revision has changed");
            }
            var run = store.insertRun(connection, prepared.project(), graph, input.text(), List.of(), base);
            var task = KernelBoard.insertTask(connection, destinationId, run.id(), null, input.text(), input.text(),
                graph.entryAgentId(), List.of());
            insertMessage(connection, destinationId, run.entrySessionId(), "user", prompt(input.text(), material));
            execute(connection, """
                INSERT INTO project_transfers (source_project_id, source_session_id, target_project_id, task_id)
                VALUES (?, ?, ?, ?)
                """, sourceProjectId, sourceSessionId, destinationId, task.id());
            var transfer = transfer(destinationId, task);
            insertMessage(connection, sourceProjectId, sourceSessionId, "assistant",
                "Sent to project " + destinationId + ", task " + task.id());
            appendEvent(connection, sourceProjectId, "transfer.opened", transfer);
            return transfer;
        });
    }

    static Transfer status(Connection connection, String sourceProjectId, String sourceSessionId, String taskId)
        throws SQLException {
        personal(project(connection, sourceProjectId), sourceSessionId);
        var target = one(connection, """
            SELECT target_project_id FROM project_transfers
            WHERE source_project_id = ? AND source_session_id = ? AND task_id = ?
            """, row -> row.getString(1), sourceProjectId, sourceSessionId, taskId);
        if (target == null) {
            throw KernelProblem.missing("Transfer");
        }
        project(connection, target);
        return transfer(target, KernelBoard.task(connection, target, taskId));
    }

    static void completed(Connection connection, String targetProjectId, Task task) throws SQLException {
        if (!hasTable(connection, "project_transfers")) {
            return;
        }
        var source = one(connection, """
            SELECT source_project_id, source_session_id FROM project_transfers
            WHERE target_project_id = ? AND task_id = ?
            """, row -> new Source(row.getString(1), row.getString(2)), targetProjectId, task.id());
        if (source == null) {
            return;
        }
        insertMessage(connection, source.projectId(), source.sessionId(), "assistant",
            "Project " + targetProjectId + ", task " + task.id() + ": " + task.result());
        appendEvent(connection, source.projectId(), "transfer.completed", transfer(targetProjectId, task));
    }

    private static void personal(Project project, String sessionId) {
        if (!"personal".equals(project.kind()) || !project.personalSessionId().equals(sessionId)) {
            throw KernelProblem.missing("Personal session");
        }
    }

    private static Transfer transfer(String targetProjectId, Task task) {
        return new Transfer(targetProjectId, task.runId(), task.id(), task.targetAgentId(), task.status(), task.result());
    }

    private record Prepared(Project project, Graph graph, Transfer prior) {}
    private record Source(String projectId, String sessionId) {}
    private record SourceRequest(String sourceSessionId, TransferInput input) {}
}
