package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.list;
import static dev.graphharness.kernel.KernelDatabase.one;

import dev.graphharness.llm.LlmSettings;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

final class BuiltinAgentTemplates {
    private static final String PENDING = """
        SELECT s.template_id, s.effort, t.version FROM builtin_preset_members s JOIN agent_templates t ON t.id=s.template_id
        WHERE t.version=s.route_seed_version AND json_extract(t.configuration, '$.route') IS NULL
        """;

    private BuiltinAgentTemplates() {}

    static void install(Connection connection) throws SQLException {
        for (var preset : PresetLibrary.listCurrent(connection)) {
            if (!preset.builtIn()) continue;
            // Version 1 is the immutable distribution definition, even when the owner has edited this preset.
            var original = PresetLibrary.get(connection, preset.id(), 1L);
            for (var agent : original.configuration().agents()) {
                var key = "graph-harness/template/" + preset.id() + "/" + agent.id();
                var templateId = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
                // Keep the two developer templates distinguishable in the library.
                var configuration = "quick-fix".equals(preset.id()) && "developer".equals(agent.id())
                    ? new PresetModels.Agent(null, "Разработчик исправлений", agent.description(), agent.instructions(),
                        agent.route(), agent.skillRefs(), agent.mcpRefs(), agent.permissions(), agent.fileRoots(), agent.taskLimit())
                    : agent;
                AgentTemplateLibrary.insert(connection, templateId, configuration);
                execute(connection, "INSERT INTO builtin_preset_members (preset_id,agent_id,template_id,effort) VALUES (?, ?, ?, ?)",
                    preset.id(), agent.id(), templateId, preferredEffort(agent.id()));
            }
            if (preset.version() == 1) {
                execute(connection, "INSERT INTO builtin_preset_heads VALUES (?, ?)", preset.id(), preset.version());
            }
        }
        compose(connection);
    }

    static void upgradeRolePermissions(Connection connection) throws SQLException {
        for (var preset : PresetLibrary.listCurrent(connection)) {
            if (!preset.builtIn()) continue;
            var original = PresetLibrary.get(connection, preset.id(), 1L).configuration();
            var members = members(connection, preset.id());
            for (var seed : original.agents()) {
                var template = members.get(seed.id());
                if (template == null) continue;
                var agent = template.configuration();
                // A custom permission set is an owner's decision, even if other fields still match the seed.
                if (!Set.copyOf(agent.permissions()).equals(Set.copyOf(seed.permissions()))) continue;
                var permissions = new LinkedHashSet<>(agent.permissions());
                if (!permissions.addAll(requiredPermissions(preset.id(), seed.id()))) continue;
                var updated = AgentTemplateLibrary.edit(connection, template.id(), new AgentTemplateLibrary.Edit(
                    template.version(), new PresetModels.Agent(null, agent.name(), agent.description(), agent.instructions(),
                    agent.route(), agent.skillRefs(), agent.mcpRefs(), List.copyOf(permissions), agent.fileRoots(), agent.taskLimit())));
                // Permission migration must not cancel pending first-time route configuration.
                execute(connection, """
                    UPDATE builtin_preset_members SET route_seed_version=? WHERE template_id=? AND route_seed_version=?
                    """, updated.version(), template.id(), template.version());
            }
        }
        compose(connection);
    }

    private static List<String> requiredPermissions(String presetId, String roleId) {
        return switch (presetId + "/" + roleId) {
            case "specialists/dispatcher" -> List.of("read_goal");
            case "artel/agent-a", "artel/agent-b" -> List.of("read_goal", "file_read", "file_tree", "file_edit", "run_command");
            case "specialists/developer", "quick-fix/developer", "documentation/writer" ->
                List.of("read_goal", "file_read", "file_tree", "file_edit");
            case "specialists/tester", "specialists/designer", "quick-fix/verifier", "diagnosis/investigator",
                 "diagnosis/diagnostician", "diagnosis/reviewer", "documentation/editor" ->
                List.of("read_goal", "file_read", "file_tree");
            default -> List.of();
        };
    }

    static boolean hasUnconfiguredSeeds(Connection connection) throws SQLException {
        return one(connection, PENDING + " LIMIT 1", row -> true) != null;
    }

    static void configureRoutes(Connection connection, LlmSettings llm) throws SQLException {
        var personalId = one(connection, "SELECT id FROM projects WHERE kind = 'personal'", row -> row.getString(1));
        String account = null;
        String model = null;
        if (personalId != null) {
            var graph = KernelStore.graph(connection, personalId);
            var entry = graph.agents().stream().filter(agent -> agent.path("id").asString("").equals(graph.entryAgentId()))
                .findFirst();
            if (entry.isPresent()) {
                var route = entry.get().path("route");
                account = route.path("connectionId").asString("");
                model = route.path("model").asString("");
            }
        }
        var available = llm.templateModel(account, model);
        if (available == null) return;
        var pending = list(connection, PENDING, row -> new Pending(row.getString(1), row.getString(2), row.getLong(3)));
        for (var seed : pending) {
            var template = AgentTemplateLibrary.selected(connection, seed.templateId(), seed.version());
            var route = new PresetModels.Route(available.connectionId(), available.model(), available.effort(seed.effort()));
            AgentTemplateLibrary.edit(connection, template.id(), new AgentTemplateLibrary.Edit(template.version(),
                template.configuration().copy(null, route, null)));
        }
        compose(connection);
    }

    private record Pending(String templateId, String effort, long version) {}

    private static String preferredEffort(String role) {
        return switch (role) {
            case "dispatcher" -> "low";
            case "diagnostician", "reviewer", "verifier", "tester" -> "high";
            default -> "medium";
        };
    }

    static void templateEdited(Connection connection, String id) throws SQLException {
        var preset = one(connection, "SELECT preset_id FROM builtin_preset_members WHERE template_id=?",
            row -> row.getString(1), id);
        if (preset != null) compose(connection, preset);
    }

    private static void compose(Connection connection) throws SQLException {
        compose(connection, null);
    }

    private static void compose(Connection connection, String presetId) throws SQLException {
        var managed = list(connection, "SELECT preset_id, version FROM builtin_preset_heads WHERE (? IS NULL OR preset_id=?)",
            row -> new PresetModels.Selection(row.getString(1), row.getLong(2)), presetId, presetId);
        for (var head : managed) {
            var current = PresetLibrary.get(connection, head.presetId(), null);
            if (current.version() != head.version()) continue;
            var members = members(connection, current.id());
            var config = current.configuration();
            var agents = new ArrayList<PresetModels.Agent>();
            for (var member : config.agents()) {
                var template = members.get(member.id());
                // A deleted template leaves the last published member available in this preset.
                agents.add(template == null ? member : template.configuration().copy(member.id(),
                    template.configuration().route(), new PresetModels.TemplateSource(template.id(), template.version())));
            }
            var next = PresetLibrary.save(connection, current.id(), new PresetModels.SaveVersion(current.version(),
                new PresetModels.Configuration(config.entryAgentId(), agents, config.links(), config.rules())));
            if (next.version() != current.version()) {
                execute(connection, "UPDATE builtin_preset_heads SET version=? WHERE preset_id=?", next.version(), next.id());
            }
        }
    }

    private static Map<String, AgentTemplateLibrary.Template> members(Connection connection, String presetId)
            throws SQLException {
        return list(connection, """
                SELECT s.agent_id, t.id, t.version, t.configuration FROM builtin_preset_members s
                JOIN agent_templates t ON t.id=s.template_id WHERE s.preset_id=?
                """, row -> new Member(row.getString("agent_id"), AgentTemplateLibrary.read(row)), presetId)
                .stream().collect(Collectors.toMap(Member::agentId, Member::template));
    }

    private record Member(String agentId, AgentTemplateLibrary.Template template) {}
}
