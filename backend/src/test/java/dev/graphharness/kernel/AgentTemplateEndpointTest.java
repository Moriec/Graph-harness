package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "harness.api.token=test-token")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AgentTemplateEndpointTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String KERNEL = "/api/v1/kernel";

    @TempDir static Path data;
    @LocalServerPort int port;
    private static Path first;
    private static Path second;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) throws Exception {
        first = repository("first");
        second = repository("second");
        var store = new KernelStore(data.resolve("templates.sqlite"));
        var projects = List.of(store.openProject(first.toString()).id(), store.openProject(second.toString()).id());
        Files.writeString(data.resolve("mcp.json"), JSON.writeValueAsString(Map.of("internal",
            Map.of("url", "http://127.0.0.1:8809/mcp", "projects", projects))));
        registry.add("HARNESS_KERNEL_DB_FILE", () -> data.resolve("templates.sqlite").toString());
        registry.add("HARNESS_PRESET_CONNECTION_GRANTS_FILE", () -> data.resolve("connections.json").toString());
        registry.add("HARNESS_MCP_CONFIG_FILE", () -> data.resolve("mcp.json").toString());
    }

    @Test
    void copiesPortableConfigurationIntoTwoProjectsAndChecksTargetAccessOnEachImport() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            assertThat(send(client, "GET", KERNEL + "/agent-templates", null, false).statusCode()).isEqualTo(401);
            var firstId = open(client, first);
            var secondId = open(client, second);
            var connection = expect(client, "POST", "/api/v1/llm/connections/openai", """
                {"label":"template-test","apiKey":"test-placeholder-never-used"}
                """, 201).path("id").stringValue();
            grants(connection, firstId);
            skill(first);
            var settings = JSON.readTree("""
                {"name":"Release reviewer","description":"Checks the release","instructions":"Read the work item.",
                 "route":{"connectionId":"%s","model":"gpt-6-luna","effort":"medium"},
                 "permissions":["read_goal","file_read"],"skillRefs":["review"],
                 "mcpRefs":["internal"],"fileRoots":["docs"],"taskLimit":2}
                """.formatted(connection));
            var template = expect(client, "POST", KERNEL + "/agent-templates", JSON.writeValueAsString(settings), 201);
            var id = template.path("id").stringValue();
            assertThat(template.path("version").longValue()).isEqualTo(1);
            assertThat(template.path("configuration").properties()).containsAll(settings.properties());

            var firstPath = KERNEL + "/projects/" + firstId + "/agent-template";
            var secondPath = KERNEL + "/projects/" + secondId + "/agent-template";
            var selection = """
                {"templateId":"%s","version":1}
                """.formatted(id);
            var firstCopy = """
                {"commandId":"copy-first","templateId":"%s","version":1,"expectedRevision":0}
                """.formatted(id);
            var secondCopy = firstCopy.replace("copy-first", "copy-second");
            var denied = expect(client, "POST", secondPath + "-preview", selection, 200);
            assertThat(denied.path("unresolved").valueStream().map(ref -> ref.path("type").stringValue()))
                .containsExactlyInAnyOrder("connection", "skill");
            assertThat(expect(client, "POST", secondPath, secondCopy, 409).path("code").stringValue())
                .isEqualTo("agent_template_reference_unresolved");
            assertThat(graph(client, secondId).path("revision").longValue()).isZero();

            var foreignMcp = expect(client, "POST", KERNEL + "/agent-templates",
                JSON.writeValueAsString(settings).replace("internal", "foreign-mcp"), 201);
            assertThat(expect(client, "POST", firstPath + "-preview",
                selection.replace(id, foreignMcp.path("id").stringValue()), 200).path("unresolved")
                .valueStream().map(ref -> ref.path("type").stringValue())).containsExactly("mcp");

            var firstGraph = expect(client, "POST", firstPath, firstCopy, 200);
            var firstAgent = firstGraph.path("agents").path(0);
            assertThat(firstAgent.properties()).containsAll(settings.properties());
            assertThat(firstAgent.path("id").stringValue()).isEqualTo(firstGraph.path("entryAgentId").stringValue());
            assertThat(expect(client, "POST", firstPath, firstCopy, 200)).isEqualTo(firstGraph);

            grants(connection, firstId, secondId);
            skill(second);
            var secondGraph = expect(client, "POST", secondPath, secondCopy, 200);
            var secondAgent = secondGraph.path("agents").path(0);
            assertThat(secondAgent.properties()).containsAll(settings.properties());
            assertThat(firstAgent.path("id").stringValue()).isNotEqualTo(secondAgent.path("id").stringValue());

            var update = JSON.createObjectNode().put("expectedVersion", 1);
            update.set("configuration", settings);
            var updated = expect(client, "PUT", KERNEL + "/agent-templates/" + id,
                JSON.writeValueAsString(update).replace("Release reviewer", "New name"), 200);
            assertThat(updated.path("version").longValue()).isEqualTo(2);
            assertThat(graph(client, firstId)).isEqualTo(firstGraph);
            assertThat(graph(client, secondId)).isEqualTo(secondGraph);
            assertThat(expect(client, "POST", firstPath, firstCopy.replace("copy-first", "late-copy")
                .replace("expectedRevision\":0", "expectedRevision\":1"), 409).path("code").stringValue())
                .isEqualTo("agent_template_version_conflict");

            var privateTemplate = expect(client, "POST", KERNEL + "/agent-templates", """
                {"name":"Private agent","permissions":["personal_calendar_read"]}
                """, 201);
            assertThat(expect(client, "POST", firstPath + "-preview",
                selection.replace(id, privateTemplate.path("id").stringValue()), 200).path("unresolved")
                .valueStream().map(ref -> ref.path("type").stringValue())).containsExactly("permission");

            grants(connection, secondId);
            assertThat(expect(client, "POST", firstPath, firstCopy, 200)).isEqualTo(firstGraph);
            assertThat(expect(client, "POST", firstPath + "-preview", selection.replace(":1", ":2"), 200)
                .path("unresolved").size()).isEqualTo(1);
            assertThat(expect(client, "POST", KERNEL + "/projects/" + firstId + "/runs", """
                {"commandId":"revoked","goal":"Verify revoked template access"}
                """, 409).path("code").stringValue()).isEqualTo("agent_template_reference_unresolved");
            var list = expect(client, "GET", KERNEL + "/agent-templates", null, 200);
            assertThat(list.valueStream().map(item -> item.path("id").stringValue())).contains(id);
            assertThat(send(client, "DELETE", KERNEL + "/agent-templates/" + id + "?version=1", null, true)
                .statusCode()).isEqualTo(409);
            assertThat(send(client, "DELETE", KERNEL + "/agent-templates/" + id + "?version=2", null, true)
                .statusCode()).isEqualTo(204);
            assertThat(expect(client, "POST", secondPath, secondCopy, 200)).isEqualTo(secondGraph);
            var reopened = new KernelStore(data.resolve("templates.sqlite"));
            assertThat(reopened.snapshot(firstId).graph().agents()).containsExactly(firstAgent);
            assertThat(reopened.snapshot(secondId).graph().agents()).containsExactly(secondAgent);
        }
    }

    @Test
    @Order(1)
    void builtinTeamsPinEditableLibraryTemplatesWithThePersonalModelAndRoleEffort() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var unbound = expect(client, "GET", KERNEL + "/agent-templates", null, 200);
            assertThat(unbound.size()).as("preconfigured role templates").isGreaterThanOrEqualTo(7);
            assertThat(unbound.valueStream()).allSatisfy(item -> java.util.UUID.fromString(item.path("id").stringValue()));
            assertThat(unbound.valueStream().map(item -> item.path("configuration").path("name").asString()))
                .doesNotHaveDuplicates();
            assertThat(unbound.valueStream()).allMatch(item -> item.path("configuration").path("route").isNull());
            var connection = expect(client, "POST", "/api/v1/llm/connections/openai", """
                {"label":"seed-route","apiKey":"test-placeholder-never-used"}
                """, 201).path("id").stringValue();
            var personal = expect(client, "POST", KERNEL + "/personal", null, 200).path("id").stringValue();
            var personalGraph = graph(client, personal);
            var entry = personalGraph.path("entryAgentId").stringValue();
            expect(client, "PUT", KERNEL + "/projects/" + personal + "/graph", """
                {"commandId":"set-personal-model","expectedRevision":1,"entryAgentId":"%s",
                 "agents":[{"id":"%s","name":"Owner","route":{"connectionId":"%s","model":"gpt-5.4"}}],"links":[]}
                """.formatted(entry, entry, connection), 200);

            var templates = expect(client, "GET", KERNEL + "/agent-templates", null, 200);
            var presets = expect(client, "GET", KERNEL + "/presets", null, 200);
            for (var preset : presets) {
                if (!preset.path("builtIn").booleanValue()) continue;
                for (var agent : preset.path("configuration").path("agents")) {
                    var source = agent.path("sourceTemplate");
                    assertThat(source.path("templateId").asString("")).as("template for %s", agent).isNotBlank();
                    var template = templates.valueStream().filter(item -> item.path("id").equals(source.path("templateId")))
                        .findFirst().orElseThrow();
                    assertThat(template.path("version")).isEqualTo(source.path("version"));
                    assertThat(template.path("configuration").path("instructions")).isEqualTo(agent.path("instructions"));
                    assertThat(agent.path("route")).isEqualTo(template.path("configuration").path("route"));
                    assertThat(agent.path("route").path("connectionId").stringValue()).isEqualTo(connection);
                    assertThat(agent.path("route").path("model").stringValue()).isEqualTo("gpt-5.4");
                    assertThat(agent.path("route").path("effort").stringValue()).isIn("low", "medium", "high");
                }
            }
            var fix = expect(client, "GET", KERNEL + "/presets/quick-fix", null, 200);
            var agents = fix.path("configuration").path("agents");
            var first = agents.path(0);
            assertThat(first.path("route").path("effort")).isNotEqualTo(agents.path(1).path("route").path("effort"));
            var source = first.path("sourceTemplate");
            var edit = JSON.createObjectNode().put("expectedVersion", source.path("version").longValue());
            edit.set("configuration", JSON.createObjectNode().put("name", "My developer"));
            expect(client, "PUT", KERNEL + "/agent-templates/" + source.path("templateId").stringValue(), edit.toString(), 200);
            var updated = expect(client, "GET", KERNEL + "/presets/quick-fix", null, 200);
            assertThat(updated.path("version").longValue()).isGreaterThan(fix.path("version").longValue());
            assertThat(updated.path("configuration").path("agents").path(0).path("name").stringValue()).isEqualTo("My developer");
            assertThat(expect(client, "GET", KERNEL + "/presets/quick-fix?version=" + fix.path("version").longValue(), null, 200))
                .isEqualTo(fix);
        }
    }

    private static Path repository(String name) throws Exception {
        var path = Files.createDirectory(data.resolve(name));
        var git = new ProcessBuilder("git", "-c", "init.templateDir=", "init", "--quiet", path.toString())
            .redirectErrorStream(true).start();
        assertThat(git.waitFor()).isZero();
        var commit = new ProcessBuilder("git", "-C", path.toString(), "-c", "user.name=Harness Test",
            "-c", "user.email=harness@example.test", "commit", "--allow-empty", "--quiet", "-m", "fixture")
            .redirectErrorStream(true).start();
        assertThat(commit.waitFor()).isZero();
        return path;
    }

    private static void skill(Path repository) throws Exception {
        var folder = Files.createDirectories(repository.resolve(".agents/skills/review"));
        Files.writeString(folder.resolve("SKILL.md"), "---\nname: review\ndescription: Check work\n---\nCheck it.");
    }

    private static void grants(String connection, String... ids) throws Exception {
        var grants = JSON.createObjectNode();
        for (String id : ids) grants.putArray(id).add(connection);
        Files.writeString(data.resolve("connections.json"), JSON.writeValueAsString(grants));
    }

    private String open(HttpClient client, Path path) throws Exception {
        return expect(client, "POST", KERNEL + "/projects",
            JSON.writeValueAsString(Map.of("directory", path.toString())), 200).path("id").stringValue();
    }

    private JsonNode graph(HttpClient client, String id) throws Exception {
        return expect(client, "GET", KERNEL + "/projects/" + id + "/snapshot", null, 200).path("graph");
    }

    private JsonNode expect(HttpClient client, String method, String path, String body, int status) throws Exception {
        var response = send(client, method, path, body, true);
        assertThat(response.statusCode()).as("%s %s: %s", method, path, response.body()).isEqualTo(status);
        return JSON.readTree(response.body());
    }

    private HttpResponse<String> send(HttpClient client, String method, String path, String body, boolean auth) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (auth) builder.header("Authorization", "Bearer test-token");
        if (body != null) builder.header("Content-Type", "application/json");
        return client.send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
