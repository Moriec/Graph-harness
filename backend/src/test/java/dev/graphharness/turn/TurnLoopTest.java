package dev.graphharness.turn;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static dev.graphharness.turn.TurnLoop.*;

class TurnLoopTest {
    final Scope scope = new Scope("p", "r", "a", "s", null);
    final Route route = new Route("connection", "model", null);
    final List<Message> history = List.of(Message.user("Check the graph"));
    final Map<String,Object> emptySchema = Map.of("type","object","properties", Map.of(), "additionalProperties",false);
    final List<Tool> tools = List.of(new Tool("peers","Neighbours",emptySchema), new Tool("goal","Current goal",emptySchema));
    final List<Request> sent = new ArrayList<>();
    final List<String> executed = new ArrayList<>();

    @Test void feedsBothResultsAndContinuationBackToSameSession() {
        var requests = new AtomicInteger();
        Gateway gateway = request -> {
            sent.add(request);
            Message answer = requests.getAndIncrement() == 0
                ? Message.assistant("", List.of(new Call("c1","peers",Map.of()),new Call("c2","goal",Map.of())), "opaque")
                : Message.assistant("Finished", List.of(), null);
            return new Reply(request.requestId(), answer, Telemetry.unknown());
        };
        var loop = new TurnLoop(gateway);
        var result = loop.run(scope,route,history,new Permissions(), ignored -> {}, ()->false,Instant.now().plusSeconds(30),5,256);
        assertEquals("completed", result.state());
        assertEquals(List.of("peers","goal"), executed);
        var messages = sent.getLast().messages();
        assertEquals("opaque", messages.get(1).continuationRef());
        assertEquals("c1",messages.get(2).callId());
        assertEquals("c2",messages.get(3).callId());
        assertNotEquals(sent.getFirst().requestId(),sent.getLast().requestId());
    }

    class Permissions implements Tools {
        public List<Tool> allowed(Scope s) { return tools; }
        public String executeAuthorized(Scope s, Call c) {
            if (!c.arguments().isEmpty()) throw new IllegalArgumentException("Invalid arguments");
            executed.add(c.name());
            return "result " + c.name();
        }
    }

    @Test void rejectsReplayedCallAndRevocation() {
        Call duplicate = new Call("c1","peers",Map.of());
        var loop = new TurnLoop(r -> new Reply(r.requestId(), Message.assistant("",List.of(duplicate),null),Telemetry.unknown()));
        var result = loop.run(scope,route,history,new Permissions(), ignored -> {}, ()->false,Instant.now().plusSeconds(30),5,256);
        assertEquals("invalid_response",result.state());
        assertEquals(List.of("peers"),executed);
        executed.clear();
        var revoked = new Permissions() {
            int reads;
            @Override public List<Tool> allowed(Scope s) { return reads++ == 0 ? tools : List.of(); }
        };
        result = loop.run(scope,route,history,revoked, ignored -> {}, ()->false,Instant.now().plusSeconds(30),5,256);
        assertEquals("permission_denied", result.state());
        assertTrue(executed.isEmpty());
    }

    @Test void recordsBudgetAndUnknownDispatchWithoutRetry() {
        for (String dispatch : List.of("not_sent", "unknown")) {
            var trace = new ArrayList<Trace>();
            var loop = new TurnLoop(request -> {
                throw new GatewayFailure("budget_exhausted", dispatch, new Telemetry("m",null,new Usage(null,null,null), List.of()));
            });
            var result = loop.run(scope,route,history,new Permissions(),trace::add,()->false,
                    Instant.now().plusSeconds(5),5,256);
            assertEquals(dispatch.equals("unknown") ? "outcome_unknown" : "budget_exhausted",result.state());
            assertEquals(1,trace.size());
            assertEquals("m",trace.getFirst().telemetry().model());
        }
    }

    @Test void stopsAfterCancellationAndKeepsToolFailureOutOfGatewayErrors() {
        var flag = new java.util.concurrent.atomic.AtomicBoolean(false);
        var loop = new TurnLoop(r -> {
            flag.set(true);
            return new Reply(r.requestId(), Message.assistant("",List.of(new Call("i","peers",Map.of("extra",1)), new Call("skipped","goal",Map.of())),null),Telemetry.unknown());
        });
        var result = loop.run(scope,route,history,new Permissions(),ignored->{},flag::get,Instant.now().plusSeconds(5),1,256);
        assertEquals("cancelled",result.state());
        result = loop.run(scope,route,history,new Permissions(),ignored->{},()->false,Instant.now().plusSeconds(5),1,256);
        assertEquals("tool_error",result.state());
        assertEquals("error",result.messages().getLast().status());
        assertEquals("skipped",result.messages().getLast().callId());
        assertTrue(executed.isEmpty());
    }
}
