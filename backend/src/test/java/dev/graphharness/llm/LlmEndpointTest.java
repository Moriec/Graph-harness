package dev.graphharness.llm;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "harness.api.token=test-token")
class LlmEndpointTest {
    private final JsonMapper json = JsonMapper.builder().build();

    @LocalServerPort
    private int port;

    @Test
    void assignsIndependentConnectionsToRolesAndDoesNotExposeTheKey() throws Exception {
        var created = send("POST", "/connections/openai", """
            {"label":"Training project","apiKey":"sk-test-private-value"}
            """);
        assertThat(created.statusCode()).isEqualTo(201);
        assertThat(created.body()).doesNotContain("sk-test-private-value");
        String project = json.readTree(created.body()).path("id").stringValue();
        var developerId = UUID.randomUUID();
        var reviewerId = UUID.randomUUID();

        assertThat(send("PUT", "/roles/" + developerId, """
            {"name":"Developer","connectionId":"%s","model":"gpt-test"}
            """.formatted(project)).statusCode()).isEqualTo(200);
        assertThat(send("PUT", "/roles/" + reviewerId, """
            {"name":"Reviewer","connectionId":"chatgpt-plus","model":"gpt-plus-model"}
            """).statusCode()).isEqualTo(200);
        var settings = send("GET", "/settings", null);
        assertThat(settings.statusCode()).isEqualTo(200);
        assertThat(settings.body()).doesNotContain("sk-test-private-value");
        var roles = json.readTree(settings.body()).path("roles");
        assertThat(roles.findValuesAsString("connectionId")).contains(project, "chatgpt-plus");
        assertThat(roles.findValuesAsString("model")).contains("gpt-test", "gpt-plus-model");

        assertThat(send("DELETE", "/connections/" + project, null).statusCode()).isEqualTo(204);
        var updated = json.readTree(send("GET", "/settings", null).body()).path("roles");
        var developer = updated.valueStream().filter(role -> developerId.toString().equals(role.path("id").stringValue()))
            .findFirst().orElseThrow();
        assertThat(developer.path("name").stringValue()).isEqualTo("Developer");
        assertThat(developer.path("connectionId").isNull()).isTrue();
        assertThat(developer.path("model").isNull()).isTrue();
    }

    @Test
    void createsZaiConnectionAndListsGlmModelsWithoutExposingTheKey() throws Exception {
        var created = send("POST", "/connections/api-key", """
            {"provider":"ZAI","label":"GLM project","apiKey":"fixture.zai-secret"}
            """);

        assertThat(created.statusCode()).isEqualTo(201);
        assertThat(created.body()).doesNotContain("fixture.zai-secret");
        var connection = json.readTree(created.body());
        assertThat(connection.path("kind").stringValue()).isEqualTo("ZAI_API_KEY");
        String id = connection.path("id").stringValue();

        var models = send("GET", "/connections/" + id + "/models", null);
        assertThat(models.statusCode()).isEqualTo(200);
        assertThat(json.readTree(models.body()).findValuesAsString("id")).contains("glm-5.3", "glm-5.3-flash");
    }

    @Test
    void disconnectedPlusRouteDoesNotUseAnApiKeyAsFallback() throws Exception {
        var id = UUID.randomUUID();
        assertThat(send("PUT", "/roles/" + id, """
            {"name":"Analyst","connectionId":"chatgpt-plus","model":"gpt-plus-model"}
            """).statusCode()).isEqualTo(200);

        var response = send("POST", "/roles/" + id + "/respond", """
            {"prompt":"Hello"}
            """);

        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(json.readTree(response.body()).path("code").stringValue()).isEqualTo("chatgpt_sign_in_required");
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/llm" + path))
            .header("Authorization", "Bearer test-token").header("Content-Type", "application/json")
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
