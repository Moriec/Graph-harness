package dev.graphharness.llm;

import static dev.graphharness.turn.TurnLoop.*;
import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class ProviderMessagesTest {
    private final JsonMapper json = new JsonMapper();
    private final Request request = new Request(UUID.randomUUID(), new Scope("p","r","a","s",null),
        new Route("c","m",null), List.of(Message.user("hi")),
        List.of(new Tool("lookup", "Read a public value",Map.of("type","object"))), 32,Instant.now().plusSeconds(10));

    @Test void writesToolSchemaFieldsInKeyOrderAtEveryDepth() {
        var choice = new LinkedHashMap<String,Object>();
        choice.put("type", "string");
        choice.put("enum", List.of("z", "a"));
        var schema = new LinkedHashMap<String,Object>();
        schema.put("type", "object");
        schema.put("required", List.of("z", "a"));
        schema.put("properties", Map.of("z", Map.of("anyOf", List.of(choice)), "a", Map.of("type", "number")));
        var tools = List.of(new Tool("z_lookup", "First tool", schema), request.tools().getFirst());
        var input = new Request(request.requestId(), request.scope(), request.route(), request.messages(),
            tools, request.maxOutputTokens(), request.deadline());

        var wireTools = ProviderMessages.convert(input, null).tools();
        assertEquals("z_lookup", wireTools.at("/0/function/name").asString());
        assertEquals("lookup", wireTools.at("/1/function/name").asString());
        assertEquals("""
            {"properties":{"a":{"type":"number"},"z":{"anyOf":[{"enum":["z","a"],"type":"string"}]}},"required":["z","a"],"type":"object"}""",
            wireTools.at("/0/function/parameters").toString());
    }

    @Test void exposesOnlyDeclaredCallsAndRetainsProviderItemsPrivately() {
        var nativeReply = json.readTree("""
            {"role":"assistant","content":null,"private_signature":"example","tool_calls":[
               {"id":"call-1","type":"function","function":{"name":"lookup","arguments":"{}"}}]}
            """);
        var reply = ProviderMessages.assistant(request,nativeReply,Telemetry.unknown());
        assertEquals("call-1",reply.toolCalls().getFirst().callId());
        assertNotNull(reply.continuationRef());
        assertFalse(json.writeValueAsString(reply).contains("private_signature"));
        var changed = nativeReply.deepCopy();
        ((tools.jackson.databind.node.ObjectNode)changed.at("/tool_calls/0/function")).put("name","absent");
        assertThrows(GatewayFailure.class, () -> ProviderMessages.assistant(request,changed,Telemetry.unknown()));
    }
}
