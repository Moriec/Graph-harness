package dev.graphharness.kernel;

import dev.graphharness.turn.TurnLoop.*;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpSchema;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** Owner-managed local HTTP MCP servers. The graph only refers to registered IDs. */
final class McpTools implements AgentCapability {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    record Server(String url, List<String> projects) {}

    private record Entry(String id, URI uri) {}

    private record Key(String project, String session, String server) {}

    private final java.util.concurrent.ConcurrentMap<Key, McpSyncClient> clients =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentMap<Key, List<Tool>> catalogs =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Server> servers;

    private McpSyncClient connection(Context context, Entry entry) {
        return clients.computeIfAbsent(
                new Key(context.project().id(), context.scope().sessionId(), entry.id()),
                k -> open(entry));
    }

    @Override
    public void afterTurn(String project, String session) {
        catalogs.keySet().removeIf(k -> k.project().equals(project) && k.session().equals(session));
        clients.forEach(
                (key, client) -> {
                    if (key.project().equals(project)
                            && key.session().equals(session)
                            && clients.remove(key, client)) {
                        try {
                            client.closeGracefully();
                        } catch (RuntimeException ignored) {
                            client.close();
                        }
                    }
                });
    }

    McpTools(Path configuration) {
        try {
            servers =
                    configuration == null
                            ? Map.of()
                            : Map.copyOf(
                                    JSON.readValue(
                                            Files.readString(configuration),
                                            new TypeReference<Map<String, Server>>() {}));
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot read registered MCP servers", e);
        }
        for (var e : servers.entrySet()) {
            var uri = URI.create(e.getValue().url());
            if (!e.getKey().matches("[a-z][a-z0-9]{0,15}")
                    || !"http".equals(uri.getScheme())
                    || !"127.0.0.1".equals(uri.getHost())
                    || uri.getPort() < 1
                    || uri.getPort() > 65535
                    || uri.getRawQuery() != null
                    || uri.getUserInfo() != null
                    || uri.getFragment() != null
                    || e.getValue().projects() == null)
                throw new IllegalArgumentException("Invalid MCP registration");
        }
    }

    boolean registeredFor(String projectId, String id) {
        return registeredServer(projectId, id) != null;
    }

    private Server registeredServer(String projectId, String id) {
        var server = servers.get(id);
        return server != null && server.projects().contains(projectId) ? server : null;
    }

    private List<Entry> configured(Context ctx) {
        var result = new ArrayList<Entry>();
        if (!ctx.agent().path("mcpRefs").isArray() || !ctx.agent().path("permissions").isArray())
            return result;
        for (var ref : ctx.agent().path("mcpRefs")) {
            String id = ref.asString("");
            var server = registeredServer(ctx.project().id(), id);
            if (server != null
                    && ctx.agent()
                            .path("permissions")
                            .valueStream()
                            .anyMatch(g -> g.asString("").startsWith("mcp_" + id + "_"))) {
                result.add(new Entry(id, URI.create(server.url())));
            }
        }
        return result;
    }

    private static McpSyncClient open(Entry e) {
        String base = e.uri().getScheme() + "://" + e.uri().getRawAuthority();
        var transport =
                HttpClientStreamableHttpTransport.builder(base)
                        .endpoint(e.uri().getRawPath())
                        .openConnectionOnStartup(false)
                        .resumableStreams(false)
                        .build();
        var client =
                McpClient.sync(transport)
                        .initializationTimeout(TIMEOUT)
                        .requestTimeout(TIMEOUT)
                        .build();
        try {
            client.initialize();
            return client;
        } catch (RuntimeException failure) {
            client.closeGracefully();
            throw failure;
        }
    }

    private static List<Tool> list(McpSyncClient client, Entry entry) {
        var names = new HashSet<String>();
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        var result = new ArrayList<Tool>();
        var seen = new HashSet<String>();
        String cursor = null;
        do {
            if (System.nanoTime() >= deadline)
                throw new IllegalStateException("MCP discovery timed out");
            var page = client.listTools(cursor);
            for (var remote : page.tools()) {
                var name = "mcp_" + entry.id() + "_" + remote.name();
                if (!name.matches("[a-zA-Z_][a-zA-Z0-9_]{0,63}")) continue;
                Map<String, Object> schema =
                        JSON.convertValue(remote.inputSchema(), new TypeReference<>() {});
                if (!"object".equals(schema.get("type")) || !localRefs(JSON.valueToTree(schema)))
                    continue;
                if (!names.add(name) || names.size() > 256)
                    throw new IllegalStateException("Invalid tool catalog");
                result.add(
                        new Tool(
                                name,
                                remote.description() == null ? "" : remote.description(),
                                schema));
            }
            cursor = page.nextCursor();
            if (cursor != null && (!seen.add(cursor) || seen.size() > 16))
                throw new IllegalStateException("MCP pagination limit");
        } while (cursor != null);
        return result;
    }

    private static boolean localRefs(JsonNode node) {
        if (node.isObject()) {
            for (String keyword : List.of("$ref", "$dynamicRef", "$recursiveRef", "$id", "id")) {
                if (node.has(keyword) && !node.path(keyword).asString("").startsWith("#"))
                    return false;
            }
            if (node.has("$schema")
                    && !List.of(
                                    "https://json-schema.org/draft/2020-12/schema",
                                    "https://json-schema.org/draft/2019-09/schema",
                                    "http://json-schema.org/draft-07/schema#")
                            .contains(node.path("$schema").asString(""))) return false;
        }
        return !node.isContainer() || node.valueStream().allMatch(McpTools::localRefs);
    }

    private List<Tool> permitted(Context context, Entry entry) {
        var key = new Key(context.project().id(), context.scope().sessionId(), entry.id());
        var catalog =
                catalogs.computeIfAbsent(
                        key, ignored -> List.copyOf(list(connection(context, entry), entry)));
        var grants =
                context.agent().path("permissions").valueStream().map(n -> n.asString("")).toList();
        return catalog.stream().filter(t -> grants.contains(t.name())).toList();
    }

    public List<Tool> tools(Context context) {
        var result = new ArrayList<Tool>();
        for (var entry : configured(context)) {
            try {
                result.addAll(permitted(context, entry));
            } catch (RuntimeException failure) {
                throw new CapabilityUnavailable("mcp_unavailable");
            }
        }
        return result;
    }

    public String execute(Context context, Call call) {
        for (var entry : configured(context)) {
            String prefix = "mcp_" + entry.id() + "_";
            if (!call.name().startsWith(prefix)) continue;
            try {
                var client = connection(context, entry);
                var tool =
                        permitted(context, entry).stream()
                                .filter(t -> t.name().equals(call.name()))
                                .findFirst()
                                .orElseThrow(SecurityException::new);
                if (!McpJsonDefaults.getSchemaValidator()
                        .validate(tool.inputSchema(), call.arguments())
                        .valid()) {
                    throw new IllegalArgumentException("Invalid MCP arguments");
                }
                var answer =
                        client.callTool(
                                new McpSchema.CallToolRequest(
                                        call.name().substring(prefix.length()), call.arguments()));
                if (Boolean.TRUE.equals(answer.isError()))
                    throw new CapabilityUnavailable("mcp_tool_error");
                var value =
                        JSON.writeValueAsString(
                                answer.structuredContent() != null
                                        ? answer.structuredContent()
                                        : answer.content());
                if (value.length() > 60000) throw new CapabilityUnavailable("mcp_result_limit");
                return value;
            } catch (SecurityException | CapabilityUnavailable failure) {
                throw failure;
            } catch (RuntimeException failure) {
                throw new CapabilityUnavailable("mcp_tool_error");
            }
        }
        throw new SecurityException();
    }
}
