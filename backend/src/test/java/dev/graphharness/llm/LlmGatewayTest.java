package dev.graphharness.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class LlmGatewayTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final ConcurrentLinkedQueue<Request> requests = new ConcurrentLinkedQueue<>();
    private HttpServer upstream;
    private HttpClient client;
    private LlmSettings settings;
    private LlmGateway gateway;

    @BeforeEach
    void startUpstream() throws IOException {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/v1/models", this::models);
        upstream.createContext("/v1/responses", this::inference);
        upstream.start();
        client = HttpClient.newHttpClient();
        var base = URI.create("http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1/");
        var store = new LlmStore("", "");
        store.update(state -> new LlmStore.State(state.hostId(),
            new ChatGptOAuth.Session("client", "subject", "plan-access", "plan-refresh", "identity",
                Instant.now().plusSeconds(3600), false), state.keys(), state.roles()));
        settings = new LlmSettings(store, mock(ChatGptOAuth.class));
        gateway = new LlmGateway(settings, new OpenAiResponses(base, client));
    }

    @AfterEach
    void stopUpstream() {
        if (client != null) {
            client.close();
        }
        if (upstream != null) {
            upstream.stop(0);
        }
    }

    @Test
    void usesTheSelectedProfileCredentialAndCatalogForEachRole() {
        var api = settings.addApiKey("Personal API project", "sk-project-example");
        var roleA = settings.saveRole(UUID.randomUUID(), "Developer", api.id(), "gpt-project");
        var roleB = settings.saveRole(UUID.randomUUID(), "Reviewer", "chatgpt-plus", "gpt-account");

        assertThat(gateway.models(api.id())).containsExactly(new OpenAiResponses.Model("gpt-project", "gpt-project"));
        assertThat(gateway.models("chatgpt-plus")).containsExactly(new OpenAiResponses.Model("gpt-account", "Account GPT"));
        assertThat(gateway.respond(roleA.id(), "hello from A"))
            .isEqualTo(new LlmGateway.Reply("gpt-project", "Pong", 11L, 7L));
        assertThat(gateway.respond(roleB.id(), "hello from B"))
            .isEqualTo(new LlmGateway.Reply("gpt-account", "Pong", 11L, 7L));

        var sent = new ArrayList<>(requests);
        assertThat(sent).extracting(Request::authorization)
            .containsExactly("Bearer sk-project-example", "Bearer plan-access",
                "Bearer sk-project-example", "Bearer plan-access");
        var first = sent.get(2).payload();
        var second = sent.get(3).payload();
        assertThat(first.at("/input/0/content").stringValue()).isEqualTo("hello from A");
        assertThat(second.at("/input/0/content").stringValue()).isEqualTo("hello from B");
        assertThat(first.path("max_output_tokens").intValue()).isEqualTo(2048);
        assertThat(second.has("max_output_tokens")).isFalse();
        assertThat(second.path("store").booleanValue()).isFalse();
        assertThat(second.path("stream").booleanValue()).isTrue();
    }

    @Test
    void sendsTheToolResultWithTheOriginalCallIdThroughTheSameProfile() {
        var role = settings.saveRole(UUID.randomUUID(), "Tester", "chatgpt-plus", "gpt-account");

        var reply = gateway.testTool(role.id());

        assertThat(reply.text()).matches("[0-9a-f-]{36}");
        assertThat(reply.inputTokens()).isEqualTo(22);
        assertThat(reply.outputTokens()).isEqualTo(14);
        assertThat(requests).extracting(Request::authorization).containsExactly("Bearer plan-access", "Bearer plan-access");
        var second = new ArrayList<>(requests).getLast().payload();
        assertThat(second.at("/input/1/type").stringValue()).isEqualTo("reasoning");
        assertThat(second.at("/input/2/call_id").stringValue()).isEqualTo("call_example");
        assertThat(second.at("/input/3/call_id").stringValue()).isEqualTo("call_example");
        assertThat(json.readTree(second.at("/input/3/output").stringValue()).path("code").stringValue())
            .isEqualTo(reply.text());
    }

    private void models(HttpExchange exchange) throws IOException {
        try (exchange) {
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            requests.add(new Request(authorization, null));
            if (authorization.equals("Bearer plan-access")) {
                reply(exchange, "application/json", """
                    {"models":[{"slug":"gpt-account","visibility":"list","display_name":"Account GPT"},
                               {"slug":"hidden","visibility":"hidden","display_name":"Hidden GPT"}]}
                    """);
            } else {
                reply(exchange, "application/json", """
                    {"object":"list","data":[{"id":"gpt-project","object":"model","created":1,"owned_by":"project"},
                      {"id":"text-embedding-3-small","object":"model","created":1,"owned_by":"openai"},
                      {"id":"whisper-1","object":"model","created":1,"owned_by":"openai"},
                      {"id":"dall-e-3","object":"model","created":1,"owned_by":"openai"}]}
                    """);
            }
        }
    }

    private void inference(HttpExchange exchange) throws IOException {
        try (exchange) {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            var payload = json.readTree(exchange.getRequestBody().readAllBytes());
            requests.add(new Request(auth, payload));
            String model = payload.path("model").stringValue();
            var events = new StringBuilder();
            String choice = payload.path("tool_choice").stringValue("");
            if ("required".equals(choice)) {
                events.append(event("response.output_item.done", "item", json.readTree("""
                    {"id":"r1","type":"reasoning","summary":[],"encrypted_content":"encoded-example"}
                    """)));
                events.append(event("response.output_item.done", "item", json.readTree("""
                    {"id":"fc1","type":"function_call","namespace":"local_probe","name":"make_code",
                     "call_id":"call_example","arguments":"{}","status":"completed"}
                    """)));
            } else {
                String text = "none".equals(choice)
                    ? json.readTree(payload.at("/input/3/output").stringValue()).path("code").stringValue()
                    : "Pong";
                var output = json.createObjectNode().put("id", "m1").put("type", "message")
                    .put("role", "assistant").put("status", "completed");
                output.putArray("content").addObject().put("type", "output_text").put("text", text);
                events.append(event("response.output_item.done", "item", output));
            }
            var response = json.createObjectNode().put("id", "resp_example").put("model", model).put("status", "completed");
            response.putObject("usage").put("input_tokens", 11).put("output_tokens", 7).put("total_tokens", 18);
            events.append(event("response.completed", "response", response));
            reply(exchange, "text/event-stream", events.toString());
        }
    }

    private String event(String type, String key, JsonNode payload) {
        var event = json.createObjectNode().put("type", type);
        event.set(key, payload);
        return "event: " + type + "\r\ndata: " + event + "\r\n\r\n";
    }

    private static void reply(HttpExchange exchange, String type, String response) throws IOException {
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private record Request(String authorization, JsonNode payload) { }
}
