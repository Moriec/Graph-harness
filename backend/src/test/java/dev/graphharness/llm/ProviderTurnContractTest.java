package dev.graphharness.llm;

import static dev.graphharness.turn.TurnLoop.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import com.sun.net.httpserver.HttpServer;
import dev.graphharness.kernel.*;
import java.net.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.function.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;

class ProviderTurnContractTest {
    @TempDir Path temp;
    final JsonMapper json=new JsonMapper();

    @Test void contractExamplesRoundTripOneToolThroughTheProviderAndSurviveRestart() throws Exception {
        var examples=json.readTree(Files.readString(Path.of("..","protocol","llm-turn-v1.examples.json")));
        var store=new KernelStore(temp.resolve("kernel.sqlite"));
        var accounting=new GatewayAccounting(store);
        var client=new LiteLlmClient(accounting);
        var wire=new ArrayList<JsonNode>();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                var physical=json.readTree(exchange.getRequestBody());
                synchronized (wire) { wire.add(physical); }
                var answer=json.createObjectNode().put("model","test-model");
                boolean first=wire.size()==1;
                answer.put("id",first ? "test-physical-1" : "test-physical-2");
                var choice=answer.putArray("choices").addObject().put("finish_reason",first ? "tool_calls" : "stop");
                var m=choice.putObject("message").put("role","assistant");
                if(first) {
                    m.putNull("content").put("provider_signature","private-example");
                    m.putArray("tool_calls").addObject().put("id","call-1").put("type","function")
                        .putObject("function").put("name","list_peers").put("arguments","{}");
                } else m.put("content",examples.at("/steps/1/reply/message/text").asString());
                var usage=answer.putObject("usage").put("prompt_tokens",first ? 100 : 140).put("completion_tokens",first ? 12 : 18);
                if(first) usage.putObject("prompt_tokens_details").put("cached_tokens",20);
                var bytes=json.writeValueAsBytes(answer);
                exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var proxy=mock(ManagedLiteLlm.class);
            var endpoint=new ManagedLiteLlm.Endpoint(URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/v1/"),"unit-test");
            when(proxy.withProxy(any(),any(),any())).thenAnswer(call -> {
                Supplier<ManagedLiteLlm.Plan<LlmSettings.Target>> prepare=call.getArgument(0);
                Function<ManagedLiteLlm.Route<LlmSettings.Target>,Reply> operation=call.getArgument(1);
                return operation.apply(new ManagedLiteLlm.Route<>(endpoint,prepare.get().target()));
            });
            var settings=new LlmSettings(new LlmStore("",""),mock(ChatGptDeviceSession.class),proxy);
            var key=settings.addApiKey("test","fake-key",LlmSettings.Provider.OPENAI);
            settings.saveRole(UUID.randomUUID(),"test",key.id(),"test-model");
            var gateway=new ProviderTurnGateway(settings,proxy,client,new ProviderTurnJournal(store));
            var first=json.treeToValue(examples.at("/steps/0/request"),Request.class);
            var route=new Route(key.id(),"test-model","low");
            var deadline=Instant.now().plusSeconds(30);
            var denied=new Request(UUID.randomUUID(),first.scope(),route,first.messages(),first.tools(),256,deadline);
            assertEquals("budget_policy_missing",assertThrows(GatewayFailure.class,()->gateway.complete(denied)).code);
            assertTrue(wire.isEmpty());
            for(var p: examples.path("budgetPolicies")) accounting.register(json.treeToValue(p,GatewayAccounting.BudgetPolicy.class));
            accounting.putRoute(new GatewayAccounting.RoutePolicy(key.id(),"test-model",Instant.EPOCH,512,null));
            var request=new Request(first.requestId(),first.scope(),route,first.messages(),first.tools(),256,deadline);
            var one=gateway.complete(request);
            assertEquals(new Usage(100L,20L,12L),one.telemetry().usage());
            var second=json.treeToValue(examples.at("/steps/1/request"),Request.class);
            var history=new ArrayList<>(second.messages());
            history.set(2,one.message());
            var restarted=new ProviderTurnGateway(settings,proxy,client,new ProviderTurnJournal(store));
            assertEquals(one,restarted.complete(request));
            var other=new Scope("alien","other-run","a","other-session",null);
            assertEquals("continuation_unavailable",assertThrows(GatewayFailure.class,()->restarted.complete(
                new Request(UUID.randomUUID(),other,route,history,second.tools(),256,deadline))).code);
            assertEquals(1,wire.size());
            var result=restarted.complete(new Request(second.requestId(),second.scope(),route,history,second.tools(),256,deadline));
            assertEquals(examples.at("/steps/1/reply/message/text").asString(),result.message().text());
            assertEquals(new Usage(140L,null,18L),result.telemetry().usage());
            assertEquals("private-example",wire.get(1).at("/messages/2/provider_signature").asString());
            assertEquals("call-1",wire.get(1).at("/messages/3/tool_call_id").asString());
            assertEquals(2,wire.size());
            assertEquals(2,accounting.entries().size());
        } finally { client.close(); server.stop(0); }
    }
}
