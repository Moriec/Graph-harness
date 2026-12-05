package dev.graphharness.turn;

import static org.junit.jupiter.api.Assertions.*;
import static dev.graphharness.turn.TurnLoop.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class HttpTurnGatewayTest {
    @Test void postsContractAndPreservesBudgetFailure() throws Exception {
        var request = new Request(UUID.randomUUID(),new Scope("p","r","a","s",null),new Route("c","m",null),
            List.of(Message.user("test")),List.of(),100,Instant.now().plusSeconds(10));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/api/v1/llm/turns", e -> {
            var json = new JsonMapper().readTree(e.getRequestBody());
            boolean valid = "POST".equals(e.getRequestMethod())
                && "Bearer fixture".equals(e.getRequestHeaders().getFirst("Authorization"))
                && json.path("deadline").isString()
                && Instant.parse(json.path("deadline").asString()).equals(request.deadline())
                && json.path("requestId").asString().equals(request.requestId().toString())
                && !json.path("scope").has("taskId") && !json.path("messages").get(0).has("toolCalls");
            var bytes = ("""
                {"requestId":"%s","code":"budget_exhausted","message":"limit","dispatch":"not_sent","telemetry":{"model":"m","usage":{"inputTokens":null,"cachedInputTokens":null,"outputTokens":null},"quotas":[]}}
                """.formatted(request.requestId())).getBytes(StandardCharsets.UTF_8);
            e.sendResponseHeaders(valid ? 429 : 401,bytes.length);
            e.getResponseBody().write(bytes);
            e.close();
        });
        server.start();
        try {
            var gateway = new HttpTurnGateway(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),"fixture");
            var error = assertThrows(GatewayFailure.class, () -> gateway.complete(request));
            assertEquals("budget_exhausted",error.code);
            assertEquals("m",error.telemetry.model());
        } finally { server.stop(0); }
    }

    @Test void readsSuccessfulContractAndHandlesNullErrorBody() throws Exception {
        var request = new Request(UUID.randomUUID(),new Scope("p","r","a","s",null),new Route("c","m",null),
            List.of(Message.user("test")),List.of(),100,Instant.now().plusSeconds(10));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var count = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/api/v1/llm/turns", e -> {
            boolean ok = count.getAndIncrement() == 0;
            byte[] body = (ok ? """
                {"requestId":"%s","message":{"role":"assistant","text":"","toolCalls":[{"callId":"1","name":"list_peers","arguments":{}}],"continuationRef":"opaque"},
                "telemetry":{"model":"m","usage":{"inputTokens":140,"cachedInputTokens":null,"outputTokens":18},"quotas":[]}}
                """.formatted(request.requestId()) : "null").getBytes(StandardCharsets.UTF_8);
            e.sendResponseHeaders(ok ? 200 : 502,body.length);
            e.getResponseBody().write(body);
            e.close();
        });
        server.start();
        try (var gateway = new HttpTurnGateway(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),"fixture")) {
            var reply = gateway.complete(request);
            assertEquals("list_peers",reply.message().toolCalls().getFirst().name());
            assertEquals("opaque",reply.message().continuationRef());
            assertNull(reply.telemetry().usage().cachedInputTokens());
            assertEquals("unknown",assertThrows(GatewayFailure.class, () -> gateway.complete(request)).dispatch);
        } finally { server.stop(0); }
    }

    @Test void tokenMayOnlyGoToLoopback() {
        assertThrows(IllegalArgumentException.class, () -> new HttpTurnGateway(URI.create("http://example.org"),"secret"));
    }
}
