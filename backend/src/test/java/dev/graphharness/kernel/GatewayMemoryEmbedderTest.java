package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class GatewayMemoryEmbedderTest {
    @Test
    void usesAnAuthenticatedModelGatewayAndChecksTheResponseIdentity() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var json = new JsonMapper();
        server.createContext("/api/v1/embeddings", exchange -> {
            assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isEqualTo("Bearer embedding-token");
            var request = json.readTree(exchange.getRequestBody());
            assertThat(request.path("text").asString()).isEqualTo("example query");
            assertThat(request.path("purpose").asString()).isEqualTo("query");
            assertThat(request.path("maxInputTokens").asInt()).isEqualTo(512);
            var result = json.createObjectNode().put("model", "test-model-v1");
            result.set("requestId", request.path("requestId"));
            result.putArray("embedding").add(1).add(0);
            byte[] data = json.writeValueAsBytes(result);
            exchange.sendResponseHeaders(200, data.length);
            exchange.getResponseBody().write(data);
            exchange.close();
        });
        server.start();
        try (var gateway = new GatewayMemoryEmbedder("http://127.0.0.1:" + server.getAddress().getPort(),
            "embedding-token", "test-model-v1", "core-token")) {
            assertThat(gateway.embed("example query", true)).containsExactly(1, 0);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsNonLoopbackTargetsAndReusedOwnerCredentials() {
        assertThatThrownBy(() -> new GatewayMemoryEmbedder("https://example.invalid", "embedding-token",
            "model", "core-token")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GatewayMemoryEmbedder("http://127.0.0.1:1234", "core-token",
            "model", "core-token")).isInstanceOf(IllegalArgumentException.class);
    }
}
