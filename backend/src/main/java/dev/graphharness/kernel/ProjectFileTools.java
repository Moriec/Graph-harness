package dev.graphharness.kernel;

import dev.graphharness.sandbox.ContainerRunner;
import dev.graphharness.sandbox.WorkspaceTools;
import dev.graphharness.turn.TurnLoop.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

final class ProjectFileTools implements AgentCapability {
    private final RunWorkspace manager;
    private final KernelStore store;
    ProjectFileTools(RunWorkspace manager, KernelStore store) {
        this.manager = manager;
        this.store = store;
    }

    private static Tool tool(String name,String description,String... fields) {
        var properties = new LinkedHashMap<String,Object>();
        for (String field : fields) properties.put(field,Map.of("type","string"));
        return new Tool(name,description,Map.of("type","object","properties",properties,
                "required",List.of(fields),"additionalProperties",false));
    }

    private static final List<Tool> TOOLS = List.of(
        tool("file_tree","List one directory of the current run copy","path"),
        tool("file_read","Read a specific file path, including a proposed new file in an existing directory, "
            + "to obtain its contextId, root-to-leaf instructions and selected skills. Directories return guidance.","path"),
        tool("file_edit", "Replace the whole file or an exact fragment that occurs once. Supply contextId from file_read, "
            + "the original text in before, and the replacement in after. To create a missing file, read its intended "
            + "path first, then use an empty before and the full contents in after.", "path", "contextId", "before", "after")
    );

    public List<Tool> tools(Context context) {
        if (context.run() == null || context.project().directory() == null) return List.of();
        var grants = strings(context.agent(),"permissions");
        return TOOLS.stream().filter(t -> grants.contains(t.name()))
                .filter(t -> !"file_edit".equals(t.name()) || grants.contains("file_read")).toList();
    }

    public String execute(Context context,Call call) {
        Tool definition = tools(context).stream().filter(t -> t.name().equals(call.name())).findFirst()
            .orElseThrow(SecurityException::new);
        var properties = (Map<?,?>) definition.inputSchema().get("properties");
        if (!properties.keySet().equals(call.arguments().keySet())
                || call.arguments().values().stream().anyMatch(a -> !(a instanceof String))) {
            throw new IllegalArgumentException("Invalid file arguments");
        }
        String path = (String)call.arguments().get("path");
        try {
            var checkout = manager.prepare(context.project(),context.run());
            var files = new WorkspaceTools(new ContainerRunner(checkout.directory()),checkout.copy(),
                    Set.copyOf(strings(context.agent(),"permissions")),strings(context.agent(),"skillRefs"),
                    context.agent().has("fileRoots") ? strings(context.agent(),"fileRoots") : List.of("."));
            synchronized (checkout.lock()) {
                return switch (call.name()) {
                case "file_tree" -> files.tree(path).toString();
                case "file_read" -> {
                    var value = (ObjectNode)files.read(path);
                    if ("directory".equals(value.path("kind").asString(""))) yield value.toString();
                    String id = digest(value.toString());
                    yield value.put("contextId",id).toString();
                }
                case "file_edit" -> {
                    store.database().read(c -> {
                        RunDelegation.requireWriter(c, context.project().id(), context.run().id(), context.scope().sessionId());
                        return null;
                    });
                    var current = files.read(path);
                    if ("directory".equals(current.path("kind").asString(""))
                            || !digest(current.toString()).equals(call.arguments().get("contextId"))) {
                        throw new IllegalArgumentException("File or instructions changed");
                    }
                    String before = (String)call.arguments().get("before");
                    String after = (String)call.arguments().get("after");
                    if ("missing".equals(current.path("kind").asString(""))) {
                        yield files.create(path, before, after).toString();
                    }
                    yield files.edit(path, before, after, digest(current.path("text").asString())).toString();
                }
                default -> throw new SecurityException();
                };
            }
        } catch (IOException e) {
            throw new IllegalStateException("File executor unavailable",e);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("File executor interrupted",stopped);
        }
    }

    private static List<String> strings(JsonNode agent,String property) {
        return agent.path(property).valueStream().map(n -> n.asString("")).toList();
    }
    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
