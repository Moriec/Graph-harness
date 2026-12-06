package dev.graphharness.kernel;

import static org.junit.jupiter.api.Assertions.*;

import dev.graphharness.turn.TurnLoop.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.util.*;

class ContextWindowTest {
    @TempDir Path temp;
    final JsonMapper json = new JsonMapper();

    @Test
    void preservesMultipleCurrentToolRepliesInsideSerializedBudget() {
        var calls = List.of(new Call("a", "foo", Map.of()), new Call("b", "bar", Map.of()));
        var messages =
                List.of(
                        new Message("tool", null, null, null, "stray", "ok", "orphan"),
                        Message.user("continue"),
                        Message.assistant("", calls, "handle"),
                        new Message("tool", null, null, null, "a", "ok", "🪐\n".repeat(900)),
                        new Message("tool", null, null, null, "b", "ok", "\"漢".repeat(900)));
        var r =
                new Request(
                        UUID.randomUUID(),
                        new Scope("p", "r", "a", "s", null),
                        new Route("demo", "m", null),
                        messages,
                        List.of(),
                        100,
                        java.time.Instant.now().plusSeconds(10));
        var fitted = new ContextWindow(1300).fit(r);
        assertTrue(json.writeValueAsBytes(fitted.request()).length <= 1300);
        var selected = fitted.request().messages();
        assertEquals(4, selected.size());
        assertEquals("handle", selected.get(1).continuationRef());
        assertEquals("a", selected.get(2).callId());
        assertEquals("b", selected.get(3).callId());
        for (var result : selected.subList(2, 4)) {
            assertTrue(result.content().contains("full result"));
            assertTrue(result.content().codePoints().noneMatch(n -> n >= 0xd800 && n <= 0xdfff));
        }
    }

    @Test
    void resumesBoundedSessionAndRetainsScopedSourceHistory() throws Exception {
        var db = temp.resolve("context.sqlite");
        var store = new KernelStore(db);
        var repo = java.nio.file.Files.createDirectory(temp.resolve("repo"));
        KernelStoreTest.initGit(repo);
        var project = store.openProject(repo.toString());
        String id = project.id();
        var g = store.snapshot(id).graph();
        var agent = json.createObjectNode().put("id", "research").put("name", "Research");
        agent.putObject("route").put("model", "demo").put("connectionId", "managed");
        store.saveGraph(
                id,
                new KernelModels.SaveGraph(
                        "grant", g.revision(), "research", List.of(agent), List.of()));
        var run =
                store.startRun(
                        id,
                        new KernelModels.StartRun(
                                "run", "Measure delay", List.of("retain artifacts"), null));
        String session = run.entrySessionId();
        var other =
                store.openRunSession(
                        id, run.id(), new KernelModels.OpenSession("other", "research"));
        store.appendMessage(
                id,
                other.id(),
                new KernelModels.AppendMessage("foreign", "user", "PRIVATE OTHER SESSION"));
        store.appendMessage(
                id,
                session,
                new KernelModels.AppendMessage(
                        "decision",
                        "user",
                        "Решили использовать SQLite WAL. Источник: artifacts/report.md"));
        store.appendMessage(
                id,
                session,
                new KernelModels.AppendMessage("question", "user", "Какой порог задержки?"));
        for (int i = 0; i < 40; i++)
            store.appendMessage(
                    id,
                    session,
                    new KernelModels.AppendMessage(
                            "m" + i, "user", "ordinary history " + i + "x".repeat(220)));
        var restarted = new KernelStore(db);
        var turns =
                new SessionTurns(
                        restarted,
                        r -> {
                            String batch = json.writeValueAsString(r.messages());
                            assertTrue(r.messages().getFirst().text().contains("Graph Harness"));
                            assertTrue(r.messages().get(1).text().contains("Goal: Measure delay"));
                            assertTrue(json.writeValueAsBytes(r).length <= 2300);
                            assertTrue(batch.contains("Решили использовать SQLite WAL"));
                            assertTrue(batch.contains("Какой порог задержки?"));
                            assertTrue(batch.contains("artifacts/report.md"));
                            assertTrue(batch.contains("Новый критерий 10 мс"));
                            assertFalse(batch.contains("PRIVATE OTHER SESSION"));
                            return new Reply(
                                    r.requestId(),
                                    Message.assistant("10 мс", List.of(), null),
                                    Telemetry.unknown());
                        },
                        List.of(),
                        2300);
        assertEquals(
                "10 мс",
                turns.execute(
                                id,
                                session,
                                new SessionTurns.Input("continue", "Новый критерий 10 мс"))
                        .text());
        assertTrue(
                turns.history(id, session).stream()
                        .anyMatch(
                                m -> m.text() != null && m.text().contains("ordinary history 0")));
        var compacted =
                restarted.events(id, null).events().stream()
                        .filter(e -> e.type().equals("session.context_compacted"))
                        .toList();
        assertFalse(compacted.isEmpty());
        assertEquals(session, compacted.getLast().data().path("sessionId").asString());
        assertThrows(KernelProblem.class, () -> turns.history("other-project", session));
    }
}
