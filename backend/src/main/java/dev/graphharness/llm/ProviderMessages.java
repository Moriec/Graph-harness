package dev.graphharness.llm;

import static dev.graphharness.turn.TurnLoop.*;

import dev.graphharness.kernel.ProviderTurnJournal;
import java.util.*;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

final class ProviderMessages {
    private static final JsonMapper JSON = JsonMapper.builder()
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final JsonMapper TOOL_SCHEMAS = JsonMapper.builder()
        .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
    private static final Pattern NAME = Pattern.compile("[a-zA-Z_][a-zA-Z0-9_]{0,63}");
    private static final TypeReference<Map<String,Object>> ARGS = new TypeReference<>() {};
    record Input(ArrayNode history, ArrayNode tools) {}

    static void validate(Request r) {
        if (r == null || r.requestId() == null || r.scope() == null || r.route() == null
                || r.deadline() == null || r.messages() == null || r.messages().isEmpty()
                || r.tools() == null || r.maxOutputTokens() <= 0) throw invalid();
        var s = r.scope();
        if (blank(s.projectId()) || blank(s.agentId()) || blank(s.sessionId()) || blank(s.runId())
                || s.taskId() != null && blank(s.taskId()) || blank(r.route().connectionId()) || blank(r.route().model())
                || r.route().effort() != null && blank(r.route().effort())) throw invalid();
    }

    static Input convert(Request r, ProviderTurnJournal journal) {
        var tools = JSON.createArrayNode();
        var names = new HashSet<String>();
        for (var tool : r.tools()) {
            if (tool == null || !validName(tool.name()) || !names.add(tool.name()) || tool.description() == null
                    || tool.inputSchema() == null || !"object".equals(tool.inputSchema().get("type"))) throw invalid();
            tools.addObject().put("type","function").putObject("function").put("name",tool.name())
                .put("description",tool.description()).set("parameters",TOOL_SCHEMAS.valueToTree(tool.inputSchema()));
        }
        var input = JSON.createArrayNode();
        var outstanding = new ArrayDeque<String>();
        var seen = new HashSet<String>();
        for (var m : r.messages()) {
            if (m == null || m.role() == null || !outstanding.isEmpty() && !"tool".equals(m.role())) throw invalid();
            switch (m.role()) {
                case "system", "user" -> {
                    if (blank(m.text()) || m.toolCalls()!=null || m.callId()!=null || m.status()!=null
                            || m.content()!=null || m.continuationRef()!=null) throw invalid();
                    input.addObject().put("role",m.role()).put("content",m.text());
                }
                case "assistant" -> {
                    if (m.toolCalls()==null || m.text()==null || m.text().isEmpty() && m.toolCalls().isEmpty()
                            || m.callId()!=null || m.status()!=null || m.content()!=null) throw invalid();
                    var nativeMessage = JSON.createObjectNode().put("role","assistant").put("content",m.text());
                    if (!m.toolCalls().isEmpty()) {
                        var calls = nativeMessage.putArray("tool_calls");
                        for (var call : m.toolCalls()) {
                            if (call==null || blank(call.callId()) || !seen.add(call.callId()) || !validName(call.name())
                                    || call.arguments()==null) throw invalid();
                            outstanding.add(call.callId());
                            calls.addObject().put("id",call.callId()).put("type","function").putObject("function")
                                .put("name",call.name()).put("arguments",JSON.writeValueAsString(call.arguments()));
                        }
                    }
                    input.add(m.continuationRef() == null ? nativeMessage : JSON.readTree(journal.restore(r,m)));
                }
                case "tool" -> {
                    if (blank(m.callId()) || !m.callId().equals(outstanding.pollFirst()) || m.content()==null
                            || m.text()!=null || m.toolCalls()!=null || m.continuationRef()!=null
                            || !("ok".equals(m.status()) || "error".equals(m.status()))) throw invalid();
                    String content = "error".equals(m.status()) ? JSON.createObjectNode().put("error",m.content()).toString() : m.content();
                    input.addObject().put("role","tool").put("tool_call_id",m.callId()).put("content",content);
                }
                default -> throw invalid();
            }
        }
        if (!outstanding.isEmpty()) throw invalid();
        return new Input(input,tools.isEmpty() ? null : tools);
    }

    static Message assistant(Request r, JsonNode nativeReply, Telemetry telemetry) {
        var calls = new ArrayList<Call>();
        var allowed = new HashSet<String>();
        r.tools().forEach(tool -> allowed.add(tool.name()));
        var used = new HashSet<String>();
        r.messages().stream().filter(m -> m.toolCalls()!=null).forEach(m -> m.toolCalls().forEach(c -> used.add(c.callId())));
        var advertised = nativeReply.path("tool_calls");
        var bad = new GatewayFailure("invalid_response","sent",telemetry);
        if (!advertised.isMissingNode() && !advertised.isNull() && !advertised.isArray()) throw bad;
        for (var call : advertised) {
            var id = call.path("id").stringValue("");
            var f = call.path("function");
            var name = f.path("name").stringValue("");
            if (blank(id) || !used.add(id) || !"function".equals(call.path("type").stringValue(""))
                    || !allowed.contains(name)) throw bad;
            try {
                var args = JSON.readTree(f.path("arguments").stringValue(""));
                if (args == null || !args.isObject()) throw bad;
                calls.add(new Call(id,name,JSON.convertValue(args,ARGS)));
            } catch (JacksonException invalidArguments) { throw bad; }
        }
        if (!nativeReply.path("refusal").stringValue("").isBlank())
            throw new GatewayFailure("model_refusal","sent",telemetry);
        var text = nativeReply.path("content").stringValue("");
        if (text.isBlank() && calls.isEmpty()) throw bad;
        boolean privateFields = nativeReply.propertyNames().stream()
            .anyMatch(k -> !Set.of("role","content","tool_calls").contains(k) && !nativeReply.path(k).isNull());
        return Message.assistant(text,calls,privateFields || !calls.isEmpty() ? UUID.randomUUID().toString() : null);
    }

    private static boolean validName(String name) { return name != null && NAME.matcher(name).matches(); }
    private static boolean blank(String s) { return s==null || s.isBlank(); }
    private static GatewayFailure invalid() { return new GatewayFailure("invalid_request","not_sent",Telemetry.unknown()); }
}
