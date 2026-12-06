package dev.graphharness.kernel;

import static org.junit.jupiter.api.Assertions.*;

import dev.graphharness.turn.TurnLoop.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.json.JsonMapper;

import java.nio.file.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

class CommandGateTest {
    @TempDir Path temp;
    final AtomicInteger effects = new AtomicInteger();
    final AtomicInteger reviews = new AtomicInteger();

    @Test
    void ownerGrantIsScopedSingleUseAndInvalidatedByPolicyChange() throws Exception {
        var store = new KernelStore(temp.resolve("kernel.sqlite"));
        var project = store.openPersonal();
        var agent =
                new JsonMapper()
                        .createObjectNode()
                        .put("id", store.snapshot(project.id()).graph().entryAgentId())
                        .put("name", "Test");
        agent.putArray("permissions").add("run_command");
        store.saveGraph(
                project.id(),
                new KernelModels.SaveGraph(
                        "config", 1L, agent.path("id").asString(), List.of(agent), List.of()));
        var run =
                store.startRun(
                        project.id(), new KernelModels.StartRun("run", "goal", List.of(), null));
        var gate =
                new CommandGate(
                        store,
                        (scope, op, guard) -> {
                            guard.run();
                            effects.incrementAndGet();
                            return "exit 0";
                        },
                        (context, policy, op) -> {
                            reviews.incrementAndGet();
                            return new CommandGate.Verdict("approve", "reviewed");
                        });
        var ctx =
                new AgentCapability.Context(
                        new Scope(
                                project.id(),
                                run.id(),
                                agent.path("id").asString(),
                                run.entrySessionId(),
                                null),
                        project,
                        run,
                        agent, null);
        var exact = new CommandGate.Operation("BASH", ".", "pwd");
        var blocked = new CommandGate.Operation("POWERSHELL", ".", "Remove-Item example");
        var rules =
                new CommandGate.Policy(
                        0,
                        List.of(exact),
                        List.of(blocked),
                        List.of(),
                        "owner",
                        null,
                        false,
                        false);
        gate.setPolicy(project.id(), rules);
        assertEquals("done", gate.submit(ctx, "known", exact).state());
        assertEquals("denied", gate.submit(ctx, "denied", blocked).state());
        var other = new CommandGate.Operation("BASH", ".", "ls");
        var waiting = gate.submit(ctx, "unknown", other);
        assertEquals("owner", waiting.state());
        assertEquals(0, reviews.get());
        assertThrows(KernelProblem.class, () -> gate.decide("foreign", waiting.id(), true));
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = pool.submit(() -> gate.decide(project.id(), waiting.id(), true));
            var b = pool.submit(() -> gate.decide(project.id(), waiting.id(), true));
            a.get();
            b.get();
        }
        assertEquals(2, effects.get());
        var stale = gate.submit(ctx, "pending", other);
        gate.setPolicy(
                project.id(),
                new CommandGate.Policy(
                        1, List.of(), List.of(), List.of(), "owner", null, false, false));
        assertEquals("stale", gate.decide(project.id(), stale.id(), true).state());
        assertEquals(2, effects.get());
        // A reviewer can auto-approve only an operation the owner explicitly delegated.
        gate.setPolicy(
                project.id(),
                new CommandGate.Policy(
                        2,
                        List.of(),
                        List.of(blocked),
                        List.of(other),
                        "review",
                        "reviewer",
                        true,
                        false));
        assertEquals("done", gate.submit(ctx, "delegated", other).state());
        assertEquals("owner", gate.submit(ctx, "requires-owner", exact).state());
        assertEquals("denied", gate.submit(ctx, "forbidden", blocked).state());
        assertEquals(2, reviews.get());
        assertEquals(3, effects.get());
    }
}
