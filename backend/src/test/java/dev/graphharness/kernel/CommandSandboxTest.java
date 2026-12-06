package dev.graphharness.kernel;

import static dev.graphharness.turn.TurnLoop.*;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.json.JsonMapper;

import java.nio.file.*;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

@EnabledIfEnvironmentVariable(named = "HARNESS_COMMAND_TEST", matches = "1")
class CommandSandboxTest {
    @TempDir Path temp;

    @Test
    void runsAllowedBashAndReviewsPowerShellInDedicatedSession() throws Exception {
        Path repo = Files.createDirectory(temp.resolve("repo"));
        git(repo, "init", "-b", "main");
        Files.createDirectory(repo.resolve("src"));
        Files.writeString(repo.resolve("src/test.txt"), "ok");
        git(repo, "add", ".");
        git(
                repo,
                "-c",
                "user.name=fixture",
                "-c",
                "user.email=fixture@example.invalid",
                "commit",
                "-m",
                "fixture");
        var store = new KernelStore(temp.resolve("kernel.sqlite"));
        var project = store.openProject(repo.toString());
        var json = new JsonMapper();
        var agent = json.createObjectNode().put("id", "a").put("name", "Developer");
        agent.putArray("permissions").add("run_command");
        var reviewer = json.createObjectNode().put("id", "b").put("name", "Reviewer");
        reviewer.putArray("permissions").add("review_command");
        reviewer.putObject("route").put("model", "demo").put("connectionId", "fixture");
        store.saveGraph(
                project.id(),
                new KernelModels.SaveGraph("config", 0L, "a", List.of(agent, reviewer), List.of()));
        var run =
                store.startRun(
                        project.id(), new KernelModels.StartRun("run", "goal", List.of(), null));
        var calls = new AtomicInteger();
        Gateway gateway =
                request -> {
                    calls.incrementAndGet();
                    assertTrue(request.messages().getFirst().text().contains("Graph Harness"));
                    assertTrue(request.messages().get(1).text().contains("Reply only with review_command"));
                    assertNotEquals(run.entrySessionId(), request.scope().sessionId());
                    assertEquals(
                            List.of("review_command"),
                            request.tools().stream().map(Tool::name).toList());
                    return new Reply(
                            request.requestId(),
                            Message.assistant(
                                    "",
                                    List.of(
                                            new Call(
                                                    "r",
                                                    "review_command",
                                                    Map.of(
                                                            "decision",
                                                            "approve",
                                                            "reason",
                                                            "Read-only fixture check"))),
                                    null),
                            Telemetry.unknown());
                };
        var gate =
                new CommandGate(
                        store,
                        CommandCapability.sandbox(store, new RunWorkspace(temp.resolve("data"))),
                        CommandCapability.reviewer(store, gateway));
        var bash = new CommandGate.Operation("BASH", "src", "cat test.txt");
        var pwsh = new CommandGate.Operation("POWERSHELL", "src", "Get-Content test.txt");
        gate.setPolicy(
                project.id(),
                new CommandGate.Policy(
                        0, List.of(bash), List.of(), List.of(pwsh), "review", "b", true, true));
        var scope = new Scope(project.id(), run.id(), "a", run.entrySessionId(), null);
        var context = new AgentCapability.Context(scope, project, run, agent, null);
        for (var operation : List.of(bash, pwsh)) {
            var ticket = gate.submit(context, operation.shell(), operation);
            assertEquals("done", ticket.state());
            var report = json.readTree(ticket.output());
            assertEquals(0, report.path("exitCode").asInt());
            assertEquals("ok", report.path("output").asString().trim());
        }
        assertEquals(1, calls.get());
    }

    private static void git(Path repo, String... args) throws Exception {
        var cmd = new java.util.ArrayList<>(List.of("git", "-C", repo.toString()));
        cmd.addAll(List.of(args));
        var process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output =
                new String(
                        process.getInputStream().readAllBytes(),
                        java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
    }
}
