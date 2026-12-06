package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.list;
import static dev.graphharness.kernel.KernelDatabase.one;
import static dev.graphharness.kernel.KernelModels.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import dev.graphharness.llm.LlmSettings;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

@Component
public final class KernelStore {
    private static final JsonMapper JSON = JsonMapper.builder().enable(JsonNodeFeature.WRITE_PROPERTIES_SORTED).build();
    private static final int EVENT_PAGE_SIZE = 100;
    private static final String PERSONAL = "personal";
    private static final Set<String> MESSAGE_ROLES = Set.of("user", "assistant");

    private final KernelDatabase storage;
    private final PresetReferenceAccess presetAccess;
    private final LlmSettings llm;

    @Autowired
    KernelStore(@Value("${HARNESS_KERNEL_DB_FILE:}") String filename, ObjectProvider<PresetReferenceAccess> presetAccess,
                ObjectProvider<LlmSettings> llm) {
        this(filename.isBlank() ? null : Path.of(filename),
            presetAccess.getIfAvailable(() -> (project, reference) -> false), llm.getIfAvailable());
    }

    public KernelStore(Path filename) {
        this(filename, (project, reference) -> false);
    }

    KernelStore(Path filename, PresetReferenceAccess presetAccess) {
        this(filename, presetAccess, null);
    }

    private KernelStore(Path filename, PresetReferenceAccess presetAccess, LlmSettings llm) {
        this.llm = llm;
        storage = filename == null ? null : new KernelDatabase(filename);
        this.presetAccess = presetAccess;
    }

    public List<Project> listProjects() {
        return database().read(connection -> list(connection, """
            SELECT content FROM active_projects ORDER BY registration_order
            """,
            row -> read(row, Project.class)));
    }

    public Project openProject(String directory) {
        return openProject(directory, true);
    }

    Project openProject(String directory, boolean restoreDetached) {
        requireText(directory, "Directory is required");
        String canonical = KernelGit.repository(directory);
        return database().write(connection -> {
            var existing = one(connection, "SELECT content FROM projects WHERE directory = ?",
                row -> read(row, Project.class), canonical);
            if (existing != null) {
                if (restoreDetached) execute(connection, "DELETE FROM detached_projects WHERE project_id=?", existing.id());
                else project(connection, existing.id());
                return existing;
            }
            var project = new Project(id(), "repository", canonical, null);
            insertProject(connection, project, new Graph(0, null, List.of(), List.of()));
            return project;
        });
    }

    void removeProject(String projectId) {
        synchronized (ProjectDocuments.writeLock(projectId)) {
            database().write(c -> {
                String kind = one(c, "SELECT kind FROM projects WHERE id=?", row -> row.getString(1), projectId);
                if (kind == null) throw KernelProblem.missing("Project");
                if (PERSONAL.equals(kind)) throw KernelProblem.conflict("personal_project", "Личное пространство нельзя убрать.");
                if (ProjectActivity.busy(c, projectId)) {
                    throw KernelProblem.conflict("project_busy", "Дождитесь завершения активной операции в проекте.");
                }
                execute(c, "INSERT OR IGNORE INTO detached_projects(project_id) VALUES (?)", projectId);
                return null;
            });
        }
    }

    public Project openPersonal() {
        return database().write(connection -> {
            var existing = one(connection, "SELECT content FROM projects WHERE kind = 'personal'",
                row -> read(row, Project.class));
            if (existing != null) {
                return existing;
            }
            String agentId = id();
            var session = new Session(id(), null, agentId);
            var project = new Project(id(), PERSONAL, null, session.id());
            var agent = JSON.createObjectNode().put("id", agentId).put("name", "Assistant");
            agent.putArray("permissions").add(PersonalTools.SCHEDULE);
            insertProject(connection, project, new Graph(1, agentId, List.of(agent), List.of()));
            insertSession(connection, project.id(), session);
            return project;
        });
    }

    public Graph saveGraph(String projectId, SaveGraph input) {
        return command(projectId, input.commandId(), "save_graph", input, Graph.class, (connection, project) -> {
            var current = graph(connection, projectId);
            checkRevision(current, input.expectedRevision());
            var validated = validatedGraph(input, current.revision() + 1);
            var rules = input.rules() == null ? current.rules() : input.rules();
            var updated = new Graph(validated.revision(), validated.entryAgentId(), validated.agents(),
                validated.links(), rules, current.sourcePreset());
            return commitGraph(connection, project, current, updated);
        });
    }

    List<AgentTemplateLibrary.Template> agentTemplates() {
        configureBuiltinRoutes();
        return database().read(AgentTemplateLibrary::all);
    }

    AgentTemplateLibrary.Template createAgentTemplate(PresetModels.Agent input) {
        return database().write(connection -> AgentTemplateLibrary.create(connection, input));
    }

    AgentTemplateLibrary.Template editAgentTemplate(String id, AgentTemplateLibrary.Edit input) {
        return database().write(connection -> {
            var template = AgentTemplateLibrary.edit(connection, id, input);
            BuiltinAgentTemplates.templateEdited(connection, id);
            return template;
        });
    }

    void removeAgentTemplate(String id, Long version) {
        database().write(connection -> {
            AgentTemplateLibrary.remove(connection, id, version);
            return null;
        });
    }

    AgentTemplateLibrary.Preview previewAgentTemplate(String projectId, AgentTemplateLibrary.Selection input) {
        return database().read(connection -> {
            var project = project(connection, projectId);
            requireRepositoryForTemplate(project);
            var template = AgentTemplateLibrary.selected(connection, input.templateId(), input.version());
            return new AgentTemplateLibrary.Preview(
                AgentTemplateLibrary.unresolved(project, template.configuration(), presetAccess));
        });
    }

    Graph addAgentTemplate(String projectId, AgentTemplateLibrary.Add input) {
        return command(projectId, input.commandId(), "add_agent_template", input, Graph.class, (connection, project) -> {
            requireRepositoryForTemplate(project);
            var current = graph(connection, projectId);
            checkRevision(current, input.expectedRevision());
            var configuration = AgentTemplateLibrary.selected(connection, input.templateId(), input.version()).configuration();
            if (!AgentTemplateLibrary.unresolved(project, configuration, presetAccess).isEmpty()) {
                throw KernelProblem.conflict("agent_template_reference_unresolved", "Agent template references are unavailable for this project");
            }
            String agentId = id();
            var agent = JSON.<ObjectNode>valueToTree(configuration);
            agent.put("id", agentId);
            var agents = new ArrayList<JsonNode>(current.agents());
            agents.add(agent);
            var entry = current.entryAgentId() == null ? agentId : current.entryAgentId();
            var updated = new Graph(current.revision() + 1, entry, List.copyOf(agents), current.links(),
                current.rules(), current.sourcePreset());
            AgentTemplateLibrary.recordCopy(connection, projectId, agentId);
            return commitGraph(connection, project, current, updated);
        });
    }

    private static void requireRepositoryForTemplate(Project project) {
        if (!"repository".equals(project.kind())) {
            throw KernelProblem.invalid("Agent templates can be added to repository projects");
        }
    }

    public List<PresetModels.Preset> listPresets() {
        configureBuiltinRoutes();
        return database().read(PresetLibrary::listCurrent);
    }

    public PresetModels.Preset getPreset(String id, Long version) {
        if (version == null) configureBuiltinRoutes();
        return database().read(connection -> PresetLibrary.get(connection, id, version));
    }

    private void configureBuiltinRoutes() {
        if (llm == null || !database().read(BuiltinAgentTemplates::hasUnconfiguredSeeds)) return;
        database().write(connection -> {
            BuiltinAgentTemplates.configureRoutes(connection, llm);
            return null;
        });
    }

    public PresetModels.Preset createPreset(PresetModels.Create input) {
        boolean replayable = input.commandId() != null;
        if (replayable) {
            checkCommandId(input.commandId());
        }
        String fingerprint = replayable ? fingerprint(input) : null;
        return database().write(connection -> {
            if (replayable) {
                var recorded = PresetLibrary.replayCreate(connection, input.commandId(), fingerprint);
                if (recorded != null) {
                    return recorded;
                }
            }
            var configuration = input.configuration();
            if (input.sourcePreset() != null && (input.sourceProjectId() != null || configuration != null)
                || input.sourceProjectId() != null && configuration != null) {
                throw KernelProblem.invalid("Choose one preset source");
            }
            if (input.sourcePreset() != null) {
                configuration = selectedPreset(connection, input.sourcePreset()).configuration();
            }
            if (input.sourceProjectId() != null) {
                project(connection, input.sourceProjectId());
                configuration = PresetLibrary.fromGraph(graph(connection, input.sourceProjectId()));
            }
            var preset = PresetLibrary.create(connection, input.name(),
                configuration == null ? PresetLibrary.empty() : configuration);
            validatePreset(preset);
            if (replayable) {
                PresetLibrary.recordCreate(connection, input.commandId(), fingerprint, preset);
            }
            return preset;
        });
    }

    public PresetModels.Preset renamePreset(String id, String name) {
        return database().write(connection -> PresetLibrary.rename(connection, id, name));
    }

    public PresetModels.Preset savePresetConfiguration(String id, PresetModels.SaveVersion input) {
        return database().write(connection -> {
            var preset = PresetLibrary.save(connection, id, input);
            validatePreset(preset);
            return preset;
        });
    }

    public PresetModels.Preview previewPreset(String projectId, PresetModels.Selection selection) {
        return database().read(connection -> {
            var project = project(connection, projectId);
            var current = graph(connection, projectId);
            var next = graphFromPreset(selectedPreset(connection, selection), current.revision() + 1);
            checkGraphShape(project, current, next);
            return new PresetModels.Preview(current, next, unresolved(project, next));
        });
    }

    public List<PresetModels.Reference> unresolvedPresetReferences(String projectId, String agentId) {
        return database().read(connection -> {
            var project = project(connection, projectId);
            var graph = graph(connection, projectId);
            return unresolvedPresetReferences(project, graph, agentId);
        });
    }

    public Graph applyPreset(String projectId, PresetModels.Apply input) {
        return command(projectId, input.commandId(), "apply_preset", input, Graph.class, (connection, project) -> {
            if (!input.confirmed()) {
                throw KernelProblem.invalid("Preset application requires confirmation");
            }
            var current = graph(connection, projectId);
            checkRevision(current, input.expectedRevision());
            var next = graphFromPreset(selectedPreset(connection, input.selection()), current.revision() + 1);
            return commitGraph(connection, project, current, next);
        });
    }

    private static void validatePreset(PresetModels.Preset preset) {
        graphFromPreset(preset, 0);
    }

    static PresetModels.Preset selectedPreset(Connection connection, PresetModels.Selection selection)
            throws SQLException {
        if (selection == null || selection.version() == null || selection.version() < 1) {
            throw KernelProblem.invalid("An explicit preset version is required");
        }
        requireText(selection.presetId(), "Preset ID is required");
        return PresetLibrary.get(connection, selection.presetId(), selection.version());
    }

    static Graph graphFromPreset(PresetModels.Preset preset, long revision) {
        var config = preset.configuration();
        var input = new SaveGraph(null, null, config.entryAgentId(),
            config.agents().stream().<JsonNode>map(JSON::valueToTree).toList(),
            config.links().stream().<JsonNode>map(JSON::valueToTree).toList());
        var graph = validatedGraph(input, revision);
        return new Graph(revision, graph.entryAgentId(), graph.agents(), graph.links(), config.rules(),
            new PresetModels.Selection(preset.id(), preset.version()));
    }

    List<PresetModels.Reference> unresolvedPresetReferences(Project project, Graph graph, String agentId) {
        return graph.sourcePreset() == null ? List.of() : PresetLibrary.references(graph).stream()
            .filter(reference -> reference.agentId().equals(agentId) && !presetAccess.canUse(project, reference))
            .toList();
    }

    private List<PresetModels.Reference> unresolved(Project project, Graph graph) {
        return PresetLibrary.references(graph).stream().filter(reference -> !presetAccess.canUse(project, reference)).toList();
    }

    private static void checkRevision(Graph current, Long expected) {
        if (expected == null || expected < 0) {
            throw KernelProblem.invalid("Expected graph revision is required");
        }
        if (current.revision() != expected) {
            throw KernelProblem.conflict("graph_revision_conflict", "Graph revision has changed");
        }
    }

    private static Graph commitGraph(Connection connection, Project project, Graph current, Graph updated)
            throws SQLException {
        checkGraphShape(project, current, updated);
        insertGraph(connection, project.id(), updated);
        appendEvent(connection, project.id(), "graph.saved", updated);
        GraphQuestions.graphChanged(connection, project.id(), updated);
        return updated;
    }

    private static void checkGraphShape(Project project, Graph current, Graph updated) {
        if (PERSONAL.equals(project.kind()) && (updated.agents().size() != 1
            || !Objects.equals(updated.entryAgentId(), current.entryAgentId()) || !updated.links().isEmpty())) {
            throw KernelProblem.invalid("Personal graph must retain its single entry agent");
        }
    }

    public Run startRun(String projectId, StartRun input) {
        var key = commandKey(projectId, input.commandId(), "start_run", input);
        var checked = database().read(connection -> {
            var project = project(connection, projectId);
            var prior = replay(connection, key, Run.class);
            if (prior != null) {
                return new RunState(project, null, prior);
            }
            var graph = graph(connection, projectId);
            if (graph.entryAgentId() == null) {
                throw KernelProblem.conflict("missing_entry_agent", "Graph has no entry agent");
            }
            return new RunState(project, graph, null);
        });
        if (checked.recorded() != null) {
            return checked.recorded();
        }

        requireText(input.goal(), "Run goal is required");
        var criteria = input.criteria() == null ? List.<String>of() : input.criteria();
        criteria.forEach(item -> requireText(item, "Run criteria must contain text"));
        String base;
        try {
            base = KernelGit.base(checked.project().directory(), input.gitBase());
        } catch (KernelProblem failure) {
            var concurrentResult = database().read(connection -> replay(connection, key, Run.class));
            if (concurrentResult != null) {
                return concurrentResult;
            }
            throw failure;
        }

        return command(key, Run.class, (connection, project) -> {
            var graph = graph(connection, projectId);
            if (graph.revision() != checked.graph().revision()) {
                throw KernelProblem.conflict("graph_revision_conflict", "Graph revision has changed");
            }
            return insertRun(connection, project, graph, input.goal(), criteria, base);
        });
    }

    Run insertRun(Connection connection, Project project, Graph graph, String goal, List<String> criteria,
                  String base) throws SQLException {
        String projectId = project.id();
        if (!canUseTemplateReferences(connection, project, graph, graph.entryAgentId())) {
            throw KernelProblem.conflict("agent_template_reference_unresolved", "Entry agent has unavailable template references");
        }
        var preset = graph.sourcePreset();
        PresetModels.AtStart presetAtStart = null;
        if (preset != null) {
            if (!unresolvedPresetReferences(project, graph, graph.entryAgentId()).isEmpty()) {
                throw KernelProblem.conflict("preset_reference_unresolved", "Entry agent has unresolved preset references");
            }
            presetAtStart = new PresetModels.AtStart(preset, selectedPreset(connection, preset).name());
        }
        String runId = id();
        var session = new Session(id(), runId, graph.entryAgentId());
        var run = new Run(runId, goal, List.copyOf(criteria), base, graph.revision(), graph.entryAgentId(),
            session.id(), presetAtStart);
        execute(connection, "INSERT INTO runs (project_id, id, graph_revision, content) VALUES (?, ?, ?, ?)",
            projectId, run.id(), run.graphRevision(), JSON.writeValueAsString(run));
        insertSession(connection, projectId, session);
        appendEvent(connection, projectId, "run.started", JSON.createObjectNode()
            .set("run", JSON.valueToTree(run)).set("session", JSON.valueToTree(session)));
        return run;
    }

    public Run getRun(String projectId, String runId) {
        return database().read(connection -> {
            project(connection, projectId);
            return run(connection, projectId, runId);
        });
    }

    public Snapshot snapshot(String projectId) {
        return database().read(connection -> {
            var project = project(connection, projectId);
            var graph = graph(connection, projectId);
            var runs = list(connection, "SELECT content FROM runs WHERE project_id = ? ORDER BY rowid",
                row -> read(row, Run.class), projectId);
            var sessions = list(connection, "SELECT content FROM sessions WHERE project_id = ? ORDER BY rowid",
                row -> read(row, Session.class), projectId);
            var agentIds = new HashSet<String>();
            graph.agents().forEach(agent -> agentIds.add(agent.path("id").stringValue()));
            var layout = list(connection, """
                SELECT agent_id, x, y FROM agent_layout WHERE project_id = ? ORDER BY agent_id
                """, row -> new AgentPosition(row.getString(1), row.getDouble(2), row.getDouble(3)), projectId)
                .stream().filter(position -> agentIds.contains(position.agentId())).toList();
            long position = one(connection, "SELECT COALESCE(MAX(sequence), 0) FROM events WHERE project_id = ?",
                row -> row.getLong(1), projectId);
            return new Snapshot(project, graph, runs, sessions, layout, cursor(projectId, position));
        });
    }

    public AgentPosition savePosition(String projectId, String agentId, SavePosition input) {
        return command(projectId, input.commandId(), "save_position", new PositionCommand(agentId, input),
            AgentPosition.class, (connection, project) -> {
                requireAgent(graph(connection, projectId), agentId);
                if (input.x() == null || input.y() == null || !Double.isFinite(input.x()) || !Double.isFinite(input.y())) {
                    throw KernelProblem.invalid("Agent position requires finite x and y");
                }
                var position = new AgentPosition(agentId, input.x(), input.y());
                execute(connection, """
                    INSERT INTO agent_layout (project_id, agent_id, x, y) VALUES (?, ?, ?, ?)
                    ON CONFLICT (project_id, agent_id) DO UPDATE SET x = excluded.x, y = excluded.y
                    """, projectId, agentId, position.x(), position.y());
                appendEvent(connection, projectId, "layout.saved", position);
                return position;
            });
    }

    public Session openPersonalSession(String projectId, OpenPersonalSession input) {
        return command(projectId, input.commandId(), "open_personal_session", input, Session.class, (connection, project) -> {
            if (!PERSONAL.equals(project.kind())) {
                throw KernelProblem.invalid("Personal conversations require the personal project");
            }
            var session = new Session(id(), null, graph(connection, projectId).entryAgentId());
            insertSession(connection, projectId, session);
            appendEvent(connection, projectId, "session.opened", session);
            return session;
        });
    }

    public Session openRunSession(String projectId, String runId, OpenSession input) {
        return command(projectId, input.commandId(), "open_session", new RunSession(runId, input),
            Session.class, (connection, project) -> {
                run(connection, projectId, runId);
                requireAgent(graphForRun(connection, projectId, runId), input.agentId());
                var session = new Session(id(), runId, input.agentId());
                insertSession(connection, projectId, session);
                appendEvent(connection, projectId, "session.opened", session);
                return session;
            });
    }

    public Message appendMessage(String projectId, String sessionId, AppendMessage input) {
        return command(projectId, input.commandId(), "append_message", new SessionMessage(sessionId, input),
            Message.class, (connection, project) -> {
                var target = session(connection, projectId, sessionId);
                RunDelegation.requireInteractiveSession(connection, projectId, sessionId, target.runId());
                if (input.role() == null || !MESSAGE_ROLES.contains(input.role())) {
                    throw KernelProblem.invalid("Message role must be user or assistant");
                }
                requireText(input.text(), "Message text is required");
                return insertMessage(connection, projectId, sessionId, input.role(), input.text());
            });
    }

    static Message insertMessage(Connection connection, String projectId, String sessionId, String role, String text)
        throws SQLException {
        var message = new Message(id(), role, text);
        execute(connection, "INSERT INTO messages (project_id, session_id, content) VALUES (?, ?, ?)",
            projectId, sessionId, JSON.writeValueAsString(message));
        appendEvent(connection, projectId, "session.message_appended", JSON.createObjectNode()
            .put("sessionId", sessionId).set("message", JSON.valueToTree(message)));
        return message;
    }

    public List<Message> messages(String projectId, String sessionId) {
        return database().read(connection -> {
            project(connection, projectId);
            session(connection, projectId, sessionId);
            return list(connection, "SELECT content FROM messages WHERE project_id = ? AND session_id = ? ORDER BY sequence",
                row -> read(row, Message.class), projectId, sessionId);
        });
    }

    public EventPage events(String projectId, String after) {
        return database().read(connection -> {
            project(connection, projectId);
            long position = eventPosition(connection, projectId, after);
            var events = list(connection, """
                SELECT sequence, type, content FROM events
                WHERE project_id = ? AND sequence > ? ORDER BY sequence LIMIT ?
                """, row -> new Event(cursor(projectId, row.getLong(1)), row.getString(2),
                    JSON.readTree(row.getString(3))), projectId, position, EVENT_PAGE_SIZE);
            String next = events.isEmpty() ? cursor(projectId, position) : events.getLast().cursor();
            return new EventPage(next, events);
        });
    }

    <T> T command(String projectId, String commandId, String operation, Object input, Class<T> resultType,
                  Command<T> action) {
        return command(commandKey(projectId, commandId, operation, input), resultType, action);
    }

    <T> T command(CommandKey key, Class<T> resultType, Command<T> action) {
        return database().write(connection -> {
            var project = project(connection, key.projectId());
            T recorded = replay(connection, key, resultType);
            if (recorded != null) {
                return recorded;
            }
            T result = action.run(connection, project);
            execute(connection, """
                INSERT INTO commands (project_id, id, operation, fingerprint, result) VALUES (?, ?, ?, ?, ?)
                """, key.projectId(), key.id(), key.operation(), key.fingerprint(), JSON.writeValueAsString(result));
            return result;
        });
    }

    static CommandKey commandKey(String projectId, String commandId, String operation, Object input) {
        checkCommandId(commandId);
        return new CommandKey(projectId, commandId, operation, fingerprint(input));
    }

    private static void checkCommandId(String commandId) {
        requireText(commandId, "Command ID is required");
        if (commandId.length() > 200) {
            throw KernelProblem.invalid("Command ID is too long");
        }
    }

    static <T> T replay(Connection connection, CommandKey key, Class<T> resultType) throws SQLException {
        var existing = one(connection, """
            SELECT operation, fingerprint, result FROM commands WHERE project_id = ? AND id = ?
            """, row -> new SavedCommand(row.getString(1), row.getString(2), row.getString(3)), key.projectId(), key.id());
        if (existing == null) {
            return null;
        }
        if (!key.operation().equals(existing.operation()) || !key.fingerprint().equals(existing.fingerprint())) {
            throw KernelProblem.conflict("command_id_conflict", "Command ID already used with different content");
        }
        if ("null".equals(existing.result())) throw KernelProblem.missing("Deleted command result");
        return JSON.readValue(existing.result(), resultType);
    }

    KernelDatabase database() {
        if (storage == null) {
            throw KernelProblem.unavailable("Kernel storage is not configured", null);
        }
        return storage;
    }

    static Project project(Connection connection, String id) throws SQLException {
        var project = one(connection, "SELECT content FROM active_projects WHERE id = ?", row -> read(row, Project.class), id);
        if (project == null) {
            throw KernelProblem.missing("Project");
        }
        return project;
    }

    private static void insertProject(Connection connection, Project project, Graph graph) throws SQLException {
        execute(connection, "INSERT INTO projects (id, kind, directory, content) VALUES (?, ?, ?, ?)",
            project.id(), project.kind(), project.directory(), JSON.writeValueAsString(project));
        insertGraph(connection, project.id(), graph);
        appendEvent(connection, project.id(), "project.opened", project);
    }

    static Graph graph(Connection connection, String projectId) throws SQLException {
        var graph = one(connection, """
            SELECT g.content FROM graphs g JOIN active_projects p ON p.id=g.project_id
            WHERE g.project_id=? ORDER BY g.revision DESC LIMIT 1
            """, row -> read(row, Graph.class), projectId);
        if (graph == null) throw KernelProblem.missing("Project");
        return graph;
    }

    public Graph runGraph(String projectId, String runId) {
        return database().read(connection -> {
            project(connection, projectId);
            if (runId != null) {
                run(connection, projectId, runId);
            }
            return graphForRun(connection, projectId, runId);
        });
    }

    ComparisonModels.BudgetRequirement comparisonBudget(String projectId, String runId) {
        return database().read(connection -> ComparisonStore.requiredBudget(connection, projectId, runId));
    }

    boolean canUsePresetReferences(String projectId, Graph graph, String agentId) {
        return database().read(c -> canUsePresetReferences(c, project(c, projectId), graph, agentId));
    }

    boolean canUsePresetReferences(Connection c, Project project, Graph graph, String agentId) throws SQLException {
        return unresolvedPresetReferences(project, graph, agentId).isEmpty() && canUseTemplateReferences(c, project, graph, agentId);
    }

    private boolean canUseTemplateReferences(Connection connection, Project project, Graph graph, String agentId)
            throws SQLException {
        if (!AgentTemplateLibrary.isCopy(connection, project.id(), agentId)) return true;
        return graph.agents().stream().filter(agent -> agentId.equals(agent.path("id").stringValue()))
            .map(PresetLibrary::agentFromGraph).map(PresetLibrary::portableAgent)
            .allMatch(agent -> AgentTemplateLibrary.unresolved(project, agent, presetAccess).isEmpty());
    }

    static Graph graphForRun(Connection connection, String projectId, String runId) throws SQLException {
        var pinned = ComparisonStore.pinnedGraph(connection, projectId, runId);
        return pinned == null ? graph(connection, projectId) : pinned;
    }

    private static void insertGraph(Connection connection, String projectId, Graph graph) throws SQLException {
        execute(connection, "INSERT INTO graphs (project_id, revision, content) VALUES (?, ?, ?)",
            projectId, graph.revision(), JSON.writeValueAsString(graph));
    }

    private static Graph validatedGraph(SaveGraph input, long revision) {
        if (input.agents() == null || input.links() == null) {
            throw KernelProblem.invalid("Graph agents and links are required");
        }
        var agentIds = new HashSet<String>();
        for (var agent : input.agents()) {
            requireObject(agent, "Agent must be an object");
            String agentId = agent.path("id").stringValue(null);
            requireText(agentId, "Agent ID is required");
            requireText(agent.path("name").stringValue(null), "Agent name is required");
            if (!agentIds.add(agentId)) {
                throw KernelProblem.invalid("Agent IDs must be unique in a graph");
            }
            if (agent.has("x") || agent.has("y") || agent.has("position")) {
                throw KernelProblem.invalid("Agent coordinates belong to graph layout");
            }
        }
        if (input.entryAgentId() != null && !agentIds.contains(input.entryAgentId())) {
            throw KernelProblem.invalid("Entry agent must belong to the graph");
        }
        for (var link : input.links()) {
            requireObject(link, "Link must be an object");
            if (!agentIds.contains(link.path("fromAgentId").stringValue(null))
                || !agentIds.contains(link.path("toAgentId").stringValue(null))) {
                throw KernelProblem.invalid("Link endpoints must belong to the graph");
            }
        }
        return new Graph(revision, input.entryAgentId(), List.copyOf(input.agents()), List.copyOf(input.links()));
    }

    static Run run(Connection connection, String projectId, String runId) throws SQLException {
        var result = one(connection, """
            SELECT s.content FROM runs s JOIN active_projects p ON p.id=s.project_id
            WHERE s.project_id=? AND s.id=?
            """, row -> read(row, Run.class), projectId, runId);
        if (result == null) {
            throw KernelProblem.missing("Run");
        }
        return result;
    }

    static Session session(Connection connection, String projectId, String sessionId) throws SQLException {
        var result = one(connection, """
            SELECT s.content FROM sessions s JOIN active_projects p ON p.id=s.project_id
            WHERE s.project_id=? AND s.id=?
            """, row -> read(row, Session.class), projectId, sessionId);
        if (result == null) {
            throw KernelProblem.missing("Session");
        }
        return result;
    }

    static void insertSession(Connection connection, String projectId, Session session) throws SQLException {
        execute(connection, "INSERT INTO sessions (project_id, id, run_id, content) VALUES (?, ?, ?, ?)",
            projectId, session.id(), session.runId(), JSON.writeValueAsString(session));
        for (String material : ComparisonStore.initialContext(connection, projectId, session.runId())) {
            insertMessage(connection, projectId, session.id(), "user", material);
        }
    }

    static void appendEvent(Connection connection, String projectId, String type, Object content)
        throws SQLException {
        execute(connection, "INSERT INTO events (project_id, type, content) VALUES (?, ?, ?)",
            projectId, type, JSON.writeValueAsString(content));
    }

    private static long eventPosition(Connection connection, String projectId, String after) throws SQLException {
        if (after == null || after.equals(cursor(projectId, 0))) {
            return 0;
        }
        String prefix = projectId + ":";
        if (after.startsWith(prefix)) {
            try {
                long position = Long.parseLong(after.substring(prefix.length()));
                var present = one(connection, "SELECT sequence FROM events WHERE project_id = ? AND sequence = ?",
                    row -> row.getLong(1), projectId, position);
                if (present != null && after.equals(cursor(projectId, position))) {
                    return position;
                }
            } catch (NumberFormatException ignored) {
                // Invalid and expired cursors use the same snapshot recovery path.
            }
        }
        throw new KernelProblem(HttpStatus.GONE, "cursor_unavailable", "Event cursor unavailable");
    }

    static String cursor(String projectId, long sequence) {
        return projectId + ":" + sequence;
    }

    static String fingerprint(Object value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(JSON.writeValueAsString(value).getBytes(UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static <T> T read(ResultSet row, Class<T> type) throws SQLException {
        return JSON.readValue(row.getString(1), type);
    }

    private static void requireAgent(Graph graph, String agentId) {
        if (graph.agents().stream().noneMatch(agent -> agent.path("id").stringValue().equals(agentId))) {
            throw KernelProblem.missing("Agent");
        }
    }

    static void requireText(String value, String message) {
        if (value == null || value.isBlank()) {
            throw KernelProblem.invalid(message);
        }
    }

    private static void requireObject(JsonNode value, String message) {
        if (value == null || !value.isObject()) {
            throw KernelProblem.invalid(message);
        }
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    @FunctionalInterface
    interface Command<T> {
        T run(Connection connection, Project project) throws SQLException;
    }

    private record RunState(Project project, Graph graph, Run recorded) {}
    record CommandKey(String projectId, String id, String operation, String fingerprint) {}
    private record SavedCommand(String operation, String fingerprint, String result) {}
    private record SessionMessage(String sessionId, AppendMessage message) {}
    private record PositionCommand(String agentId, SavePosition position) {}
    private record RunSession(String runId, OpenSession session) {}
}
