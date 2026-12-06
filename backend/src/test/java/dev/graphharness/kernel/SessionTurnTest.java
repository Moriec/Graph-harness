package dev.graphharness.kernel;

import static org.junit.jupiter.api.Assertions.*;

import dev.graphharness.turn.TurnLoop;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class SessionTurnTest {
    @TempDir Path temp;

    @Test void handoffAndReviewTurnsExposeNoToolsEvenWhenAnAgentHasGrants() {
        var store = new KernelStore(temp.resolve("kernel.sqlite"));
        var project = store.openPersonal();
        String id = store.snapshot(project.id()).graph().entryAgentId();
        var agent = new JsonMapper().createObjectNode().put("id", id).put("name", "Reviewer");
        agent.putObject("route").put("model", "demo").put("connectionId", "fixture");
        agent.putArray("permissions").add("read_goal");
        store.saveGraph(project.id(), new KernelModels.SaveGraph("grant", 1L, id, List.of(agent), List.of()));
        var service = new SessionTurns(store, request -> {
            assertTrue(request.tools().isEmpty());
            return new TurnLoop.Reply(request.requestId(), TurnLoop.Message.assistant("Reviewed", List.of(), null),
                TurnLoop.Telemetry.unknown());
        });
        var result = service.executeDelegatedReadOnly(project.id(), project.personalSessionId(),
            new SessionTurns.Input("review", "Review the supplied evidence."));
        assertEquals("completed", result.state());
        assertEquals("Reviewed", result.text());
        assertEquals(1, result.trace().size());
    }

    @Test void personalSessionKeepsNativeHistoryAndCommandResultAfterRestart() {
        var path = temp.resolve("kernel.sqlite");
        var store = new KernelStore(path);
        var project = store.openPersonal();
        var scope = store.snapshot(project.id());
        var json = new JsonMapper();
        var agent = json.createObjectNode().put("id",scope.graph().entryAgentId()).put("name","Test");
        agent.put("instructions", "Personal role instructions");
        agent.putObject("route").put("connectionId","fixture").put("model","demo");
        agent.putArray("permissions").add("list_peers").add("read_goal");
        store.saveGraph(project.id(),new KernelModels.SaveGraph("config",1L,scope.graph().entryAgentId(),List.of(agent), List.of()));
        var calls = new AtomicInteger();
        var demo = new DemoTurnGateway();
        var service = new SessionTurns(store,r -> {
            calls.incrementAndGet();
            var first = r.messages().getFirst();
            assertEquals("system", first.role());
            assertTrue(first.text().contains("Graph Harness"));
            assertTrue(first.text().contains(".git"));
            assertEquals("Personal role instructions", r.messages().get(1).text());
            assertEquals(1L, r.messages().stream().filter(first::equals).count());
            return demo.complete(r);
        });
        var input = new SessionTurns.Input("cmd-1","What is my goal?");
        var result = service.execute(project.id(), project.personalSessionId(),input);
        assertEquals("completed", result.state());
        assertEquals(2,calls.get());
        assertEquals(2,result.trace().size());
        var saved = new SessionTurns(new KernelStore(path),r -> { throw new AssertionError("Replayed gateway"); });
        assertEquals(result,saved.execute(project.id(),project.personalSessionId(),input));
        assertEquals(2,store.messages(project.id(),project.personalSessionId()).size());
        assertEquals(List.of("user","assistant","tool","tool","assistant"),
            saved.history(project.id(),project.personalSessionId()).stream().map(TurnLoop.Message::role).toList());
        assertThrows(KernelProblem.class,()->saved.execute(project.id(),project.personalSessionId(),new SessionTurns.Input("cmd-1","changed")));
        assertThrows(KernelProblem.class,()->saved.history("foreign",project.personalSessionId()));
    }

    @Test void routeRevokedDuringGatewayCallStopsAllToolDispatch() {
        var store = new KernelStore(temp.resolve("kernel.sqlite"));
        var project = store.openPersonal();
        String id = store.snapshot(project.id()).graph().entryAgentId();
        var agent = new JsonMapper().createObjectNode().put("id",id).put("name","Test");
        agent.putObject("route").put("model","demo").put("connectionId","fixture");
        agent.putArray("permissions").add("read_goal");
        store.saveGraph(project.id(),new KernelModels.SaveGraph("grant",1L,id,List.of(agent), List.of()));
        var service = new SessionTurns(store,r -> {
            agent.remove("route");
            store.saveGraph(project.id(),new KernelModels.SaveGraph("revoke",2L,id,List.of(agent), List.of()));
            return new DemoTurnGateway().complete(r);
        });
        var result = service.execute(project.id(),project.personalSessionId(),new SessionTurns.Input("cmd","question"));
        assertEquals("permission_denied",result.state());
        assertTrue(service.history(project.id(),project.personalSessionId()).stream().noneMatch(m -> m.role().equals("tool")));
    }
}
