package dev.graphharness.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import dev.graphharness.turn.TurnLoop.Reply;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "harness.api.token=effort-test")
class ReasoningEffortEndpointTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String PLUS = "chatgpt-plus";
    @TempDir static Path data;
    @LocalServerPort private int port;
    @MockitoBean private ManagedLiteLlm proxy;
    @MockitoBean private ChatGptDeviceSession device;

    @DynamicPropertySource
    static void storage(DynamicPropertyRegistry registry) {
        registry.add("HARNESS_KERNEL_DB_FILE", () -> data.resolve("effort.sqlite").toString());
        registry.add("HARNESS_LLM_STORAGE_FILE", () -> "");
        registry.add("HARNESS_LLM_STORAGE_KEY", () -> "");
        registry.add("HARNESS_TURN_GATEWAY_URL", () -> "");
    }

    @Test
    void selectedEffortReachesTheWireAndUnverifiedValuesUseTheProviderDefault() throws Exception {
        var received = new ArrayList<JsonNode>();
        var fake = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fake.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                synchronized (received) { received.add(JSON.readTree(exchange.getRequestBody())); }
                var answer = """
                    {"id":"fixture","model":"test-provider","choices":[{"finish_reason":"stop",
                     "message":{"role":"assistant","content":"Controlled reply"}}],
                     "usage":{"prompt_tokens":10,"completion_tokens":2}}
                    """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, answer.length);
                exchange.getResponseBody().write(answer);
            }
        });
        fake.start();
        try (var client = HttpClient.newHttpClient()) {
            when(device.connected()).thenReturn(true);
            var endpoint = new ManagedLiteLlm.Endpoint(
                URI.create("http://127.0.0.1:" + fake.getAddress().getPort() + "/v1/"), "local-only");
            when(proxy.withProxy(any(), any(), any())).thenAnswer(call -> {
                Supplier<ManagedLiteLlm.Plan<LlmSettings.Target>> prepare = call.getArgument(0);
                Function<ManagedLiteLlm.Route<LlmSettings.Target>, Reply> dispatch = call.getArgument(1);
                return dispatch.apply(new ManagedLiteLlm.Route<>(endpoint, prepare.get().target()));
            });

            var unknownRole = JSON.createObjectNode().put("name", "Fixture legacy model")
                .put("connectionId", PLUS).put("model", "existing-unknown-model");
            request(client, "PUT", "/llm/roles/" + UUID.randomUUID(), unknownRole);
            var models = request(client, "GET", "/llm/connections/" + PLUS + "/models", null);
            var sol = model(models, "gpt-6.2-sol");
            assertThat(sol.path("reasoningEfforts").valueStream().map(JsonNode::asString))
                .containsExactly("low", "medium", "high", "xhigh", "max", "ultra");
            assertThat(sol.path("defaultReasoningEffort").asString()).isEqualTo("low");
            assertThat(model(models, "gpt-6-luna").path("reasoningEfforts").valueStream().map(JsonNode::asString))
                .contains("max").doesNotContain("ultra");
            assertThat(model(models, "existing-unknown-model").path("reasoningEfforts").isMissingNode()).isTrue();
            String openAi = request(client, "POST", "/llm/connections/openai",
                JSON.createObjectNode().put("label", "Test API").put("apiKey", "fixture-key")).path("id").asString();
            var apiModel = model(request(client, "GET", "/llm/connections/" + openAi + "/models", null), "gpt-5.4");
            assertThat(apiModel.path("reasoningEfforts").valueStream().map(JsonNode::asString))
                .containsExactly("none", "low", "medium", "high", "xhigh");
            assertThat(apiModel.path("defaultReasoningEffort").asString()).isEqualTo("none");

            Path repository = Files.createDirectory(data.resolve("repository"));
            git(repository, "init", "-q");
            git(repository, "-c", "user.name=Test", "-c", "user.email=fixture@example.invalid",
                "-c", "commit.gpgsign=false", "commit", "--allow-empty", "-qm", "Fixture");
            var opened = request(client, "POST", "/kernel/projects",
                JSON.createObjectNode().put("directory", repository.toString()));
            String project = opened.path("id").asString();
            String graphPath = "/kernel/projects/" + project;
            String agent = "entry";
            String session = null;
            request(client, "PUT", "/kernel/gateway-usage/budget", JSON.createObjectNode()
                .put("projectId", project).put("expectedVersion", 0));
            var selected = List.of(new Choice("gpt-6.2-sol", "ultra"), new Choice("gpt-6.2-sol", null),
                new Choice("gpt-6-luna", "ultra"), new Choice("existing-unknown-model", "high"),
                new Choice("gpt-6.2-sol", "removed-level"), new Choice("gpt-6.2-sol", ""),
                new Choice(openAi, "gpt-5.4", "none"));
            for (int i = 0; i < selected.size(); i++) {
                var choice = selected.get(i);
                var graph = JSON.createObjectNode().put("commandId", "route-" + i).put("expectedRevision", i)
                    .put("entryAgentId", agent);
                var entry = graph.putArray("agents").addObject().put("id", agent).put("name", "Fixture");
                entry.putArray("permissions").add("read_goal");
                var route = entry.putObject("route").put("connectionId", choice.connection()).put("model", choice.model());
                if (choice.effort() != null) route.put("effort", choice.effort());
                graph.putArray("links");
                var savedRoute = request(client, "PUT", graphPath + "/graph", graph).at("/agents/0/route");
                assertThat(savedRoute.path("effort").asString(null)).isEqualTo(choice.effort());
                if (session == null) {
                    var input = JSON.createObjectNode().put("commandId", "start-run").put("goal", "Controlled goal");
                    input.putArray("criteria");
                    var run = request(client, "POST", graphPath + "/runs", input);
                    session = run.path("entrySessionId").asString();
                    request(client, "PUT", "/kernel/gateway-usage/budget", JSON.createObjectNode()
                        .put("projectId", project).put("runId", run.path("id").asString()).put("expectedVersion", 0));
                }
                var outcome = request(client, "POST", graphPath + "/sessions/" + session + "/turns",
                    JSON.createObjectNode().put("commandId", "turn-" + i).put("text", "Fixture request " + i));
                assertThat(outcome.path("state").asString()).isEqualTo("completed");
            }

            assertThat(received).hasSize(selected.size());
            var first = received.getFirst();
            assertThat(first.path("model").asString()).startsWith("harness-");
            assertThat(first.path("max_completion_tokens").intValue()).isEqualTo(1024);
            assertThat(first.at("/tools/0/function/name").asString()).isEqualTo("read_goal");
            assertThat(first.path("messages").get(first.path("messages").size() - 1).path("content").asString()).isEqualTo("Fixture request 0");
            assertThat(first.path("reasoning_effort").asString()).isEqualTo("ultra");
            assertThat(received.subList(1, received.size() - 1)).noneMatch(body -> body.has("reasoning_effort"));
            assertThat(received.getLast().path("reasoning_effort").asString()).isEqualTo("none");
        } finally {
            fake.stop(0);
        }
    }

    private static JsonNode model(JsonNode models, String id) {
        return models.valueStream().filter(model -> id.equals(model.path("id").asString())).findFirst().orElseThrow();
    }

    private JsonNode request(HttpClient client, String method, String path, JsonNode body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1" + path))
            .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer effort-test")
            .header("Content-Type", "application/json")
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s %s: %s", method, path, response.body()).isIn(200, 201);
        return JSON.readTree(response.body());
    }

    private static void git(Path repository, String... arguments) throws Exception {
        var command = new ArrayList<>(List.of("git", "-C", repository.toString()));
        command.addAll(List.of(arguments));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try (var output = process.getInputStream()) {
            assertThat(process.waitFor()).withFailMessage(new String(output.readAllBytes(), StandardCharsets.UTF_8)).isZero();
        }
    }

    private record Choice(String connection, String model, String effort) {
        Choice(String model, String effort) {
            this(PLUS, model, effort);
        }
    }
}
