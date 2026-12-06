package dev.graphharness.kernel;

import static dev.graphharness.turn.TurnLoop.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.graphharness.sandbox.ContainerRunner;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

class RunDelegationTest {
    @TempDir Path temp;
    final JsonMapper json = new JsonMapper();
    Path repo;
    KernelStore store;
    KernelBoard board;
    AcceptanceStore acceptance;
    RunWorkspace workspaces;
    String project, run;

    @BeforeEach void setup() throws Exception {
        repo = Files.createDirectory(temp.resolve("repo"));
        git("init", "-b", "main");
        Files.writeString(repo.resolve("answer"), "pending\n");
        Files.writeString(repo.resolve(".gitignore"), "private-marker\n");
        git("add", "answer", ".gitignore");
        git("-c", "user.name=owner", "-c", "user.email=owner@example.invalid", "commit", "-m", "initial");
        store = new KernelStore(temp.resolve("db"));
        board = new KernelBoard(store);
        acceptance = new AcceptanceStore(store);
        workspaces = new RunWorkspace(temp.resolve("data"));
        project = store.openProject(repo.toString()).id();
        var agent = json.createObjectNode().put("id", "developer").put("name", "Developer");
        agent.putObject("route").put("connectionId", "test").put("model", "test-model");
        agent.putArray("permissions").add("file_read").add("file_edit").add("read_goal").add("run_command");
        store.saveGraph(project, new KernelModels.SaveGraph("graph", 0L, "developer", List.of(agent), List.of()));
        run = store.startRun(project, new KernelModels.StartRun("run", "Repair answer", List.of("answer is correct"), null)).id();
    }

    private SessionTurns turns(Gateway gateway) {
        return new SessionTurns(store, gateway, List.of(new ProjectFileTools(workspaces, store)));
    }

    @Test void noDispatchOnReadsOrReplayAndNoPassForTextOnly() {
        var work = new ArrayList<Runnable>();
        var requests = new AtomicInteger();
        var service = new RunDelegation(store, board, acceptance, turns(request -> {
            requests.incrementAndGet();
            assertEquals(List.of("file_read", "file_edit"), request.tools().stream().map(Tool::name).toList());
            return new Reply(request.requestId(), Message.assistant("I fixed it!", List.of(), null), Telemetry.unknown());
        }), workspaces, (checkout, script) -> { throw new AssertionError("Check ran without an edit"); }, work::add);
        var input = new RunDelegation.Start("start", "developer", "true");
        assertEquals("idle", service.status(project, run).state());
        var queued = service.start(project, run, input);
        assertEquals(queued, service.start(project, run, input));
        assertEquals("delegation_exists", assertThrows(KernelProblem.class, () -> service.start(project, run,
            new RunDelegation.Start("different", "developer", "true"))).code);
        assertEquals("session_reserved", assertThrows(KernelProblem.class, () ->
            board.complete(project, queued.taskId(), "manual-complete", queued.sessionId(), "done")).code);
        assertEquals("session_reserved", assertThrows(KernelProblem.class, () ->
            board.proposeTransfer(project, queued.taskId(), "manual-transfer", queued.sessionId(), "developer")).code);
        assertEquals("workspace_reserved", assertThrows(KernelProblem.class, () ->
            store.database().read(c -> { RunDelegation.requireWriter(c, project, run, "other-session"); return null; })).code);
        assertEquals(1, work.size());
        assertEquals(0, requests.get());
        work.getFirst().run();
        var finished = service.status(project, run);
        assertEquals("failed", finished.state());
        assertEquals("no_file_edit", finished.reason());
        assertEquals("failed", board.snapshot(project).tasks().getFirst().status());
        assertEquals(finished, service.start(project, run, input));
        assertTrue(acceptance.snapshot(project, run).patches().isEmpty());
        assertEquals(1, requests.get());
        assertEquals(1, work.size());
    }

    @Test void restartReleasesTaskAndKeepsUnknownOutcomeWithoutDispatch() {
        var service = new RunDelegation(store, board, acceptance, turns(req -> { throw new AssertionError(); }),
            workspaces, (checkout, script) -> { throw new AssertionError(); }, ignored -> {});
        var input = new RunDelegation.Start("start", "developer", "true");
        var queued = service.start(project, run, input);
        store.database().write(c -> {
            KernelDatabase.execute(c, "UPDATE run_delegations SET worker='previous-process' WHERE project_id=? AND run_id=?", project, run);
            return null;
        });
        var restarted = new RunDelegation(store, board, acceptance, turns(r -> { throw new AssertionError(); }),
            workspaces, (checkout, script) -> { throw new AssertionError(); }, ignored -> { throw new AssertionError(); });
        var status = restarted.status(project, run);
        assertEquals("interrupted", status.state());
        assertEquals(queued.sessionId(), status.sessionId());
        assertEquals("service_restarted", status.reason());
        assertEquals(status, restarted.start(project, run, input));
        assertEquals("failed", board.snapshot(project).tasks().getFirst().status());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @EnabledIfEnvironmentVariable(named="HARNESS_FILES_TEST", matches="1")
    void executesActualReadEditCheckAndOneBoundedRepair(boolean fixWorks) throws Exception {
        var step = new AtomicInteger();
        Gateway gateway = request -> {
            int call = step.getAndIncrement();
            assertTrue(request.tools().stream().noneMatch(tool -> tool.name().equals("run_command")));
            var answer = switch (call % 3) {
                case 0 -> {
                    if (call > 0) assertTrue(request.messages().getLast().text().contains("wrong contents"));
                    yield Message.assistant("", List.of(new Call("read" + call, "file_read", Map.of("path", "answer"))), null);
                }
                case 1 -> {
                    var file = json.readTree(request.messages().getLast().content());
                    yield Message.assistant("", List.of(new Call("edit" + call, "file_edit", Map.of("path", "answer",
                        "contextId", file.path("contextId").asString(), "before", file.path("text").asString(),
                        "after", call == 1 ? "almost\n" : fixWorks ? "correct\n" : "incorrect\n"))), null);
                }
                default -> Message.assistant("Edited", List.of(), null);
            };
            return new Reply(request.requestId(), answer, Telemetry.unknown());
        };
        var service = new RunDelegation(store, board, acceptance, turns(gateway), workspaces,
            (checkout, script) -> new ContainerRunner(checkout.directory()).check(checkout.copy(), script), Runnable::run);
        var live = workspaces.prepare(store.snapshot(project).project(), store.getRun(project, run));
        Files.writeString(live.copy().resolve("private-marker"), "never publish");
        assertEquals(0, live.capturePatch().length);
        var input = new RunDelegation.Start("start", "developer", """
            [[ ! -e private-marker ]] || { echo 'check saw an ignored file'; exit 9; }
            [[ ! -w answer ]] || exit 4
            [[ $(cat answer) == correct ]] || { echo 'wrong contents'; exit 7; }
            echo 'verified'
            """);
        service.start(project, run, input);
        var result = service.status(project, run);
        assertEquals(fixWorks ? "passed" : "failed", result.state(), result.toString());
        assertEquals(fixWorks ? 0 : 7, result.exitCode());
        assertEquals(2, result.attempt());
        assertEquals(6, step.get());
        assertEquals(fixWorks ? "completed" : "failed", board.snapshot(project).tasks().getFirst().status());
        var evidence = acceptance.snapshot(project, run);
        assertEquals(2, evidence.patches().size());
        assertTrue(evidence.patches().getLast().diff().contains(fixWorks ? "+correct" : "+incorrect"));
        assertEquals(List.of("failed", fixWorks ? "passed" : "failed"),
            evidence.reports().stream().map(AcceptanceModels.Report::status).toList());
        assertEquals(new AcceptanceModels.Pair(2, 1), evidence.reports().getLast().pair());
        assertNull(evidence.application());
        assertEquals("", git("status", "--porcelain"));
        assertEquals("pending\n", Files.readString(repo.resolve("answer")));
        assertEquals(result, service.start(project, run, input));
        assertEquals(6, step.get());
    }

    private String git(String... args) throws Exception {
        var command = new ArrayList<>(List.of("git", "-C", repo.toString()));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
        return output;
    }
}
