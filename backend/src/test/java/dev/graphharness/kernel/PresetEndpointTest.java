package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "harness.api.token=test-token")
class PresetEndpointTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir static Path data;
    @LocalServerPort int port;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("HARNESS_KERNEL_DB_FILE", () -> data.resolve("presets.sqlite").toString());
        registry.add("HARNESS_PRESET_CONNECTION_GRANTS_FILE", () -> data.resolve("preset-connections.json").toString());
    }

    @Test
    void exposesVersionedLibraryOverAuthenticatedLocalApi() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            assertThat(send(client, "GET", "/presets", null, false).statusCode()).isEqualTo(401);
            var command = """
                {"commandId":"copy-artel","name":"My team","sourcePreset":{"presetId":"artel","version":1}}
                """;
            var created = send(client, "POST", "/presets", command, true);
            assertThat(created.statusCode()).isEqualTo(200);
            var key = JSON.readTree(created.body()).path("id").stringValue();
            assertThat(key).isNotBlank();
            var replay = send(client, "POST", "/presets", command, true);
            assertThat(replay.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(replay.body()).path("id").stringValue()).isEqualTo(key);
            var conflict = send(client, "POST", "/presets", command.replace("My team", "Changed content"), true);
            assertThat(conflict.statusCode()).isEqualTo(409);

            var renamed = send(client, "PATCH", "/presets/" + key, """
                {"name":"Current label"}
                """, true);
            assertThat(renamed.statusCode()).isEqualTo(200);
            var oldVersion = send(client, "GET", "/presets/" + key + "?version=1", null, true);
            assertThat(oldVersion.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(oldVersion.body()).path("name").stringValue()).isEqualTo("Current label");
            assertThat(JSON.readTree(oldVersion.body()).path("configuration").path("agents").size()).isEqualTo(2);
            assertThat(send(client, "GET", "/presets/" + key + "?version=2", null, true).statusCode()).isEqualTo(404);
        }
    }

    @Test
    void previewsThenAppliesAConfirmedRevisionThroughHttp() throws Exception {
        var repository = Files.createDirectory(data.resolve("preview-repo"));
        var git = new ProcessBuilder("git", "-c", "init.templateDir=", "init", "--quiet", repository.toString())
            .redirectErrorStream(true).start();
        assertThat(git.waitFor()).isZero();

        try (var client = HttpClient.newHttpClient()) {
            var opened = send(client, "POST", "/projects",
                JSON.writeValueAsString(JSON.createObjectNode().put("directory", repository.toString())), true);
            assertThat(opened.statusCode()).isEqualTo(200);
            var project = "/projects/" + JSON.readTree(opened.body()).path("id").stringValue();
            var preview = send(client, "POST", project + "/preset-preview", """
                {"presetId":"artel","version":1}
                """, true);
            assertThat(preview.statusCode()).isEqualTo(200);
            var plan = JSON.readTree(preview.body());
            assertThat(plan.path("before").path("revision").longValue()).isZero();
            assertThat(plan.path("after").path("agents").size()).isEqualTo(2);

            var command = """
                {"commandId":"apply","selection":{"presetId":"artel","version":1},"expectedRevision":0,"confirmed":%s}
                """;
            assertThat(send(client, "POST", project + "/preset", command.formatted("false"), true).statusCode())
                .isEqualTo(400);
            var applied = send(client, "POST", project + "/preset", command.formatted("true"), true);
            assertThat(applied.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(applied.body())).isEqualTo(plan.path("after"));
            var snapshot = send(client, "GET", project + "/snapshot", null, true);
            assertThat(JSON.readTree(snapshot.body()).path("graph")).isEqualTo(plan.path("after"));
        }
    }

    @Test
    void resolvesLiveProjectResourcesAndDeniesForeignOrRemovedReferences() throws Exception {
        var owned = repository("owned");
        var foreign = repository("foreign");
        var skill = Files.createDirectories(owned.resolve(".agents/skills/check-form")).resolve("SKILL.md");
        Files.writeString(skill, "---\nname: check-form\ndescription: Check the form\n---\nReview the indicator.\n");
        try (var client = HttpClient.newHttpClient()) {
            var ownedId = open(client, owned);
            var foreignId = open(client, foreign);
            var added = sendApi(client, "POST", "/api/v1/llm/connections/openai", """
                {"label":"fixture-name","apiKey":"test-placeholder-never-used"}
                """, true);
            assertThat(added.statusCode()).isEqualTo(201);
            var connectionId = JSON.readTree(added.body()).path("id").stringValue();
            assertThat(connectionId).isNotBlank().isNotEqualTo("fixture-name");
            Files.writeString(data.resolve("preset-connections.json"),
                JSON.writeValueAsString(java.util.Map.of(ownedId, java.util.List.of(connectionId))));
            var created = send(client, "POST", "/presets", """
                {"name":"Portable references","configuration":{"entryAgentId":"entry","agents":[
                  {"id":"entry","name":"Entry","route":{"connectionId":"%s","model":"test"},
                    "skillRefs":["check-form"],"permissions":["file_read"]}],"links":[]}}
                """.formatted(connectionId), true);
            assertThat(created.statusCode()).isEqualTo(200);
            var selection = """
                {"presetId":"%s","version":1}
                """.formatted(JSON.readTree(created.body()).path("id").stringValue());
            assertThat(unresolved(client, ownedId, selection)).isZero();
            assertThat(unresolved(client, foreignId, selection)).isEqualTo(2);

            Files.writeString(data.resolve("preset-connections.json"),
                JSON.writeValueAsString(java.util.Map.of(ownedId, java.util.List.of("fixture-name"))));
            assertThat(unresolved(client, ownedId, selection)).isEqualTo(1);
            Files.writeString(data.resolve("preset-connections.json"),
                JSON.writeValueAsString(java.util.Map.of(ownedId, java.util.List.of(connectionId))) + " {}");
            assertThat(unresolved(client, ownedId, selection)).isEqualTo(1);
            Files.writeString(data.resolve("preset-connections.json"),
                JSON.writeValueAsString(java.util.Map.of(ownedId, java.util.List.of(connectionId))));
            assertThat(unresolved(client, ownedId, selection)).isZero();

            var project = "/projects/" + ownedId;
            var application = JSON.createObjectNode().put("commandId", "apply-live").put("expectedRevision", 0)
                .put("confirmed", true).set("selection", JSON.readTree(selection));
            assertThat(send(client, "POST", project + "/preset", JSON.writeValueAsString(application), true).statusCode())
                .isEqualTo(200);
            var started = send(client, "POST", project + "/runs", """
                {"commandId":"start-owned","goal":"Check ownership"}
                """, true);
            assertThat(started.statusCode()).isEqualTo(201);
            var session = JSON.readTree(started.body()).path("entrySessionId").stringValue();

            var deleted = sendApi(client, "DELETE", "/api/v1/llm/connections/" + connectionId, null, true);
            assertThat(deleted.statusCode()).isEqualTo(204);
            var turn = send(client, "POST", project + "/sessions/" + session + "/turns", """
                {"commandId":"after-revoke","text":"Check scope"}
                """, true);
            assertThat(turn.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(turn.body()).path("state").stringValue()).isEqualTo("permission_denied");
            assertThat(unresolved(client, ownedId, selection)).isEqualTo(1);
            Files.writeString(skill, "---\nname: wrong-name\ndescription: Check the form\n---\n");
            assertThat(unresolved(client, ownedId, selection)).isEqualTo(2);
            Files.delete(skill);
            assertThat(unresolved(client, ownedId, selection)).isEqualTo(2);
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void deniesProjectSkillAfterReplacingItsRegisteredRootWithAnAlias() throws Exception {
        var repository = repository("registered-root");
        var foreign = repository("foreign-root");
        var skill = Files.createDirectories(foreign.resolve(".agents/skills/check-form")).resolve("SKILL.md");
        Files.writeString(skill, "---\nname: check-form\ndescription: Check the form\n---\n");
        try (var client = HttpClient.newHttpClient()) {
            var id = open(client, repository);
            var created = send(client, "POST", "/presets", """
                {"name":"Linked skill","configuration":{"entryAgentId":"entry","agents":[
                  {"id":"entry","name":"Entry","skillRefs":["check-form"]}],"links":[]}}
                """, true);
            assertThat(created.statusCode()).isEqualTo(200);
            var selection = """
                {"presetId":"%s","version":1}
                """.formatted(JSON.readTree(created.body()).path("id").stringValue());
            assertThat(unresolved(client, id, selection)).isEqualTo(1);
            Files.move(repository, repository.resolveSibling("original-root"));
            Files.createSymbolicLink(repository, foreign);
            assertThat(unresolved(client, id, selection)).isEqualTo(1);
        }
    }

    private static Path repository(String name) throws Exception {
        var repository = Files.createDirectory(data.resolve(name));
        var git = new ProcessBuilder("git", "-c", "init.templateDir=", "init", "--quiet", repository.toString())
            .redirectErrorStream(true).start();
        assertThat(git.waitFor()).isZero();
        var commit = new ProcessBuilder("git", "-C", repository.toString(), "-c", "user.name=Fixture",
            "-c", "user.email=fixture@example.invalid", "-c", "commit.gpgsign=false", "commit", "--allow-empty",
            "--quiet", "-m", "seed").redirectErrorStream(true).start();
        assertThat(commit.waitFor()).isZero();
        return repository;
    }

    private String open(HttpClient client, Path repository) throws Exception {
        var response = send(client, "POST", "/projects",
            JSON.writeValueAsString(JSON.createObjectNode().put("directory", repository.toString())), true);
        assertThat(response.statusCode()).isEqualTo(200);
        return JSON.readTree(response.body()).path("id").stringValue();
    }

    private int unresolved(HttpClient client, String projectId, String selection) throws Exception {
        var response = send(client, "POST", "/projects/" + projectId + "/preset-preview", selection, true);
        assertThat(response.statusCode()).isEqualTo(200);
        return JSON.readTree(response.body()).path("unresolved").size();
    }

    private HttpResponse<String> send(HttpClient client, String method, String path, String body, boolean authenticated)
            throws Exception {
        return sendApi(client, method, "/api/v1/kernel" + path, body, authenticated);
    }

    private HttpResponse<String> sendApi(HttpClient client, String method, String path, String body, boolean authenticated)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (authenticated) {
            request.header("Authorization", "Bearer test-token");
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
