package dev.graphharness.llm;

import static org.junit.jupiter.api.Assertions.*;
import dev.graphharness.kernel.GatewayAccounting;
import dev.graphharness.kernel.KernelStore;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.time.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ProviderTurnClientTest {
    @TempDir Path temp;
    @Test void forwardsTurnLimitsAndReadsOnlyReportedMetadata() throws Exception {
        var json = new JsonMapper();
        var body = new AtomicReference<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            body.set(json.readTree(exchange.getRequestBody()));
            var bytes = """
                {"id":"physical-27","model":"actual","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"done"}}]}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        var client = new LiteLlmClient(new GatewayAccounting(new KernelStore(temp.resolve("gateway.sqlite"))));
        try {
            var endpoint = new ManagedLiteLlm.Endpoint(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/"), "local-test");
            var limits = new LiteLlmClient.Limits(83, "low", Instant.now().plusSeconds(10));
            var reply = client.complete(endpoint, "alias", json.createArrayNode(), null, null, limits);
            assertEquals(83, body.get().path("max_completion_tokens").intValue());
            assertEquals("low", body.get().path("reasoning_effort").asString());
            assertEquals("physical-27", reply.providerRequestId());
            assertEquals("actual", reply.reportedModel());
            assertNull(reply.inputTokens());
            var echoedAlias = client.complete(endpoint, "actual", json.createArrayNode(), null, null, limits);
            assertNull(echoedAlias.reportedModel(), "A proxy deployment alias is not a measured model ID");
        } finally {
            client.close();
            server.stop(0);
        }
    }
}
