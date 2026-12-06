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

    private void saveTeamGraph(boolean testerLink, boolean restrictedTester) {
        var developer = store.snapshot(project).graph().agents().stream()
            .filter(a -> a.path("id").asString().equals("developer")).findFirst().orElseThrow();
        var dispatcher = json.createObjectNode().put("id", "dispatcher").put("name", "Dispatcher");
        dispatcher.putObject("route").put("connectionId", "test").put("model", "dispatch-model");
        var tester = json.createObjectNode().put("id", "tester").put("name", "Tester");
        tester.putObject("route").put("connectionId", "test").put("model", "test-model");
        tester.putArray("permissions").add("file_read").add("review");
        if (restrictedTester) tester.putArray("fileRoots").add("limited");
        var dispatch = json.createObjectNode().put("fromAgentId", "dispatcher").put("toAgentId", "developer");
        dispatch.putArray("permissions").add("handoff");
        var review = json.createObjectNode().put("fromAgentId", "developer").put("toAgentId", "tester");
        review.putArray("permissions").add(testerLink ? "handoff" : "question");
        var current = store.snapshot(project).graph();
        store.saveGraph(project, new KernelModels.SaveGraph("team-graph-" + current.revision(), current.revision(),
            "dispatcher", List.of(dispatcher, developer, tester), List.of(dispatch, review)));
    }

    private RunDelegation.Start teamStart() {
        return json.readValue("""
            {"commandId":"team","agentId":"developer","checkScript":"true","dispatcherId":"dispatcher","testerId":"tester"}
            """, RunDelegation.Start.class);
    }

    private void newTeamRun() {
        run = store.startRun(project, new KernelModels.StartRun("team-run", "Repair answer", List.of("answer is correct"), null)).id();
    }

    @Test void refusesTeamForWrongEntryOrEdgesOrRestrictedReview() {
        var service = new RunDelegation(store, board, acceptance, turns(req -> { throw new AssertionError(); }),
            workspaces, (checkout, script) -> { throw new AssertionError(); }, ignored -> {});
        saveTeamGraph(true, false);
        assertThrows(KernelProblem.class, () -> service.start(project, run, teamStart()));
        newTeamRun();
        saveTeamGraph(false, false);
        assertThrows(KernelProblem.class, () -> service.start(project, run, teamStart()));
        saveTeamGraph(true, true);
        assertThrows(KernelProblem.class, () -> service.start(project, run, teamStart()));
        assertEquals("idle", service.status(project, run).state());
        assertTrue(board.snapshot(project).tasks().isEmpty());
    }

    @Test void revokedHandoffDuringDispatchNeverReachesDeveloper() {
        saveTeamGraph(true, false);
        newTeamRun();
        var agents = new ArrayList<String>();
        var service = new RunDelegation(store, board, acceptance, turns(req -> {
            agents.add(req.scope().agentId());
            saveTeamGraph(false, false);
            return new Reply(req.requestId(), Message.assistant("Fix answer", List.of(), null), Telemetry.unknown());
        }), workspaces, (checkout, script) -> { throw new AssertionError(); }, Runnable::run);
        service.start(project, run, teamStart());
        assertEquals(List.of("dispatcher"), agents);
        assertEquals("failed", service.status(project, run).state());
        assertTrue(acceptance.snapshot(project, run).patches().isEmpty());
    }

    @Test void stageSessionsRejectInteractiveMutation() {
        saveTeamGraph(true, false);
        newTeamRun();
        var service = new RunDelegation(store, board, acceptance, turns(req -> { throw new AssertionError(); }),
            workspaces, (checkout, script) -> { throw new AssertionError(); }, ignored -> {});
        var job = service.start(project, run, teamStart());
        for (String id : List.of(job.team().dispatcherSessionId(), job.team().testerSessionId(), job.sessionId())) {
            assertEquals("session_reserved", assertThrows(KernelProblem.class, () ->
                store.appendMessage(project, id, new KernelModels.AppendMessage("outside", "user", "Replace the goal"))).code);
            assertEquals("session_reserved", assertThrows(KernelProblem.class, () ->
                board.beginTurn(project, id, "borrow")).code);
            var routing = new KernelRouting(store, board);
            assertEquals("session_reserved", assertThrows(KernelProblem.class, () ->
                routing.ask(project, id, new KernelRouting.Ask("ask", "developer", "Outside question", List.of()))).code);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"dispatching", "reviewing"})
    void restartCannotResurrectAnInterruptedTeamJob(String phase) {
        saveTeamGraph(true, false);
        newTeamRun();
        var work = new ArrayList<Runnable>();
        var requests = new AtomicInteger();
        var model = turns(req -> {
            requests.incrementAndGet();
            return new Reply(req.requestId(), Message.assistant("Reply", List.of(), null), Telemetry.unknown());
        });
        var service = new RunDelegation(store, board, acceptance, model, workspaces,
            (checkout, script) -> { throw new AssertionError(); }, work::add);
        var job = service.start(project, run, teamStart());
        store.database().write(c -> {
            KernelDatabase.execute(c, "UPDATE run_delegations SET worker='old-process', content=json_set(content,'$.state',?)", phase);
            return null;
        });
        var restarted = new RunDelegation(store, board, acceptance, model, workspaces,
            (checkout, script) -> { throw new AssertionError(); }, ignored -> { throw new AssertionError(); });
        assertEquals("interrupted", restarted.status(project, run).state());
        work.getFirst().run();
        assertEquals(0, requests.get());
        assertEquals("interrupted", service.status(project, run).state());
        assertEquals("failed", board.snapshot(project).tasks().getFirst().status());
        for (String session : List.of(job.team().dispatcherSessionId(), job.team().testerSessionId(), job.sessionId())) {
            assertEquals("completed", store.database().read(c -> BoardSessions.state(c, project, session).status()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"PASS", "REVISE", "malformed", "nonzero", "revoked", "oversize", "replaced_check", "replaced_criteria"})
    void teamPublishesOnlyTheCheckedAndReviewedVersion(String scenario) throws Exception {
        saveTeamGraph(true, false);
        newTeamRun();
        var copy = workspaces.prepare(store.snapshot(project).project(), store.getRun(project, run)).copy();
        var calls = new ArrayList<String>();
        var prompts = new ArrayList<String>();
        var work = new ArrayList<Runnable>();
        var edits = new AtomicInteger();
        // Keep this protocol test runnable without Docker. The container-backed test above covers the real file tools.
        var edit = new AgentCapability() {
            public List<Tool> tools(Context context) {
                return List.of(new Tool("file_edit", "Edit answer", Map.of("type", "object")));
            }
            public String execute(Context context, Call call) {
                int version = edits.incrementAndGet();
                try {
                    Files.writeString(copy.resolve("answer"), "fixed" + version + "\n");
                } catch (java.io.IOException error) { throw new java.io.UncheckedIOException(error); }
                return "edited";
            }
        };
        Gateway gateway = req -> {
            String id = req.scope().agentId();
            calls.add(id);
            assertEquals(id.equals("tester") ? 4096 : 1024, req.maxOutputTokens());
            if (!id.equals("developer")) assertTrue(req.tools().isEmpty());
            Message response = switch (id) {
                case "dispatcher" -> Message.assistant("Set the answer to the expected value.", List.of(), null);
                case "developer" -> {
                    var last = req.messages().getLast();
                    if (last.role().equals("tool")) yield Message.assistant("Saved", List.of(), null);
                    assertTrue(req.messages().stream().anyMatch(m -> m.text() != null
                        && m.text().contains("Set the answer to the expected value.")));
                    yield Message.assistant("", List.of(new Call("edit-" + edits.get(), "file_edit", Map.of())), null);
                }
                case "tester" -> {
                    if (scenario.equals("revoked")) saveTeamGraph(false, false);
                    if (scenario.equals("replaced_check")) {
                        acceptance.recordReport(project, run, new AcceptanceModels.RecordReport("later", new AcceptanceModels.Pair(1, 1),
                            "owner-check", "later-check", "failed", "later observation", "owner"));
                    }
                    if (scenario.equals("replaced_criteria")) {
                        acceptance.setCriteria(project, run, new AcceptanceModels.SetCriteria("replaced", 1L,
                            List.of(new AcceptanceModels.Criterion("other", "different expected result", "manual"))));
                    }
                    prompts.add(req.messages().getLast().text());
                    String text = switch (scenario) {
                        case "REVISE" -> "{\"verdict\":\"REVISE\",\"review\":\"Missing edge case\"}";
                        case "malformed" -> "The tests pass!";
                        default -> "{\"verdict\":\"PASS\",\"review\":\"Compared the change and check output\"}";
                    };
                    yield Message.assistant(text, List.of(), null);
                }
                default -> throw new AssertionError(id);
            };
            return new Reply(req.requestId(), response, Telemetry.unknown());
        };
        var service = new RunDelegation(store, board, acceptance, new SessionTurns(store, gateway, List.of(edit)), workspaces,
            (checkout, script) -> new ContainerRunner.Result(scenario.equals("nonzero") ? 7 : 0, false,
                scenario.equals("oversize") ? "x".repeat(33000) : "checked " + Files.readString(checkout.copy().resolve("answer")), false), work::add);
        var input = teamStart();
        var queued = service.start(project, run, input);
        var team = json.valueToTree(queued).path("team");
        assertEquals(queued, service.start(project, run, input));
        assertEquals("delegation_exists", assertThrows(KernelProblem.class, () -> service.start(project, run,
            new RunDelegation.Start(input.commandId(), input.agentId(), input.checkScript()))).code);
        for (String field : List.of("dispatcherSessionId", "testerSessionId")) {
            String session = team.path(field).asString();
            assertNotEquals(queued.sessionId(), session);
            assertEquals("session_reserved", assertThrows(KernelProblem.class, () ->
                turns(gateway).execute(project, session, new SessionTurns.Input("manual", "interrupt"))).code);
        }
        assertNotEquals(team.path("dispatcherSessionId"), team.path("testerSessionId"));
        assertEquals(1, work.size());
        work.getFirst().run();
        var result = service.status(project, run);
        var evidence = acceptance.snapshot(project, run);
        boolean nonzero = scenario.equals("nonzero");
        int version = nonzero ? 2 : 1;
        assertEquals(version, result.patchVersion());
        assertEquals(nonzero ? 7 : 0, result.exitCode());
        assertEquals(scenario.equals("PASS") ? "passed" : "failed", result.state(), result.toString());
        var terminal = store.events(project, null).events().stream()
            .filter(e -> e.type().equals("delegation." + result.state())).findFirst().orElseThrow();
        assertEquals("tester", terminal.data().path("agentId").asString());
        if (scenario.equals("oversize")) {
            assertTrue(prompts.isEmpty());
            assertEquals("review_input_too_large", result.reason());
        } else {
            assertEquals(1, prompts.size());
            var patch = evidence.patches().getLast();
            assertTrue(prompts.getFirst().contains(patch.diff()), prompts.getFirst());
            assertTrue(prompts.getFirst().contains("checked fixed" + version));
            assertTrue(prompts.getFirst().contains("Patch version " + version));
            assertEquals("tester", calls.getLast());
        }
        var decision = json.valueToTree(result).path("team");
        assertEquals("Set the answer to the expected value.", decision.path("handoff").asString());
        if (scenario.equals("REVISE")) assertEquals("Missing edge case", decision.path("review").asString());
        if (scenario.equals("PASS") || nonzero) assertEquals("PASS", decision.path("verdict").asString());
        if (scenario.equals("revoked") || scenario.equals("malformed")) assertTrue(decision.path("verdict").isNull());
        assertEquals("dispatcher", calls.getFirst());
        assertEquals(result, service.start(project, run, input));
        assertEquals("pending\n", Files.readString(repo.resolve("answer")));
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
