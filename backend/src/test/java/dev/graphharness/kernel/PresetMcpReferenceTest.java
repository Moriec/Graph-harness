package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"harness.api.token=test-token", "HARNESS_PROVIDER_TURN_TOKEN=inference-test-token"})
class PresetMcpReferenceTest {
    @TempDir static Path data;
    @Autowired PresetReferenceAccess references;
    @Autowired KernelStore store;
    @LocalServerPort int port;

    @DynamicPropertySource
    static void ownerConfiguration(DynamicPropertyRegistry properties) throws IOException {
        var registry = Files.writeString(data.resolve("mcp.json"), """
            {"fixture":{"url":"http://127.0.0.1:8809/mcp","projects":["permitted-project"]}}
            """);
        properties.add("HARNESS_KERNEL_DB_FILE", () -> data.resolve("kernel.sqlite").toString());
        properties.add("HARNESS_MCP_CONFIG_FILE", registry::toString);
    }

    @Test
    void ownerOnlyApiListsProjectRegistrationsAndValidatesBeforeDiscovery() throws Exception {
        var project = store.openPersonal();
        var uri = URI.create("http://127.0.0.1:" + port + "/api/v1/kernel/projects/" + project.id() + "/mcp-servers");
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(uri).header("Authorization", "Bearer inference-test-token");
            assertThat(client.send(request.GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
            var invalid = HttpRequest.BodyPublishers.ofString("{\"id\":\"outside\",\"url\":\"http://example.invalid/mcp\"}");
            request.header("Content-Type", "application/json");
            assertThat(client.send(request.POST(invalid).build(), HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
            request.setHeader("Authorization", "Bearer test-token");
            var denied = client.send(request.POST(invalid).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(denied.statusCode()).isEqualTo(400);
            assertThat(denied.body()).contains("invalid_request");
            var listing = client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(listing.statusCode()).isEqualTo(200);
            assertThat(listing.body()).isEqualTo("[]");
            var missing = request.uri(URI.create(uri + "/unknown/tools")).build();
            assertThat(client.send(missing, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(404);
        }
    }

    @Test
    void sharesTheProductionMcpRegistrationWithoutContactingTheServer() {
        var registered = new PresetModels.Reference("entry", "mcp", "fixture");
        var missing = new PresetModels.Reference("entry", "mcp", "missing");
        var permitted = new KernelModels.Project("permitted-project", "repository", null, null);
        var foreign = new KernelModels.Project("other-project", "repository", null, null);
        assertThat(references.canUse(permitted, registered)).isTrue();
        assertThat(references.canUse(foreign, registered)).isFalse();
        assertThat(references.canUse(permitted, missing)).isFalse();
    }
}
