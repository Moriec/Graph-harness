package dev.graphharness.llm;

import static org.junit.jupiter.api.Assertions.*;
import dev.graphharness.kernel.GatewayAccounting;
import dev.graphharness.kernel.KernelStore;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.time.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ProviderTurnClientTest {
    @TempDir Path temp;
    @Test void forwardsStableSessionIdAcrossRunsAndIsolatesConversations() throws Exception {
        var header = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            header.set(exchange.getRequestHeaders().getFirst("x-litellm-session-id"));
            var bytes = """
                {"choices":[{"message":{"role":"assistant","content":"ok"}}]}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        var ledger = new GatewayAccounting(new KernelStore(temp.resolve("sessions.sqlite")));
        var calls = List.of(
            new LiteLlmClient.Invocation("first", "project", "run1", "agent", "chat", "provider", "model"),
            new LiteLlmClient.Invocation("next", "project", "run2", "agent", "chat", "provider", "model"),
            new LiteLlmClient.Invocation("new-chat", "project", "run2", "agent", "other", "provider", "model"),
            new LiteLlmClient.Invocation("new-project", "second", "run1", "agent", "chat", "provider", "model"));
        for (String project : List.of("project", "second")) {
            ledger.register(new GatewayAccounting.BudgetPolicy(project, null, 0, null, null));
            for (String run : List.of("run1", "run2")) {
                ledger.register(new GatewayAccounting.BudgetPolicy(project, run, 0, null, null));
            }
        }
        var client = new LiteLlmClient(ledger);
        var messages = new JsonMapper().createArrayNode();
        server.start();
        try {
            var endpoint = new ManagedLiteLlm.Endpoint(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/"), "local-test");
            var observed = new ArrayList<String>();
            for (var call : calls) {
                client.complete(endpoint, "alias", messages, null, null, null, call);
                assertNotNull(header.get());
                observed.add(header.get());
            }
            assertEquals(observed.getFirst(), observed.get(1));
            assertNotEquals(observed.getFirst(), observed.get(2));
            assertNotEquals(observed.getFirst(), observed.get(3));
            client.complete(endpoint, "alias", messages, null, null);
            assertNull(header.get(), "Diagnostic requests have no conversation");
        } finally {
            client.close();
            server.stop(0);
        }
    }

    @Test void theThirteenthManagedRequestNeverReachesTheProvider() throws Exception {
        var received = new java.util.concurrent.atomic.AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            received.incrementAndGet();
            var bytes = """
                {"choices":[{"message":{"role":"assistant","content":"ok"}}]}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        var ledger = new GatewayAccounting(new KernelStore(temp.resolve("call-limit.sqlite")));
        ledger.register(new GatewayAccounting.BudgetPolicy("project", null, 0, null, null));
        ledger.register(new GatewayAccounting.BudgetPolicy("project", "run", 0, null, null, 12L));
        var client = new LiteLlmClient(ledger);
        server.start();
        try {
            var endpoint = new ManagedLiteLlm.Endpoint(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/"), "local-test");
            var messages = new JsonMapper().createArrayNode();
            for (int i = 1; i <= 13; i++) {
                var call = new LiteLlmClient.Invocation("request-" + i, "project", "run", "agent", "session", "provider", "model");
                if (i <= 12) client.complete(endpoint, "alias", messages, null, null, null, call);
                else assertEquals("budget_exhausted", assertThrows(LlmProblem.class,
                    () -> client.complete(endpoint, "alias", messages, null, null, null, call)).code());
            }
            assertEquals(12, received.get());
            assertEquals(12, ledger.entries().size());
        } finally {
            client.close();
            server.stop(0);
        }
    }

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
    @Test void journalsPhysicalRequestsOnlyAndBlocksTheSecondToolHopBeforeNetwork() throws Exception {
        var received = new java.util.concurrent.atomic.AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            received.incrementAndGet();
            exchange.getResponseHeaders().set("x-ratelimit-remaining-requests", "17");
            exchange.getResponseHeaders().set("x-ratelimit-window-requests", "minute");
            exchange.getResponseHeaders().set("x-ratelimit-reset-requests", "2026-02-02T00:01:00Z");
            var bytes = """
                {"id":"physical-1","model":"actual","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","tool_calls":[]}}],
                 "usage":{"prompt_tokens":12,"prompt_tokens_details":{"cached_tokens":0},"completion_tokens":7}}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        var db = temp.resolve("scoped.sqlite");
        var ledger = new GatewayAccounting(new KernelStore(db));
        ledger.register(new GatewayAccounting.BudgetPolicy("project", null, 0, 50L, null));
        ledger.register(new GatewayAccounting.BudgetPolicy("project", "run", 0, 50L, null));
        ledger.putRoute(new GatewayAccounting.RoutePolicy("provider", "model", Instant.EPOCH, 28, null));
        var client = new LiteLlmClient(ledger);
        try {
            var endpoint = new ManagedLiteLlm.Endpoint(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/"), "not-a-real-key");
            var limits = new LiteLlmClient.Limits(14, null, Instant.now().plusSeconds(10));
            var first = new LiteLlmClient.Invocation("first", "project", "run", "agent", "session", "provider", "model");
            var second = new LiteLlmClient.Invocation("second", "project", "run", "agent", "session", "provider", "model");
            var messages = new JsonMapper().createArrayNode();
            messages.addObject().put("role", "user").put("content", "synthetic private prompt");
            var reply = client.complete(endpoint, "alias", messages, null, "auto", limits, first);
            assertEquals(0L, reply.cachedInputTokens());
            assertEquals(17, reply.quotas().getFirst().remaining().intValueExact());
            assertEquals("outcome_unknown", assertThrows(LlmProblem.class,
                () -> client.complete(endpoint, "alias", messages, null, "auto", limits, first)).code());
            assertEquals("budget_exhausted", assertThrows(LlmProblem.class,
                () -> client.complete(endpoint, "alias", messages, null, "auto", limits, second)).code());
            assertEquals(1, received.get());
            var persisted = new GatewayAccounting(new KernelStore(db)).entries().getFirst();
            assertEquals("session", persisted.invocation().sessionId());
            assertEquals(12L, persisted.measurement().inputTokens());
            assertEquals(7L, persisted.measurement().outputTokens());
            assertEquals(0, persisted.cachePercentage().signum());
            assertFalse(persisted.toString().contains("synthetic private prompt"));
        } finally {
            client.close();
            server.stop(0);
        }
    }

}
