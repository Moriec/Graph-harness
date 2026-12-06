package dev.graphharness.kernel;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;

import dev.graphharness.turn.TurnLoop.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.json.JsonMapper;

import java.net.*;
import java.nio.file.*;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

class McpToolTurnTest {
    @TempDir Path temp;
    final JsonMapper json = new JsonMapper();

    @Test
    void checksProjectRegistrationUsingTheSameRegistryAsTools() throws Exception {
        var config = temp.resolve("scoped-servers.json");
        Files.writeString(config, """
            {"fixture":{"url":"http://127.0.0.1:8809/mcp","projects":["permitted-project"]}}
            """);
        var store = new KernelStore(temp.resolve("kernel.sqlite"));
        var tools = new McpTools(new ProjectMcpRegistry(config, store::database));
        assertTrue(tools.registeredFor("permitted-project", "fixture"));
        assertFalse(tools.registeredFor("another-project", "fixture"));
        assertFalse(tools.registeredFor("permitted-project", "unknown"));
        Files.writeString(config, "{}");
        assertFalse(new McpTools(new ProjectMcpRegistry(config, store::database)).registeredFor("permitted-project", "fixture"));
    }

    @Test
    void rejectsNonLocalDestinationsBeforeProbing() {
        for (String invalid : List.of("https://127.0.0.1:8809/mcp", "http://example.invalid:80/mcp",
                "http://127.0.0.1/mcp", "http://127.0.0.1:99999/mcp",
                "http://user@127.0.0.1:8809/mcp", "http://127.0.0.1:8809/mcp?token=invalid",
                "http://127.0.0.1:8809/mcp#fragment", "http://127.0.0.1:8809//example.invalid/path")) {
            assertThrows(KernelProblem.class, () -> new ProjectMcpRegistry.Endpoint("test", invalid).uri());
        }
        assertThrows(KernelProblem.class, () -> new ProjectMcpRegistry.Endpoint("bad_name", "http://127.0.0.1:80/mcp").uri());
    }

    private record EchoEndpoint(HttpServer server, AtomicInteger calls, AtomicInteger lists)
            implements AutoCloseable {
        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        }

        public void close() {
            server.stop(0);
        }
    }

    private EchoEndpoint startEcho(String marker) throws Exception {
        var calls = new AtomicInteger();
        var lists = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/mcp",
                e -> {
                    try {
                        if (!"POST".equals(e.getRequestMethod())) {
                            e.sendResponseHeaders(405, -1);
                            return;
                        }
                        var request = json.readTree(e.getRequestBody());
                        if (!request.has("id")) {
                            e.sendResponseHeaders(202, -1);
                            return;
                        }
                        Object result =
                                switch (request.path("method").asString()) {
                                    case "initialize" ->
                                            Map.of(
                                                    "protocolVersion",
                                                    "2025-06-18",
                                                    "serverInfo",
                                                    Map.of("name", marker, "version", "1"),
                                                    "capabilities",
                                                    Map.of("tools", Map.of()));
                                    case "tools/list" -> {
                                        lists.incrementAndGet();
                                        yield Map.of(
                                                "tools",
                                                List.of("echo", "secret").stream()
                                                        .map(
                                                                n ->
                                                                        Map.of(
                                                                                "name",
                                                                                n,
                                                                                "description",
                                                                                "Echo text",
                                                                                "inputSchema",
                                                                                Map.of(
                                                                                        "type",
                                                                                        "object",
                                                                                        "properties",
                                                                                        Map.of(
                                                                                                "text",
                                                                                                Map
                                                                                                        .of(
                                                                                                                "type",
                                                                                                                "string")),
                                                                                        "required",
                                                                                        List.of(
                                                                                                "text"),
                                                                                        "additionalProperties",
                                                                                        false)))
                                                        .toList());
                                    }
                                    case "tools/call" -> {
                                        assertEquals(
                                                "echo",
                                                request.path("params").path("name").asString());
                                        calls.incrementAndGet();
                                        if ("Fail"
                                                .equals(
                                                        request.path("params")
                                                                .path("arguments")
                                                                .path("text")
                                                                .asString()))
                                            yield Map.of("isError", true, "content", List.of());
                                        yield Map.of(
                                                "content",
                                                List.of(
                                                        Map.of(
                                                                "type",
                                                                "text",
                                                                "text",
                                                                marker + ":" + request.path("params")
                                                                        .path("arguments")
                                                                        .path("text")
                                                                        .asString())));
                                    }
                                    default -> throw new AssertionError(request.path("method"));
                                };
                        byte[] body =
                                json.writeValueAsBytes(
                                        Map.of(
                                                "jsonrpc",
                                                "2.0",
                                                "id",
                                                request.get("id"),
                                                "result",
                                                result));
                        e.getResponseHeaders().set("Content-Type", "application/json");
                        e.sendResponseHeaders(200, body.length);
                        e.getResponseBody().write(body);
                    } finally {
                        e.close();
                    }
                });
        server.start();
        return new EchoEndpoint(server, calls, lists);
    }

    @Test
    void callsRealMcpTransportOnlyForGrantedTool() throws Exception {
        try (var fixture = startEcho("fixture")) {
            var store = new KernelStore(temp.resolve("kernel.sqlite"));
            var project = store.openPersonal();
            String agentId = store.snapshot(project.id()).graph().entryAgentId();
            var agent = json.createObjectNode().put("id", agentId).put("name", "Test");
            agent.putObject("route").put("connectionId", "fixture").put("model", "demo");
            agent.putArray("permissions").add("mcp_test_echo");
            agent.putArray("mcpRefs").add("test");
            store.saveGraph(
                    project.id(),
                    new KernelModels.SaveGraph("grant", 1L, agentId, List.of(agent), List.of()));
            var serverUrl = fixture.url();
            var inputServer = new ProjectMcpRegistry.Endpoint("test", serverUrl);
            var administration = new McpTools(new ProjectMcpRegistry(null, store::database));
            assertEquals(List.of("mcp_test_echo", "mcp_test_secret"),
                    administration.register(project.id(), inputServer).stream().map(McpTools.Descriptor::name).toList());
            // Open a fresh registry against the same database, as after restarting the service.
            var reopened = new KernelStore(temp.resolve("kernel.sqlite"));
            var capability = new McpTools(new ProjectMcpRegistry(null, reopened::database));
            assertEquals(List.of(inputServer), capability.servers(project.id()));
            var otherRepo = Files.createDirectory(temp.resolve("other-project"));
            KernelGit.command(otherRepo, "fixture", "-c", "init.templateDir=", "init", "--quiet");
            var otherId = reopened.openProject(otherRepo.toString()).id();
            assertTrue(capability.servers(otherId).isEmpty());
            assertFalse(capability.registeredFor(otherId, "test"));
            assertEquals("not_found", assertThrows(KernelProblem.class, () -> capability.discover(otherId, "test")).code);
            assertThrows(KernelProblem.class, () -> capability.register(project.id(),
                    new ProjectMcpRegistry.Endpoint("test", serverUrl + "/different")));
            assertEquals(1, fixture.lists().get());
            for (String name : List.of("mcp_test_echo", "mcp_test_secret")) {
                var step = new AtomicInteger();
                var turns =
                        new SessionTurns(
                                store,
                                r -> {
                                    assertEquals(
                                            List.of("mcp_test_echo"),
                                            r.tools().stream().map(Tool::name).toList());
                                    var message =
                                            step.getAndIncrement() == 0
                                                    ? Message.assistant(
                                                            "",
                                                            List.of(
                                                                    new Call(
                                                                            name,
                                                                            name,
                                                                            Map.of(
                                                                                    "text",
                                                                                    "Hello"))),
                                                            null)
                                                    : Message.assistant(
                                                            r.messages().getLast().content(),
                                                            List.of(),
                                                            null);
                                    return new Reply(r.requestId(), message, Telemetry.unknown());
                                },
                                List.of(capability));
                var outcome =
                        turns.execute(
                                project.id(),
                                project.personalSessionId(),
                                new SessionTurns.Input(name, "Check tool"));
                assertEquals(
                        name.endsWith("echo") ? "completed" : "permission_denied", outcome.state());
                if (name.endsWith("echo")) assertTrue(outcome.text().contains("Hello"));
            }
            assertEquals(3, fixture.lists().get());
            assertEquals(1, fixture.calls().get());
            var cleanup = new AtomicInteger();
            AgentCapability brokenCleanup =
                    new AgentCapability() {
                        public List<Tool> tools(Context context) {
                            return List.of();
                        }

                        public String execute(Context context, Call call) {
                            throw new SecurityException();
                        }

                        public void afterTurn(String project, String session) {
                            cleanup.incrementAndGet();
                            throw new IllegalStateException();
                        }
                    };
            var errors =
                    new SessionTurns(
                            store,
                            r ->
                                    new Reply(
                                            r.requestId(),
                                            Message.assistant(
                                                    "",
                                                    List.of(
                                                            new Call(
                                                                    "error-call",
                                                                    "mcp_test_echo",
                                                                    Map.of("text", "Fail"))),
                                                    null),
                                            Telemetry.unknown()),
                            List.of(brokenCleanup, capability));
            var input = new SessionTurns.Input("failure", "Test a server error");
            assertEquals(
                    "mcp_tool_error",
                    errors.execute(project.id(), project.personalSessionId(), input).state());
            assertEquals(
                    "mcp_tool_error",
                    errors.execute(project.id(), project.personalSessionId(), input).state());
            assertEquals(1, cleanup.get());
            assertEquals(2, fixture.calls().get());
            fixture.close();
            assertEquals("mcp_unavailable", assertThrows(KernelProblem.class,
                    () -> capability.register(project.id(), new ProjectMcpRegistry.Endpoint("offline", serverUrl))).code);
            assertFalse(capability.registeredFor(project.id(), "offline"));
            var noGateway =
                    new SessionTurns(
                            store,
                            r -> {
                                throw new AssertionError(
                                        "Unavailable MCP should stop before gateway");
                            },
                            List.of(capability));
            assertEquals(
                    "mcp_unavailable",
                    noGateway
                            .execute(
                                    project.id(),
                                    project.personalSessionId(),
                                    new SessionTurns.Input("offline", "Try offline tool"))
                            .state());
            assertEquals(
                    "mcp_unavailable",
                    noGateway.history(project.id(), project.personalSessionId()).getLast().text());
        }
    }

    @Test
    void routesSameNamedToolsFromTwoServersInOneAgentTurn() throws Exception {
        try (var alpha = startEcho("alpha"); var beta = startEcho("beta")) {
            var store = new KernelStore(temp.resolve("kernel.sqlite"));
            var project = store.openPersonal();
            var capability = new McpTools(new ProjectMcpRegistry(null, store::database));
            capability.register(project.id(), new ProjectMcpRegistry.Endpoint("alpha", alpha.url()));
            capability.register(project.id(), new ProjectMcpRegistry.Endpoint("beta", beta.url()));
            var agentId = store.snapshot(project.id()).graph().entryAgentId();
            var agent = json.createObjectNode().put("id", agentId).put("name", "Two servers");
            agent.putObject("route").put("connectionId", "fixture").put("model", "demo");
            agent.putArray("mcpRefs").add("alpha").add("beta");
            agent.putArray("permissions").add("mcp_alpha_echo").add("mcp_beta_echo");
            store.saveGraph(project.id(),
                    new KernelModels.SaveGraph("grant", 1L, agentId, List.of(agent), List.of()));

            var step = new AtomicInteger();
            var turns = new SessionTurns(store, request -> {
                assertEquals(List.of("mcp_alpha_echo", "mcp_beta_echo"),
                        request.tools().stream().map(Tool::name).sorted().toList());
                Message reply;
                if (step.getAndIncrement() == 0) {
                    var arguments = Map.<String, Object>of("text", "Hello");
                    reply = Message.assistant("", List.of(
                            new Call("b", "mcp_beta_echo", arguments),
                            new Call("a", "mcp_alpha_echo", arguments)), null);
                } else {
                    var results = request.messages().stream()
                            .filter(message -> "tool".equals(message.role())).toList();
                    assertEquals(List.of("b", "a"), results.stream().map(Message::callId).toList());
                    assertEquals(List.of("ok", "ok"), results.stream().map(Message::status).toList());
                    var markers = results.stream()
                            .map(result -> json.readTree(result.content()).get(0).path("text").asString())
                            .toList();
                    assertEquals(List.of("beta:Hello", "alpha:Hello"), markers);
                    reply = Message.assistant(String.join(", ", markers), List.of(), null);
                }
                return new Reply(request.requestId(), reply, Telemetry.unknown());
            }, List.of(capability));

            var outcome = turns.execute(project.id(), project.personalSessionId(),
                    new SessionTurns.Input("pair", "Call both echo tools"));
            assertEquals("completed", outcome.state());
            assertEquals("beta:Hello, alpha:Hello", outcome.text());
            assertEquals(2, step.get());
            assertEquals(1, alpha.calls().get());
            assertEquals(1, beta.calls().get());
        }
    }
}
