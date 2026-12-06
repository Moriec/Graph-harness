package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.list;
import static dev.graphharness.kernel.KernelDatabase.one;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;

final class AgentTemplateLibrary {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    record Template(String id, long version, PresetModels.Agent configuration) {}
    record Edit(Long expectedVersion, PresetModels.Agent configuration) {}
    record Selection(String templateId, Long version) {}
    record Add(String commandId, String templateId, Long version, Long expectedRevision) {}
    record Preview(List<Resource> unresolved) {}
    record Resource(String type, String key) {}

    private AgentTemplateLibrary() {}

    static List<Template> all(Connection connection) throws SQLException {
        return list(connection, "SELECT id, version, configuration FROM agent_templates ORDER BY rowid",
            AgentTemplateLibrary::read);
    }

    static Template create(Connection connection, PresetModels.Agent input) throws SQLException {
        return insert(connection, UUID.randomUUID().toString(), input);
    }

    static Template insert(Connection connection, String id, PresetModels.Agent input) throws SQLException {
        var template = new Template(id, 1, configuration(input));
        execute(connection, "INSERT INTO agent_templates VALUES (?, ?, ?)", template.id(), template.version(),
            JSON.writeValueAsString(template.configuration()));
        return template;
    }

    static Template edit(Connection connection, String id, Edit input) throws SQLException {
        var current = selected(connection, id, input.expectedVersion());
        var updated = new Template(id, Math.addExact(current.version(), 1), configuration(input.configuration()));
        execute(connection, "UPDATE agent_templates SET version=?, configuration=? WHERE id=?", updated.version(),
            JSON.writeValueAsString(updated.configuration()), id);
        return updated;
    }

    static void remove(Connection connection, String id, Long version) throws SQLException {
        selected(connection, id, version);
        execute(connection, "DELETE FROM agent_templates WHERE id=?", id);
    }

    static Template selected(Connection connection, String id, Long version) throws SQLException {
        if (id == null || id.isBlank() || version == null || version < 1) {
            throw KernelProblem.invalid("An agent template and its version are required");
        }
        var template = one(connection, "SELECT id, version, configuration FROM agent_templates WHERE id=?",
            AgentTemplateLibrary::read, id);
        if (template == null) throw KernelProblem.missing("Agent template");
        if (template.version() != version) {
            throw KernelProblem.conflict("agent_template_version_conflict", "Agent template version has changed");
        }
        return template;
    }

    static void recordCopy(Connection connection, String projectId, String agentId) throws SQLException {
        execute(connection, "INSERT INTO agent_template_copies VALUES (?, ?)", projectId, agentId);
    }

    static boolean isCopy(Connection connection, String projectId, String agentId) throws SQLException {
        return one(connection, "SELECT 1 FROM agent_template_copies WHERE project_id=? AND agent_id=?",
            row -> true, projectId, agentId) != null;
    }

    static List<Resource> unresolved(KernelModels.Project project, PresetModels.Agent agent,
                                                   PresetReferenceAccess access) {
        var references = new ArrayList<Resource>();
        if (agent.route() != null) {
            var route = agent.route();
            var connection = new PresetModels.Reference(agent.id(), "connection", route.connectionId());
            if (!access.canUse(project, connection)) {
                references.add(new Resource("connection", connection.key()));
            } else if (!access.hasModel(route.connectionId(), route.model())) {
                references.add(new Resource("model", route.model()));
            }
        }
        agent.skillRefs().stream().map(key -> new PresetModels.Reference(agent.id(), "skill", key))
            .filter(reference -> !access.canUse(project, reference))
            .map(reference -> new Resource(reference.type(), reference.key())).forEach(references::add);
        agent.mcpRefs().stream().map(key -> new PresetModels.Reference(agent.id(), "mcp", key))
            .filter(reference -> !access.canUse(project, reference))
            .map(reference -> new Resource(reference.type(), reference.key())).forEach(references::add);
        if ("repository".equals(project.kind())) {
            agent.permissions().stream().filter(key -> key.startsWith("personal_"))
                .map(key -> new Resource("permission", key)).forEach(references::add);
        }
        return List.copyOf(references);
    }

    private static PresetModels.Agent configuration(PresetModels.Agent input) {
        if (input == null || input.name() == null || input.name().isBlank() || input.name().strip().length() > 200) {
            throw KernelProblem.invalid("Agent template name must contain 1 to 200 characters");
        }
        return PresetLibrary.portableAgent(new PresetModels.Agent(null, input.name().strip(), input.description(),
            input.instructions(), input.route(), input.skillRefs(), input.mcpRefs(), input.permissions(),
            input.fileRoots(), input.taskLimit()));
    }

    static Template read(ResultSet row) throws SQLException {
        return new Template(row.getString("id"), row.getLong("version"),
            JSON.readValue(row.getString("configuration"), PresetModels.Agent.class));
    }
}
