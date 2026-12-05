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
