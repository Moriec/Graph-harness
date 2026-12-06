package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.list;
import static dev.graphharness.kernel.KernelDatabase.one;
import static dev.graphharness.kernel.PresetModels.*;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.json.JsonMapper;

final class PresetLibrary {
    private static final JsonMapper JSON = JsonMapper.builder()
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
    private static final Pattern REFERENCE = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}");
    private static final Configuration EMPTY = new Configuration(null, List.of(), List.of(), null);
    private static final String VERSION_QUERY = """
        SELECT p.id, p.name, p.builtin, v.version, v.configuration
        FROM graph_presets p JOIN graph_preset_versions v ON p.id = v.preset_id
        """;

    private PresetLibrary() {}

    static void seed(Connection connection) throws SQLException {
        var peers = List.of(
            agent("agent-a", "Агент А", "Возьми подходящую задачу с доски или предложи план коллегам."),
            agent("agent-b", "Агент Б", "Бери задачи с доски и консультируй коллег по запросу."));
        insert(connection, "artel", "Артель", true,
            new Configuration("agent-a", peers, List.of(link("agent-a", "agent-b"), link("agent-b", "agent-a")),
                new Rules(2, null, null, "round-robin", true, 2, true)));

        var specialists = List.of(
            agent("dispatcher", "Диспетчер", "Уточни цель и передай обращение подходящему исполнителю."),
            agent("developer", "Разработчик", "Подготовь проверяемый патч по цели и условиям задачи."),
            agent("tester", "Тестировщик", "Проверь обязательные условия и запиши воспроизводимый результат."),
            agent("designer", "Дизайнер", "Оцени работу пользовательского интерфейса и доступность."));
        var links = List.of(
            new Link("dispatcher", "developer", List.of("question", "handoff")),
            new Link("dispatcher", "tester", List.of("question", "handoff")),
            new Link("dispatcher", "designer", List.of("question", "handoff")),
            link("developer", "tester"), link("developer", "designer"), link("tester", "developer"),
            link("designer", "developer"));
        insert(connection, "specialists", "Команда специалистов", true,
            new Configuration("dispatcher", specialists, links, new Rules(3, null, null, "round-robin", true, 2, true)));
    }

    static void installPracticalTeams(Connection connection) throws SQLException {
        var developer = projectAgent("developer", "Разработчик",
            "Прочитай задачу и код, внеси минимальное исправление в рабочей копии. Передай проверяющему список изменений и способ проверить результат.", true);
        var verifier = projectAgent("verifier", "Проверяющий",
            "Сверь изменения с условиями задачи. Сообщи разработчику, что прошло проверку и какие случаи ещё требуют внимания.", false);
        installTeam(connection, "quick-fix", "Быстрое исправление", List.of(developer, verifier),
            List.of(link("developer", "verifier"), link("verifier", "developer")));

        var investigator = projectAgent("investigator", "Исследователь",
            "Собери наблюдения по проблеме, найди относящиеся к ней файлы и передай факты диагносту.", false);
        var diagnostician = projectAgent("diagnostician", "Диагност",
            "Предложи объяснение наблюдений и проверку, которая отличит его от альтернатив. Передай вывод рецензенту.", false);
        var reviewer = projectAgent("reviewer", "Рецензент",
            "Проверь объяснение по исходным данным. Верни исследователю итог с подтверждёнными фактами и открытыми вопросами.", false);
        installTeam(connection, "diagnosis", "Разбор проблемы", List.of(investigator, diagnostician, reviewer),
            List.of(link("investigator", "diagnostician"), link("diagnostician", "reviewer"), link("reviewer", "investigator")));

        var writer = projectAgent("writer", "Автор",
            "Подготовь документацию в рабочей копии. Сверяй команды и примеры с проектом и передай черновик редактору.", true);
        var editor = projectAgent("editor", "Редактор",
            "Проверь примеры, порядок шагов и понятность текста для нового читателя. Верни автору конкретные замечания.", false);
        installTeam(connection, "documentation", "Документация", List.of(writer, editor),
            List.of(link("writer", "editor"), link("editor", "writer")));
    }

    private static Agent projectAgent(String id, String name, String instructions, boolean canEdit) {
        var permissions = new ArrayList<>(List.of("list_peers", "send_message", "tasks", "review", "file_read", "file_tree"));
        if (canEdit) permissions.add("file_edit");
        return new Agent(id, name, null, instructions, null, List.of(), List.of(), permissions, List.of("."), 1);
    }

    private static void installTeam(Connection connection, String id, String name, List<Agent> agents,
                                    List<Link> links) throws SQLException {
        if (one(connection, "SELECT id FROM graph_presets WHERE id=?", row -> row.getString(1), id) == null) {
            insert(connection, id, name, true, new Configuration(agents.getFirst().id(), agents, links,
                new Rules(2, null, null, "round-robin", true, 1, true)));
        }
    }

    static List<Preset> listCurrent(Connection connection) throws SQLException {
        return list(connection, VERSION_QUERY + """
            WHERE v.version = (SELECT MAX(version) FROM graph_preset_versions WHERE preset_id = p.id)
            ORDER BY p.builtin DESC, p.name, p.id
            """, PresetLibrary::readPreset);
    }

    static Preset get(Connection connection, String id, Long version) throws SQLException {
        var preset = one(connection, VERSION_QUERY + """
            WHERE p.id = ? AND v.version = COALESCE(?, (
                SELECT MAX(version) FROM graph_preset_versions WHERE preset_id = p.id
            ))
            """, PresetLibrary::readPreset, id, version);
        if (preset == null) {
            throw KernelProblem.missing("Preset version");
        }
        return preset;
    }

    static Preset replayCreate(Connection connection, String commandId, String fingerprint) throws SQLException {
        var recorded = one(connection, """
            SELECT fingerprint, result FROM graph_preset_create_commands WHERE id = ?
            """, row -> new CreateCommand(row.getString("fingerprint"), row.getString("result")), commandId);
        if (recorded == null) {
            return null;
        }
        if (!recorded.fingerprint().equals(fingerprint)) {
            throw KernelProblem.conflict("command_id_conflict", "Command ID already used with different content");
        }
        return JSON.readValue(recorded.result(), Preset.class);
    }

    static void recordCreate(Connection connection, String commandId, String fingerprint, Preset preset) throws SQLException {
        execute(connection, """
            INSERT INTO graph_preset_create_commands (id, fingerprint, result) VALUES (?, ?, ?)
            """, commandId, fingerprint, JSON.writeValueAsString(preset));
    }

    private record CreateCommand(String fingerprint, String result) {}

    static Preset create(Connection connection, String name, Configuration configuration) throws SQLException {
        return insert(connection, UUID.randomUUID().toString(), name, false, configuration);
    }

    static Preset rename(Connection connection, String id, String name) throws SQLException {
        get(connection, id, null);
        execute(connection, "UPDATE graph_presets SET name = ? WHERE id = ?", requiredName(name), id);
        return get(connection, id, null);
    }

    static Preset save(Connection connection, String id, SaveVersion input) throws SQLException {
        var latest = get(connection, id, null);
        if (input.expectedVersion() == null || input.expectedVersion() != latest.version()) {
            throw KernelProblem.conflict("preset_version_conflict", "Preset version has changed");
        }
        var configuration = portable(input.configuration());
        if (latest.configuration().equals(configuration)) {
            return latest;
        }
        var next = new Preset(latest.id(), latest.name(), latest.builtIn(), latest.version() + 1, configuration);
        insertVersion(connection, next);
        return next;
    }

    static Configuration empty() {
        return EMPTY;
    }

    static Configuration fromGraph(KernelModels.Graph graph) {
        try {
            return portable(new Configuration(graph.entryAgentId(),
                graph.agents().stream().map(PresetLibrary::agentFromGraph).toList(),
                graph.links().stream().map(node -> JSON.treeToValue(node, Link.class)).toList(),
                graph.rules()));
        } catch (IllegalArgumentException | tools.jackson.core.JacksonException e) {
            throw KernelProblem.invalid("Project graph has invalid preset configuration");
        }
    }

    static List<Reference> references(KernelModels.Graph graph) {
        var references = new ArrayList<Reference>();
        for (var agent : fromGraph(graph).agents()) {
            if (agent.route() != null) {
                references.add(new Reference(agent.id(), "connection", agent.route().connectionId()));
            }
            agent.skillRefs().forEach(key -> references.add(new Reference(agent.id(), "skill", key)));
            agent.mcpRefs().forEach(key -> references.add(new Reference(agent.id(), "mcp", key)));
        }
        return List.copyOf(references);
    }

    private static Preset insert(Connection connection, String id, String name, boolean builtIn,
                                 Configuration configuration) throws SQLException {
        var preset = new Preset(id, requiredName(name), builtIn, 1, portable(configuration));
        execute(connection, "INSERT INTO graph_presets(id, name, builtin) VALUES (?, ?, ?)",
            id, preset.name(), builtIn ? 1 : 0);
        insertVersion(connection, preset);
        return preset;
    }

    private static void insertVersion(Connection connection, Preset preset) throws SQLException {
        execute(connection, """
            INSERT INTO graph_preset_versions(preset_id, version, configuration) VALUES (?, ?, ?)
            """, preset.id(), preset.version(), JSON.writeValueAsString(preset.configuration()));
    }

    private static Preset readPreset(ResultSet row) throws SQLException {
        return new Preset(row.getString("id"), row.getString("name"), row.getBoolean("builtin"),
            row.getLong("version"), JSON.readValue(row.getString("configuration"), Configuration.class));
    }

    private static String requiredName(String name) {
        if (name == null || name.isBlank() || name.strip().length() > 200) {
            throw KernelProblem.invalid("Preset name must contain 1 to 200 characters");
        }
        return name.strip();
    }

    private static Configuration portable(Configuration input) {
        if (input == null || input.agents() == null || input.links() == null
                || input.agents().stream().anyMatch(Objects::isNull) || input.links().stream().anyMatch(Objects::isNull)) {
            throw KernelProblem.invalid("Preset agents and links are required");
        }
        var agents = input.agents().stream().map(PresetLibrary::portableAgent).toList();
        var links = input.links().stream()
            .map(link -> new Link(link.fromAgentId(), link.toAgentId(), references(link.permissions()))).toList();
        var rules = input.rules();
        if (rules != null) {
            positive(rules.maxParallelTasks());
            positive(rules.maxRunTokens());
            positive(rules.maxToolCalls());
            positive(rules.votesToApprove());
        }
        return new Configuration(input.entryAgentId(), agents, links, rules);
    }

    static Agent agentFromGraph(JsonNode node) {
        if (node instanceof ObjectNode object && object.has("fileRoots") && object.path("fileRoots").isNull()) {
            var copy = object.deepCopy();
            copy.set("fileRoots", JSON.createArrayNode());
            return JSON.treeToValue(copy, Agent.class);
        }
        return JSON.treeToValue(node, Agent.class);
    }

    private static List<String> fileRoots(List<String> values) {
        if (values == null) {
            return null;
        }
        for (String root : values) {
            if (".".equals(root)) {
                continue;
            }
            if (root == null || root.indexOf('\0') >= 0 || root.contains("\\") || root.contains(":")
                    || Arrays.stream(root.split("/", -1)).anyMatch(name -> name.isBlank() || ".".equals(name)
                        || "..".equals(name) || ".git".equalsIgnoreCase(name))) {
                throw KernelProblem.invalid("File roots must be relative workspace paths");
            }
        }
        return List.copyOf(values);
    }

    static Agent portableAgent(Agent agent) {
        var route = agent.route();
        if (route != null) {
            reference(route.connectionId());
            if (route.model() == null || route.model().isBlank()) {
                throw KernelProblem.invalid("Preset model is required when a route is supplied");
            }
        }
        positive(agent.taskLimit());
        return new Agent(agent.id(), agent.name(), agent.description(), agent.instructions(), route,
            references(agent.skillRefs()), references(agent.mcpRefs()), references(agent.permissions()), fileRoots(agent.fileRoots()), agent.taskLimit(), agent.sourceTemplate());
    }

    private static List<String> references(List<String> values) {
        if (values == null) {
            return List.of();
        }
        values.forEach(PresetLibrary::reference);
        return List.copyOf(values);
    }

    private static void reference(String value) {
        if (value == null || !REFERENCE.matcher(value).matches()) {
            throw KernelProblem.invalid("Preset references must be logical identifiers");
        }
    }

    private static void positive(Integer value) {
        if (value != null && value <= 0) {
            throw KernelProblem.invalid("Preset limits must be positive");
        }
    }

    private static Agent agent(String id, String name, String instructions) {
        return new Agent(id, name, null, instructions, null, List.of(), List.of(),
            List.of("list_peers", "send_message", "tasks", "review"), null, 1);
    }

    private static Link link(String from, String to) {
        return new Link(from, to, List.of("question", "handoff", "task"));
    }
}
