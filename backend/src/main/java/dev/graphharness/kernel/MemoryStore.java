package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.list;
import static dev.graphharness.kernel.KernelDatabase.one;
import static dev.graphharness.kernel.KernelStore.appendEvent;
import static dev.graphharness.kernel.KernelStore.session;

import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;

final class MemoryStore {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Set<String> KINDS = Set.of("finding", "artifact", "decision");
    private static final int MAX_NOTE = 4_000;
    private static final int MAX_QUERY = 1_000;
    private static final String VISIBLE = """
        ((scope_run_id IS NULL AND (? IS NULL OR seq <= ?))
          OR (? IS NOT NULL AND scope_run_id = ?))
        """;
    private final KernelStore store;
    private final MemoryEmbedder model;
    private boolean initialized;

    MemoryStore(KernelStore store, MemoryEmbedder model) {
        this.store = store;
        this.model = model;
    }

    record Propose(String commandId, String messageId, String kind, String text, String taskId) {}
    record ProposeForget(String commandId, String messageId, String findingId) {}
    record ForgetDraft(String id, String sessionId) {}
    record Proposal(String id, String projectId, String sessionId, String messageId, String kind,
                    String text, String taskId, String scopeRunId, String targetFindingId) {}
    record Finding(String id, long seq, String kind, String text, String taskId, String sourceSessionId,
                   String sourceMessageId, Instant confirmedAt, String sourceUrl) {}
    record Hit(Finding finding, Double score) {}
    record Source(String projectId, String sessionId, KernelModels.Message message) {}

    private record Scope(String runId, Long cutoff) {}
    private record ProposalCommand(String sessionId, Propose input) {}
    private record ForgetCommand(String sessionId, ProposeForget input) {}
    private record Indexed(Finding finding, byte[] vector) {}

    private synchronized void initialize() {
        if (initialized) return;
        store.database().write(connection -> {
            execute(connection, """
                CREATE TABLE IF NOT EXISTS comparison_memory_scopes (
                  project_id TEXT, run_id TEXT, baseline_seq INTEGER,
                  PRIMARY KEY(project_id, run_id)
                )
                """);
            execute(connection, """
                CREATE TABLE IF NOT EXISTS memory_proposals (
                  project_id TEXT NOT NULL REFERENCES projects(id), id TEXT NOT NULL,
                  session_id TEXT NOT NULL, content TEXT NOT NULL,
                  PRIMARY KEY(project_id, id),
                  FOREIGN KEY(project_id, session_id) REFERENCES sessions(project_id, id)
                )
                """);
            if (!KernelDatabase.hasColumn(connection, "memory_proposals", "skipped")) {
                execute(connection, "ALTER TABLE memory_proposals ADD COLUMN skipped INTEGER NOT NULL DEFAULT 0");
            }
            if (!KernelDatabase.hasColumn(connection, "memory_proposals", "forgotten")) {
                execute(connection, "ALTER TABLE memory_proposals ADD COLUMN forgotten INTEGER NOT NULL DEFAULT 0");
            }
            boolean migrateSources = one(connection, """
                SELECT 1 FROM pragma_table_info('memory_findings') WHERE name='source_session_id' AND "notnull"=1
                """, row -> true) != null;
            if (migrateSources) execute(connection, "ALTER TABLE memory_findings RENAME TO previous_memory_findings");
            execute(connection, """
                CREATE TABLE IF NOT EXISTS memory_findings (
                  seq INTEGER PRIMARY KEY AUTOINCREMENT, project_id TEXT NOT NULL REFERENCES projects(id),
                  id TEXT NOT NULL, scope_run_id TEXT, task_id TEXT, kind TEXT NOT NULL, body TEXT NOT NULL,
                  source_session_id TEXT, source_message_id TEXT, confirmed_at TEXT NOT NULL,
                  model TEXT NOT NULL, embedding BLOB NOT NULL,
                  UNIQUE(project_id, id),
                  FOREIGN KEY(project_id, source_session_id) REFERENCES sessions(project_id, id),
                  FOREIGN KEY(project_id, scope_run_id) REFERENCES runs(project_id, id)
                )
                """);
            if (migrateSources) {
                execute(connection, "INSERT INTO memory_findings SELECT * FROM previous_memory_findings");
                execute(connection, "DROP TABLE previous_memory_findings");
            }
            execute(connection, "CREATE INDEX IF NOT EXISTS memory_project_scope ON memory_findings(project_id, scope_run_id, seq)");
            execute(connection, "CREATE INDEX IF NOT EXISTS memory_project_task ON memory_findings(project_id, task_id)");
            return null;
        });
        initialized = true;
    }

    Proposal propose(String projectId, String sessionId, Propose input) {
        initialize();
        if (input == null || input.kind() == null || !KINDS.contains(input.kind())) {
            throw KernelProblem.invalid("Memory kind must be finding, artifact, or decision");
        }
        requireText(input.text(), MAX_NOTE, "Memory text");
        requireText(input.messageId(), 200, "Source message ID");
        if (input.taskId() != null) requireText(input.taskId(), 200, "Task ID");
        return store.command(projectId, input.commandId(), "propose_memory", new ProposalCommand(sessionId, input),
            Proposal.class, (connection, project) -> {
                var ctx = session(connection, projectId, sessionId);
                var scope = scope(connection, projectId, ctx);
                message(connection, projectId, sessionId, input.messageId());
                if (input.taskId() != null) verifyTask(connection, projectId, ctx.runId(), input.taskId());
                var pending = new Proposal(UUID.randomUUID().toString(), projectId, sessionId, input.messageId(),
                    input.kind(), input.text().strip(), input.taskId(), scope.runId(), null);
                insertProposal(connection, pending);
                return pending;
            });
    }

    ForgetDraft proposeForget(String projectId, String sessionId, ProposeForget input) {
        initialize();
        if (input == null) throw KernelProblem.invalid("Select a finding to forget");
        requireText(input.findingId(), 200, "Finding ID");
        requireText(input.messageId(), 200, "Request message ID");
        return store.command(projectId, input.commandId(), "propose_forget_memory", new ForgetCommand(sessionId, input),
            ForgetDraft.class, (connection, project) -> {
                var scope = scope(connection, projectId, session(connection, projectId, sessionId));
                message(connection, projectId, sessionId, input.messageId());
                var draft = one(connection, """
                    SELECT kind, task_id FROM memory_findings WHERE project_id=? AND id=? AND scope_run_id IS ?
                    """, row -> new Proposal(UUID.randomUUID().toString(), projectId, sessionId, input.messageId(),
                        row.getString(1), null, row.getString(2), scope.runId(), input.findingId()),
                    projectId, input.findingId(), scope.runId());
                if (draft == null) throw KernelProblem.missing("Memory finding in this scope");
                insertProposal(connection, draft);
                return new ForgetDraft(draft.id(), sessionId);
            });
    }

    private static void insertProposal(Connection connection, Proposal proposal) throws SQLException {
        execute(connection, "INSERT INTO memory_proposals(project_id,id,session_id,content) VALUES (?, ?, ?, ?)",
            proposal.projectId(), proposal.id(), proposal.sessionId(), JSON.writeValueAsString(proposal));
        if (proposal.scopeRunId() == null) {
            appendEvent(connection, proposal.projectId(), "memory.proposed",
                JSON.createObjectNode().put("id", proposal.id()).put("sessionId", proposal.sessionId()));
        }
    }

    // A forget draft holds only the ID. Its preview always comes from the current, scoped finding.
    private static final String PROPOSAL_VIEW = """
        SELECT CASE WHEN f.id IS NULL THEN p.content ELSE json_set(p.content, '$.text', f.body) END
        FROM memory_proposals p LEFT JOIN memory_findings f ON f.project_id=p.project_id
          AND f.id=json_extract(p.content, '$.targetFindingId')
          AND f.scope_run_id IS json_extract(p.content, '$.scopeRunId')
        WHERE p.project_id=? AND p.session_id=? AND p.skipped=0 AND p.forgotten=0
          AND (json_extract(p.content, '$.targetFindingId') IS NULL OR f.id IS NOT NULL)
        """;

    List<Proposal> pending(String projectId, String sessionId) {
        initialize();
        return store.database().read(connection -> {
            var scope = scope(connection, projectId, session(connection, projectId, sessionId));
            return list(connection, PROPOSAL_VIEW + """
                  AND json_extract(p.content, '$.scopeRunId') IS ?
                  AND NOT EXISTS (
                    SELECT 1 FROM memory_findings f WHERE f.project_id=p.project_id AND f.id=p.id
                  )
                ORDER BY p.rowid
                """, row -> JSON.readValue(row.getString(1), Proposal.class), projectId, sessionId, scope.runId());
        });
    }

    Proposal review(String projectId, String sessionId, String id) {
        initialize();
        return store.database().read(connection -> {
            var pending = proposal(connection, projectId, sessionId, id);
            ensureScope(connection, pending);
            return pending;
        });
    }

    void skip(String projectId, String sessionId, String id) {
        initialize();
        store.database().write(connection -> {
            KernelStore.project(connection, projectId);
            var skipped = one(connection, "SELECT skipped FROM memory_proposals WHERE project_id=? AND session_id=? AND id=?",
                row -> row.getBoolean(1), projectId, sessionId, id);
            if (skipped == null) throw KernelProblem.missing("Memory proposal");
            if (skipped) return null;
            var proposal = proposal(connection, projectId, sessionId, id);
            var scope = ensureScope(connection, proposal);
            if (!select(connection, projectId, sessionId, id, null, null, 1).isEmpty()) {
                throw KernelProblem.conflict("memory_already_confirmed", "Memory was already confirmed");
            }
            execute(connection, "UPDATE memory_proposals SET skipped=1 WHERE project_id=? AND session_id=? AND id=?",
                projectId, sessionId, id);
            if (scope.runId() == null) {
                appendEvent(connection, projectId, "memory.skipped",
                    JSON.createObjectNode().put("id", id).put("sessionId", sessionId));
            }
            return null;
        });
    }

    void forget(String projectId, String sessionId, String id, boolean confirmed) {
        if (!confirmed) throw KernelProblem.invalid("Explicit owner confirmation is required");
        initialize();
        store.database().write(connection -> {
            var scope = scope(connection, projectId, session(connection, projectId, sessionId));
            var applied = one(connection, """
                SELECT forgotten FROM memory_proposals WHERE project_id=? AND session_id=? AND id=? AND skipped=0
                  AND json_extract(content,'$.targetFindingId') IS NOT NULL AND json_extract(content,'$.scopeRunId') IS ?
                """, row -> row.getBoolean(1), projectId, sessionId, id, scope.runId());
            if (applied == null) throw KernelProblem.missing("Memory forget proposal");
            if (applied) return null;
            var draft = proposal(connection, projectId, sessionId, id);
            var target = draft.targetFindingId();
            execute(connection, "DELETE FROM memory_findings WHERE project_id=? AND id=? AND scope_run_id IS ?",
                projectId, target, scope.runId());
            // Removing the original save proposal and invalidating its cached result prevents replay from restoring it.
            execute(connection, "DELETE FROM memory_proposals WHERE project_id=? AND id=?", projectId, target);
            execute(connection, """
                UPDATE commands SET result='null' WHERE project_id=? AND operation='propose_memory'
                  AND json_extract(result,'$.id')=?
                """, projectId, target);
            execute(connection, "UPDATE memory_proposals SET forgotten=1 WHERE project_id=? AND id=?", projectId, id);
            if (scope.runId() == null) appendEvent(connection, projectId, "memory.forgotten",
                JSON.createObjectNode().put("id", target).put("sessionId", sessionId));
            return null;
        });
    }

    PersonalConversations.Deleted deleteConversation(String projectId, String sessionId, PersonalConversations.Delete input) {
        initialize();
        return PersonalConversations.delete(store, projectId, sessionId, input);
    }

    List<Finding> saved(String projectId, String sessionId) {
        initialize();
        return store.database().read(connection -> {
            if (!session(connection, projectId, sessionId).isPersonalConversation(KernelStore.project(connection, projectId))) {
                throw KernelProblem.missing("Personal conversation");
            }
            return list(connection, """
                SELECT seq, id, kind, body, task_id, source_session_id, source_message_id, confirmed_at
                FROM memory_findings WHERE project_id=? AND source_session_id=? AND scope_run_id IS NULL ORDER BY seq
                """, row -> indexed(row, projectId, sessionId, false).finding(), projectId, sessionId);
        });
    }

    Finding confirm(String projectId, String sessionId, String id, boolean confirmed) {
        if (!confirmed) throw KernelProblem.invalid("Explicit owner confirmation is required");
        initialize();
        var proposal = store.database().read(connection -> {
            var pending = proposal(connection, projectId, sessionId, id);
            ensureScope(connection, pending);
            if (pending.targetFindingId() != null) throw KernelProblem.invalid("Use the forget confirmation for this proposal");
            return pending;
        });
        var existing = store.database().read(
            connection -> select(connection, projectId, sessionId, id, null, null, 1));
        if (!existing.isEmpty()) return existing.getFirst().finding();

        var vector = pack(model.embed(proposal.text(), false));
        return store.database().write(connection -> {
            var scope = ensureScope(connection, proposal(connection, projectId, sessionId, id));
            message(connection, projectId, sessionId, proposal.messageId());
            var prior = select(connection, projectId, sessionId, id, null, null, 1);
            if (!prior.isEmpty()) return prior.getFirst().finding();
            execute(connection, """
                INSERT INTO memory_findings(project_id, id, scope_run_id, task_id, kind, body,
                    source_session_id, source_message_id, confirmed_at, model, embedding)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, projectId, id, scope.runId(), proposal.taskId(), proposal.kind(), proposal.text(),
                sessionId, proposal.messageId(), Instant.now().toString(), model.model(), vector);
            if (scope.runId() == null) {
                appendEvent(connection, projectId, "memory.confirmed",
                    JSON.createObjectNode().put("id", id).put("sessionId", sessionId));
            }
            return select(connection, projectId, sessionId, id, null, null, 1).getFirst().finding();
        });
    }

    List<Hit> search(String projectId, String sessionId, String id, String taskId, String query, int limit) {
        if (id == null && taskId == null && query == null) throw KernelProblem.invalid("Select a finding, task, or query");
        if (limit < 1 || limit > 50) throw KernelProblem.invalid("Memory limit must be between 1 and 50");
        if (query != null) requireText(query, MAX_QUERY, "Query");
        if (id != null) requireText(id, 200, "Finding ID");
        if (taskId != null) requireText(taskId, 200, "Task ID");
        initialize();
        if (query == null) {
            return store.database().read(connection -> select(connection, projectId, sessionId, id, taskId, null, limit))
                .stream().map(entry -> new Hit(entry.finding(), null)).toList();
        }

        // Resolve session membership before passing text to the local model.
        store.database().read(connection -> scope(connection, projectId, session(connection, projectId, sessionId)));
        var queryVector = normalize(model.embed(query.strip(), true));
        var entries = store.database().read(connection -> select(connection, projectId, sessionId, id, taskId,
            model.model(), Integer.MAX_VALUE));
        var hits = new ArrayList<Hit>();
        for (var entry : entries) {
            if (entry.vector().length == queryVector.length * Float.BYTES) {
                hits.add(new Hit(entry.finding(), similarity(queryVector, entry.vector())));
            }
        }
        return hits.stream().sorted(Comparator.comparingDouble(Hit::score).reversed()
            .thenComparing(hit -> hit.finding().seq(), Comparator.reverseOrder())).limit(limit).toList();
    }

    Source source(String projectId, String sessionId, String id) {
        initialize();
        return store.database().read(connection -> {
            var visible = select(connection, projectId, sessionId, id, null, null, 1);
            if (visible.isEmpty()) throw KernelProblem.missing("Memory finding");
            var finding = visible.getFirst().finding();
            return new Source(projectId, finding.sourceSessionId(),
                message(connection, projectId, finding.sourceSessionId(), finding.sourceMessageId()));
        });
    }

    private static Scope ensureScope(Connection connection, Proposal proposal) throws SQLException {
        var scope = scope(connection, proposal.projectId(), session(connection, proposal.projectId(), proposal.sessionId()));
        if (!Objects.equals(scope.runId(), proposal.scopeRunId())) {
            throw KernelProblem.conflict("memory_scope_changed", "Memory scope changed before confirmation");
        }
        return scope;
    }

    private static Scope scope(Connection connection, String projectId, KernelModels.Session session) throws SQLException {
        if (session.runId() == null) return new Scope(null, null);
        var cutoff = one(connection, """
            SELECT baseline_seq FROM comparison_memory_scopes WHERE project_id=? AND run_id=?
            """, row -> row.getLong(1), projectId, session.runId());
        return cutoff == null ? new Scope(null, null) : new Scope(session.runId(), cutoff);
    }

    private static Proposal proposal(Connection connection, String projectId, String sessionId, String id) throws SQLException {
        var pending = one(connection, PROPOSAL_VIEW + " AND p.id=?",
            row -> JSON.readValue(row.getString(1), Proposal.class), projectId, sessionId, id);
        if (pending == null) throw KernelProblem.missing("Memory proposal");
        return pending;
    }

    private static KernelModels.Message message(Connection connection, String projectId, String sessionId, String id)
            throws SQLException {
        var source = one(connection, """
            SELECT content FROM messages WHERE project_id=? AND session_id=? AND json_extract(content,'$.id')=?
            """, row -> JSON.readValue(row.getString(1), KernelModels.Message.class), projectId, sessionId, id);
        if (source == null) throw KernelProblem.missing("Source message");
        return source;
    }

    private static void verifyTask(Connection connection, String projectId, String runId, String taskId) throws SQLException {
        var table = one(connection, "SELECT 1 FROM sqlite_schema WHERE type='table' AND name='board_tasks'", row -> true);
        if (runId == null || table == null || one(connection, """
            SELECT 1 FROM board_tasks WHERE project_id=? AND run_id=? AND id=?
            """, row -> true, projectId, runId, taskId) == null) {
            throw KernelProblem.missing("Task");
        }
    }

    private static List<Indexed> select(Connection connection, String projectId, String sessionId, String id,
                                        String taskId, String embeddingModel, int limit) throws SQLException {
        var scope = scope(connection, projectId, session(connection, projectId, sessionId));
        return list(connection, """
            SELECT seq, id, kind, body, task_id, source_session_id, source_message_id, confirmed_at, model, embedding
            FROM memory_findings WHERE project_id=? AND (? IS NULL OR id=?) AND (? IS NULL OR task_id=?)
              AND (? IS NULL OR model=?) AND
            """ + VISIBLE + " ORDER BY seq DESC LIMIT ?",
            row -> indexed(row, projectId, sessionId, embeddingModel != null),
            projectId, id, id, taskId, taskId, embeddingModel, embeddingModel,
            scope.cutoff(), scope.cutoff(), scope.runId(), scope.runId(), limit);
    }

    private static Indexed indexed(ResultSet row, String projectId, String sessionId, boolean semantic) throws SQLException {
        var id = row.getString("id");
        var url = row.getString("source_session_id") == null ? null : "/api/v1/kernel/projects/" + projectId + "/sessions/" + sessionId + "/memory/" + id + "/source";
        var value = new Finding(id, row.getLong("seq"), row.getString("kind"), row.getString("body"),
            row.getString("task_id"), row.getString("source_session_id"), row.getString("source_message_id"),
            Instant.parse(row.getString("confirmed_at")), url);
        return new Indexed(value, semantic ? row.getBytes("embedding") : null);
    }

    private static void requireText(String value, int maximum, String field) {
        if (value == null || value.isBlank() || value.length() > maximum) {
            throw KernelProblem.invalid(field + " is missing or too long");
        }
    }

    private static float[] normalize(float[] vector) {
        if (vector == null || vector.length == 0 || vector.length > 4096) {
            throw KernelProblem.unavailable("Invalid local memory vector", null);
        }
        double norm = 0;
        for (var value : vector) {
            if (!Float.isFinite(value)) throw KernelProblem.unavailable("Invalid local memory vector", null);
            norm += (double) value * value;
        }
        if (norm == 0) throw KernelProblem.unavailable("Invalid local memory vector", null);
        double length = Math.sqrt(norm);
        var result = new float[vector.length];
        for (int i = 0; i < vector.length; i++) result[i] = (float) (vector[i] / length);
        return result;
    }

    private static byte[] pack(float[] vector) {
        var normalized = normalize(vector);
        var bytes = ByteBuffer.allocate(Math.multiplyExact(normalized.length, Float.BYTES));
        for (var value : normalized) bytes.putFloat(value);
        return bytes.array();
    }

    private static double similarity(float[] query, byte[] stored) {
        var candidate = ByteBuffer.wrap(stored);
        double score = 0;
        for (var value : query) score += (double) value * candidate.getFloat();
        return Math.max(-1, Math.min(1, score));
    }
}
