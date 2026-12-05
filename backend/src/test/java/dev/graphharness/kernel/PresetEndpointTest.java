package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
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

    private HttpResponse<String> send(HttpClient client, String method, String path, String body, boolean authenticated)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/kernel" + path))
            .header("Content-Type", "application/json")
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (authenticated) {
            request.header("Authorization", "Bearer test-token");
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
