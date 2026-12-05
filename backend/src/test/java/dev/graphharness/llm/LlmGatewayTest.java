package dev.graphharness.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.graphharness.kernel.GatewayAccounting;
import dev.graphharness.kernel.KernelStore;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class LlmGatewayTest {
    @TempDir Path temp;
    private final JsonMapper json = JsonMapper.builder().build();
    private final ConcurrentLinkedQueue<JsonNode> requests = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<ManagedLiteLlm.Plan<LlmSettings.Target>> plans = new ConcurrentLinkedQueue<>();
    private HttpServer server;
    private LlmSettings settings;
    private LiteLlmClient client;
    private LlmGateway gateway;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", this::completion);
        server.start();
        var proxy = mock(ManagedLiteLlm.class);
        var device = mock(ChatGptDeviceSession.class);
        when(device.connected()).thenReturn(true);
        when(proxy.withProxy(any(), any())).thenAnswer(call -> {
            Supplier<ManagedLiteLlm.Plan<LlmSettings.Target>> supplier = call.getArgument(0);
            Function<ManagedLiteLlm.Route<LlmSettings.Target>, LlmGateway.Reply> operation = call.getArgument(1);
            var plan = supplier.get();
            plans.add(plan);
            var endpoint = new ManagedLiteLlm.Endpoint(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/"), "local-proxy-key");
            return operation.apply(new ManagedLiteLlm.Route<>(endpoint, plan.target()));
        });
        settings = new LlmSettings(new LlmStore("", ""), device, proxy);
        client = new LiteLlmClient(new GatewayAccounting(new KernelStore(temp.resolve("gateway.sqlite"))));
        gateway = new LlmGateway(settings, proxy, client);
    }

    @AfterEach
    void stop() {
        client.close();
        server.stop(0);
    }

    @Test
    void isolatesKeysAndPlusInOneProxyEvenWhenRolesShareAModelName() {
        var first = settings.addApiKey("OpenAI one", "sk-test-first", LlmSettings.Provider.OPENAI);
        var second = settings.addApiKey("OpenAI two", "sk-test-second", LlmSettings.Provider.OPENAI);
        var one = settings.saveRole(UUID.randomUUID(), "First", first.id(), "gpt-test");
        var two = settings.saveRole(UUID.randomUUID(), "Second", second.id(), "gpt-test");
        var plus = settings.saveRole(UUID.randomUUID(), "Plus", LlmSettings.PLUS_ID, "gpt-test");

        assertThat(gateway.respond(one.id(), "Hello one").model()).isEqualTo("gpt-test");
        gateway.respond(two.id(), "Hello two");
        gateway.respond(plus.id(), "Hello Plus");

        assertThat(plans).extracting(ManagedLiteLlm.Plan::deployments).allSatisfy(deployments -> {
            assertThat(deployments).extracting(ManagedLiteLlm.Deployment::alias).doesNotHaveDuplicates();
            assertThat(deployments).extracting(ManagedLiteLlm.Deployment::providerModel)
                .containsExactlyInAnyOrder("openai/gpt-test", "openai/gpt-test", "chatgpt/gpt-test");
            assertThat(deployments).extracting(ManagedLiteLlm.Deployment::apiKey)
                .containsExactlyInAnyOrder("sk-test-first", "sk-test-second", null);
        });
        assertThat(requests).extracting(body -> body.path("model").stringValue()).doesNotHaveDuplicates();
        assertThat(requests).allSatisfy(body -> assertThat(body.toString()).doesNotContain("sk-test-"));
    }

    @Test
    void routesZaiModelsThroughTheManagedProxyWithTheSelectedKey() {
        var connection = settings.addApiKey("GLM project", "fixture.zai-secret", LlmSettings.Provider.ZAI);
        var role = settings.saveRole(UUID.randomUUID(), "Reviewer", connection.id(), "zai/glm-5.3");

        assertThat(gateway.respond(role.id(), "Hello GLM").text()).isEqualTo("Pong");

        var deployment = plans.remove().deployments().getFirst();
        assertThat(deployment.providerModel()).isEqualTo("zai/glm-5.3");
        assertThat(deployment.apiKey()).isEqualTo("fixture.zai-secret");
        assertThat(requests.remove().path("model").stringValue()).isEqualTo(deployment.alias());
    }

    @Test
    void usesOnlyAutomaticToolSelectionForZaiAndReplaysTheToolResult() {
        var connection = settings.addApiKey("GLM project", "fixture.zai-secret", LlmSettings.Provider.ZAI);
        var role = settings.saveRole(UUID.randomUUID(), "Reviewer", connection.id(), "glm-5.4");

        var reply = gateway.testTool(role.id());

        var first = requests.remove();
        var second = requests.remove();
        assertThat(first.path("tool_choice").stringValue()).isEqualTo("auto");
        assertThat(second.has("tool_choice")).isFalse();
        assertThat(second.path("tools")).isEqualTo(first.path("tools"));
        assertThat(second.at("/messages/2/tool_call_id").stringValue()).isEqualTo("call_local");
        assertThat(json.readTree(second.at("/messages/2/content").stringValue()).path("code").stringValue())
            .isEqualTo(reply.text());
    }

    @Test
    void returnsTheLocalFunctionResultToTheSameModelWithItsCallIdentifier() {
        var role = settings.saveRole(UUID.randomUUID(), "Plus", LlmSettings.PLUS_ID, "gpt-test");

        var reply = gateway.testTool(role.id());

        assertThat(reply.text()).matches("[0-9a-f-]{36}");
        assertThat(reply.inputTokens()).isEqualTo(22);
        assertThat(reply.outputTokens()).isEqualTo(14);
        var first = requests.remove();
        var second = requests.remove();
        assertThat(first.path("model")).isEqualTo(second.path("model"));
        assertThat(second.at("/messages/1/tool_calls/0/id").stringValue()).isEqualTo("call_local");
        assertThat(second.at("/messages/2/tool_call_id").stringValue()).isEqualTo("call_local");
        assertThat(json.readTree(second.at("/messages/2/content").stringValue()).path("code").stringValue())
            .isEqualTo(reply.text());
        assertThat(plans).hasSize(1);
    }

    private void completion(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!"Bearer local-proxy-key".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                exchange.sendResponseHeaders(401, -1);
                return;
            }
            var payload = json.readTree(exchange.getRequestBody().readAllBytes());
            requests.add(payload);
            var response = json.createObjectNode();
            response.putObject("usage").put("prompt_tokens", 11).put("completion_tokens", 7);
            var message = response.putArray("choices").addObject().putObject("message").put("role", "assistant");
            var lastMessage = payload.path("messages").get(payload.path("messages").size() - 1);
            if ("tool".equals(lastMessage.path("role").stringValue())) {
                message.put("content", json.readTree(lastMessage.path("content").stringValue()).path("code").stringValue());
            } else if (payload.has("tools")) {
                message.putNull("content").putArray("tool_calls").addObject()
                    .put("id", "call_local").put("type", "function").putObject("function")
                    .put("name", "make_code").put("arguments", "{}");
            } else {
                message.put("content", "Pong");
            }
            byte[] bytes = response.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
