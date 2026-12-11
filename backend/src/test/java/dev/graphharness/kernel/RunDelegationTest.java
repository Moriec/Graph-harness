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
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import tools.jackson.databind.json.JsonMapper;

class RunDelegationTest {
    @TempDir Path temp;
    final JsonMapper json = new JsonMapper();
    Path repo;
    KernelStore store;
    KernelBoard board;
    AcceptanceStore acceptance;
    RunWorkspace workspaces;
    CommandGate gate;
    String project, run;

    @BeforeEach void setup() throws Exception {
        repo = Files.createDirectory(temp.resolve("repo"));
        git("init", "-b", "main");
        Files.writeString(repo.resolve("answer"), "pending\n");
        Files.writeString(repo.resolve(".gitignore"), "private-marker\n");
        git("add", "answer", ".gitignore");
        git("-c", "user.name=owner", "-c", "user.email=owner@example.invalid", "commit", "-m", "initial");
        store = new KernelStore(temp.resolve("db"));
        gate = new CommandGate(store, (scope, op, guard) -> { throw new AssertionError(); },
            (context, policy, op) -> { throw new AssertionError(); });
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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ownerCanMessageTheChosenProjectChatWhileAnOlderSessionIsReady(boolean completedStage) throws Exception {
        saveTeamGraph(true, false);
        newTeamRun();
        String older = store.getRun(project, run).entrySessionId();
        var later = store.startRun(project, new KernelModels.StartRun("later", "Second assignment", List.of("expected"), null));
        var service = new RunDelegation(store, board, acceptance, turns(req ->
            new Reply(req.requestId(), Message.assistant("Pass the assignment on", List.of(), null), Telemetry.unknown())),
            workspaces, gate, (checkout, script) -> { throw new AssertionError(); }, Runnable::run);
        String selected = later.entrySessionId();
        if (completedStage) {
            service.start(project, later.id(), new RunDelegation.Start("start", "developer", "true", "dispatcher", "tester"));
            var finished = service.status(project, later.id());
            assertEquals("failed", finished.state());
            selected = finished.team().dispatcherSessionId();
        }
        var previousStatus = board.work(project, selected).status();
        assertEquals(completedStage ? "completed" : "ready", previousStatus);
        assertEquals(older, board.dispatch(project, "dispatcher").sessionId());
        var calls = new AtomicInteger();
        String chosenChat = selected;
        var routing = new KernelRouting(store, board);
        var endpoint = MockMvcBuilders.standaloneSetup(new SessionTurnController(turns(req -> {
            calls.incrementAndGet();
            if (completedStage) {
                assertTrue(req.tools().isEmpty());
                var question = new KernelRouting.Ask("ask-peer", "developer", "Act again", List.of());
                assertEquals("question_session_unavailable", assertThrows(KernelProblem.class,
                    () -> routing.ask(project, chosenChat, question)).code);
            }
            return new Reply(req.requestId(), Message.assistant("bash greet.sh", List.of(), null), Telemetry.unknown());
        }))).build();
        var url = "/api/v1/kernel/projects/{p}/sessions/{s}/turns";
        var body = Map.of("commandId", "owner-question", "text", "как запустить мне", "ownerDirected", true);
        endpoint.perform(post(url, project, selected).contentType("application/json")
            .content(json.writeValueAsString(Map.of("commandId", "background", "text", "Work")))).andExpect(status().isConflict());
        var lease = board.beginTurn(project, older, "occupy-slot").leaseId();
        var busy = endpoint.perform(post(url, project, selected).contentType("application/json").content(json.writeValueAsString(body)))
            .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();
        assertEquals("agent_model_busy", json.readTree(busy).path("code").asString());
        board.finishTurn(project, older, "release-slot", lease, "ready");
        // Put the selected ready chat behind the older one again after the slot holder yields.
        if (!completedStage) store.database().write(c -> BoardSessions.set(c, project, later.entrySessionId(), BoardSessions.READY));
        var queuedHead = board.dispatch(project, "dispatcher").sessionId();
        for (int attempt = 0; attempt < 2; attempt++) {
            var response = endpoint.perform(post(url, project, selected).contentType("application/json").content(json.writeValueAsString(body)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertEquals("bash greet.sh", json.readTree(response).path("text").asString());
        }
        assertEquals(1, calls.get());
        assertEquals(queuedHead, board.dispatch(project, "dispatcher").sessionId());
        assertEquals(previousStatus, board.work(project, selected).status());
        assertEquals("ready", board.work(project, older).status());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void completedDiscussionChecksEvidencePermissionsBeforeAndAfterTheGateway(boolean revokeDuringCall) {
        saveTeamGraph(true, false);
        newTeamRun();
        var service = new RunDelegation(store, board, acceptance, turns(req ->
            new Reply(req.requestId(), Message.assistant("Pass the assignment on", List.of(), null), Telemetry.unknown())),
            workspaces, gate, (checkout, script) -> { throw new AssertionError(); }, Runnable::run);
        service.start(project, run, teamStart());
        var tester = service.status(project, run).team().testerSessionId();
        var calls = new AtomicInteger();
        if (!revokeDuringCall) saveTeamGraph(true, true);
        var client = turns(req -> {
            calls.incrementAndGet();
            saveTeamGraph(true, true);
            return new Reply(req.requestId(), Message.assistant("Private reply", List.of(), null), Telemetry.unknown());
        });
        var result = client.execute(project, tester, new SessionTurns.Input("ask", "What did you review?", null, true));
        assertNull(result.text());
        assertNotEquals("completed", result.state());
        assertEquals(revokeDuringCall ? 1 : 0, calls.get());
        assertFalse(client.history(project, tester).stream().anyMatch(m -> "Private reply".equals(m.text())));
    }

    @Test void noDispatchOnReadsOrReplayAndNoPassForTextOnly() {
        var work = new ArrayList<Runnable>();
        var requests = new AtomicInteger();
        var service = new RunDelegation(store, board, acceptance, turns(request -> {
            requests.incrementAndGet();
            assertEquals(List.of("file_read", "file_edit"), request.tools().stream().map(Tool::name).toList());
            return new Reply(request.requestId(), Message.assistant("I fixed it!", List.of(), null), Telemetry.unknown());
        }), workspaces, gate, (checkout, script) -> { throw new AssertionError("Check ran without an edit"); }, work::add);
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
            workspaces, gate, (checkout, script) -> { throw new AssertionError(); }, ignored -> {});
        var input = new RunDelegation.Start("start", "developer", "true");
        var queued = service.start(project, run, input);
        store.database().write(c -> {
            KernelDatabase.execute(c, "UPDATE run_delegations SET worker='previous-process' WHERE project_id=? AND run_id=?", project, run);
            return null;
        });
        var restarted = new RunDelegation(store, board, acceptance, turns(r -> { throw new AssertionError(); }),
            workspaces, gate, (checkout, script) -> { throw new AssertionError(); }, ignored -> { throw new AssertionError(); });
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
        var service = new RunDelegation(store, board, acceptance, turns(gateway), workspaces, gate,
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
        dispatch.putArray("permissions").add("handoff").add("question");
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

    private void startGraph(RunDelegation service, String command) throws Exception {
        MockMvcBuilders.standaloneSetup(new RunDelegationController(service)).build()
            .perform(post("/api/v1/kernel/projects/{p}/runs/{r}/delegation/graph", project, run)
                .contentType("application/json").content(json.writeValueAsString(Map.of("commandId", command))))
            .andExpect(status().isAccepted());
    }

    private void newGraphRun() {
        run = store.startRun(project, new KernelModels.StartRun("graph-run", "Repair answer", List.of(), null)).id();
    }

    private void addSecondDeveloper() {
        var graph = store.snapshot(project).graph();
        var agents = new ArrayList<>(graph.agents());
        var another = json.createObjectNode().put("id", "alternate").put("name", "Alternate developer");
        another.putObject("route").put("connectionId", "test").put("model", "alternate-model");
        another.putArray("permissions").add("file_read").add("file_edit");
        agents.add(another);
        var links = new ArrayList<>(graph.links());
        for (var pair : List.of(List.of("dispatcher", "alternate"), List.of("alternate", "tester"), List.of("tester", "alternate"))) {
            var link = json.createObjectNode().put("fromAgentId", pair.getFirst()).put("toAgentId", pair.getLast());
            link.putArray("permissions").add("handoff");
            links.add(link);
        }
        store.saveGraph(project, new KernelModels.SaveGraph("more-developers", graph.revision(), graph.entryAgentId(), agents, links));
    }

    private static String graphDecision(String developer) {
        return new JsonMapper().writeValueAsString(Map.of("developerId", developer, "testerId", "tester",
            "expectedResult", "answer contains fixed", "handoff", "Change the answer file"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"phantom", "malformed", "revoked", "unreachable", "interrupted"})
    void graphAssignmentNeedsAnAuthorizedDispatcherDecision(String scenario) throws Exception {
        saveTeamGraph(!scenario.equals("unreachable"), false);
        newGraphRun();
        var work = new ArrayList<Runnable>();
        var requests = new ArrayList<String>();
        var gateway = turns(req -> {
            requests.add(req.scope().agentId());
            assertEquals("dispatcher", req.scope().agentId());
            assertTrue(req.tools().isEmpty());
            assertTrue(board.snapshot(project).tasks().isEmpty());
            if (scenario.equals("revoked")) saveTeamGraph(false, false);
            var text = scenario.equals("malformed") ? "Pretend it passed" : graphDecision(scenario.equals("phantom") ? "other" : "developer");
            return new Reply(req.requestId(), Message.assistant(text, List.of(), null), Telemetry.unknown());
        });
        var service = new RunDelegation(store, board, acceptance, gateway, workspaces, gate,
            (checkout, script) -> { throw new AssertionError(); }, work::add);
        startGraph(service, "select");
        var queued = service.status(project, run);
        assertNull(queued.taskId());
        assertNull(queued.agentId());
        assertEquals("dispatcher", queued.team().dispatcherId());
        assertEquals("workspace_reserved", assertThrows(KernelProblem.class, () ->
            store.database().read(c -> { RunDelegation.requireWriter(c, project, run, "outsider"); return null; })).code);
        assertEquals("session_reserved", assertThrows(KernelProblem.class, () ->
            store.appendMessage(project, queued.team().dispatcherSessionId(), new KernelModels.AppendMessage("outside", "user", "Alter the plan"))).code);
        if (scenario.equals("interrupted")) {
            store.database().write(c -> { KernelDatabase.execute(c, "UPDATE run_delegations SET worker='previous-process'"); return null; });
            new RunDelegation(store, board, acceptance, gateway, workspaces, gate, null, null).status(project, run);
        }
        work.getFirst().run();
        var result = service.status(project, run);
        assertEquals(scenario.equals("interrupted") ? "interrupted" : "failed", result.state());
        assertEquals(switch (scenario) {
            case "malformed" -> "invalid_graph_plan";
            case "phantom" -> "team_selection_denied";
            case "interrupted" -> "service_restarted";
            default -> "no_eligible_team";
        }, result.reason());
        // The dispatcher now chooses between a collective and a patch even when no patch pair is available.
        assertEquals(scenario.equals("interrupted") ? List.of() : List.of("dispatcher"), requests);
        assertTrue(board.snapshot(project).tasks().isEmpty());
        assertTrue(acceptance.snapshot(project, run).patches().isEmpty());
        startGraph(service, "select");
        for (String chat : List.of(store.getRun(project, run).entrySessionId(), result.team().dispatcherSessionId())) {
            var report = ownerReport(chat);
            assertTrue(report.contains(scenario.equals("interrupted") ? "подготовка" : "распределение"), report);
            assertTrue(report.contains(result.reason()), report);
            assertFalse(report.contains("Код выхода"), report);
        }
        assertEquals(1, work.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"unresolved_copy", "occupied", "zero_limit", "grant_revoked"})
    void offersOnlyCurrentlyUsableTeamsAndRechecksTheDecisionBeforeClaim(String scenario) throws Exception {
        saveTeamGraph(true, false);
        addSecondDeveloper();
        String otherRun = run;
        newGraphRun();
        if (scenario.equals("zero_limit")) {
            var graph = store.snapshot(project).graph();
            ((tools.jackson.databind.node.ObjectNode) GraphPermissions.agent(graph, "developer")).put("taskLimit", 0);
            store.saveGraph(project, new KernelModels.SaveGraph("zero", graph.revision(), graph.entryAgentId(), graph.agents(), graph.links()));
        }
        board.initialize();
        store.database().write(c -> {
            if (scenario.equals("occupied")) {
                var task = KernelBoard.insertTask(c, project, otherRun, null, "Another task", "Different result", "developer", List.of());
                KernelBoard.claim(c, project, task.id(), "developer");
            }
            if (scenario.equals("unresolved_copy")) AgentTemplateLibrary.recordCopy(c, project, "developer");
            return null;
        });
        var calls = new ArrayList<String>();
        var service = new RunDelegation(store, board, acceptance, turns(req -> {
            calls.add(req.scope().agentId());
            String response = "done";
            if ("dispatcher".equals(req.scope().agentId())) {
                String options = req.messages().getLast().text();
                assertEquals(scenario.equals("grant_revoked"), options.contains("\"developerId\":\"developer\""));
                assertTrue(options.contains("\"developerId\":\"alternate\""));
                if (scenario.equals("grant_revoked")) {
                    store.database().write(c -> { AgentTemplateLibrary.recordCopy(c, project, "developer"); return null; });
                }
                response = graphDecision(scenario.equals("grant_revoked") ? "developer" : "alternate");
            }
            return new Reply(req.requestId(), Message.assistant(response, List.of(), null), Telemetry.unknown());
        }), workspaces, gate, null, Runnable::run);
        startGraph(service, "selection");
        var result = service.status(project, run);
        if (scenario.equals("grant_revoked")) {
            assertEquals("team_selection_denied", result.reason());
            assertNull(result.taskId());
            assertEquals(List.of("dispatcher"), calls);
        } else {
            assertEquals("no_file_edit", result.reason());
            assertEquals("alternate", result.agentId());
            assertEquals(List.of("dispatcher", "alternate"), calls);
        }
    }

    @Test void refusesTeamForWrongEntryOrEdgesOrRestrictedReview() {
        var service = new RunDelegation(store, board, acceptance, turns(req -> { throw new AssertionError(); }),
            workspaces, gate, (checkout, script) -> { throw new AssertionError(); }, ignored -> {});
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
        }), workspaces, gate, (checkout, script) -> { throw new AssertionError(); }, Runnable::run);
        service.start(project, run, teamStart());
        assertEquals(List.of("dispatcher"), agents);
        assertEquals("failed", service.status(project, run).state());
        assertTrue(acceptance.snapshot(project, run).patches().isEmpty());
    }

    @Test void stageSessionsRejectInteractiveMutation() {
        saveTeamGraph(true, false);
        newTeamRun();
        var service = new RunDelegation(store, board, acceptance, turns(req -> { throw new AssertionError(); }),
            workspaces, gate, (checkout, script) -> { throw new AssertionError(); }, ignored -> {});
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
    @ValueSource(strings = {"dispatching", "planning_check", "reviewing"})
    void restartCannotResurrectAnInterruptedTeamJob(String phase) {
        saveTeamGraph(true, false);
        newTeamRun();
        var work = new ArrayList<Runnable>();
        var requests = new AtomicInteger();
        var model = turns(req -> {
            requests.incrementAndGet();
            return new Reply(req.requestId(), Message.assistant("Reply", List.of(), null), Telemetry.unknown());
        });
        var service = new RunDelegation(store, board, acceptance, model, workspaces, gate,
            (checkout, script) -> { throw new AssertionError(); }, work::add);
        var job = service.start(project, run, teamStart());
        store.database().write(c -> {
            KernelDatabase.execute(c, "UPDATE run_delegations SET worker='old-process', content=json_set(content,'$.state',?)", phase);
            return null;
        });
        var restarted = new RunDelegation(store, board, acceptance, model, workspaces, gate,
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
    @ValueSource(strings = {"PASS", "REVISE", "malformed", "nonzero", "revoked", "oversize", "replaced_check", "replaced_criteria", "superseded_after_pass"})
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
        var service = new RunDelegation(store, board, acceptance, new SessionTurns(store, gateway, List.of(edit)), workspaces, gate,
            (checkout, script) -> new ContainerRunner.Result(scenario.equals("nonzero") ? 7 : 0, false,
                scenario.equals("oversize") ? "x".repeat(33000) : "checked " + Files.readString(checkout.copy().resolve("answer")), false), work::add);
        var input = teamStart();
        var queued = service.start(project, run, input);
        assertEquals("owner", json.valueToTree(queued).path("checkSource").asString());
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
        boolean passed = scenario.equals("PASS") || scenario.equals("superseded_after_pass");
        int version = nonzero ? 2 : 1;
        assertEquals(version, result.patchVersion());
        assertEquals(nonzero ? 7 : 0, result.exitCode());
        assertEquals(passed ? "passed" : "failed", result.state(), result.toString());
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
        if (passed || nonzero) assertEquals("PASS", decision.path("verdict").asString());
        if (scenario.equals("revoked") || scenario.equals("malformed")) assertTrue(decision.path("verdict").isNull());
        assertEquals("dispatcher", calls.getFirst());
        assertEquals(result, service.start(project, run, input));
        for (String chat : List.of(store.getRun(project, run).entrySessionId(), result.team().dispatcherSessionId())) {
            String report = ownerReport(chat);
            assertTrue(report.contains("Ход поручения"), report);
            if (passed) {
                assertTrue(report.contains("Разработчик: Saved"), report);
                assertTrue(report.contains("Compared the change and check output") && report.contains("код выхода 0"), report);
                assertTrue(report.contains("патч 1") && report.contains("true"), report);
            } else {
                assertTrue(report.contains(result.reason()) && report.contains(nonzero ? "проверка в контейнере" : "ревью"), report);
            }
            assertFalse(turns(gateway).history(project, chat).stream().anyMatch(m -> report.equals(m.text())));
        }
        assertEquals("pending\n", Files.readString(repo.resolve("answer")));
        var pair = new AcceptanceModels.Pair(version, result.criteriaVersion());
        var apply = new AcceptanceModels.ConfirmApply("from-report", pair, null, true);
        if (scenario.equals("PASS")) {
            assertThrows(KernelProblem.class, () -> acceptance.apply(project, run,
                new AcceptanceModels.ConfirmApply("stale", new AcceptanceModels.Pair(version + 1, pair.criteriaVersion()), null, true)));
            assertEquals(pair.patchVersion(), json.valueToTree(evidence).path("reviewedPair").path("patchVersion").asLong(-1));
            assertTrue(evidence.rounds().isEmpty());
            assertThrows(KernelProblem.class, () -> acceptance.apply(project, run,
                new AcceptanceModels.ConfirmApply("no-confirm", pair, null, false)));
            Files.writeString(repo.resolve("answer"), "local edit\n");
            assertEquals("conflict", acceptance.apply(project, run,
                new AcceptanceModels.ConfirmApply("conflict", pair, null, true)).state());
            assertEquals("local edit\n", Files.readString(repo.resolve("answer")));
            Files.writeString(repo.resolve("answer"), "pending\n");
            var applied = acceptance.apply(project, run, apply);
            assertEquals("applied", applied.state());
            assertNull(applied.roundId());
            assertEquals(applied, acceptance.apply(project, run, apply));
            assertEquals("fixed1\n", Files.readString(repo.resolve("answer")));
            assertTrue(acceptance.snapshot(project, run).rounds().isEmpty());
        } else {
            if (passed) {
                acceptance.recordReport(project, run, new AcceptanceModels.RecordReport("supersede", pair,
                    "owner-check", "later-check", "passed", "different check", "owner"));
            }
            assertNull(acceptance.snapshot(project, run).reviewedPair());
            assertThrows(KernelProblem.class, () -> acceptance.apply(project, run, apply));
        }

    }

    private String ownerReport(String chat) {
        var reports = store.messages(project, chat).stream().filter(m -> m.role().equals("delegation_report")).toList();
        assertEquals(1, reports.size());
        return reports.getFirst().text();
    }

    private void saveFeedbackGraph(boolean reverseHandoff, boolean restrictedDeveloper) {
        var graph = store.snapshot(project).graph();
        var links = new ArrayList<>(graph.links());
        links.removeIf(link -> link.path("fromAgentId").asString().equals("tester"));
        if (reverseHandoff) {
            var reverse = json.createObjectNode().put("fromAgentId", "tester").put("toAgentId", "developer");
            reverse.putArray("permissions").add("handoff");
            links.add(reverse);
        }
        var agents = graph.agents().stream().map(agent -> {
            if (!agent.path("id").asString().equals("developer") || !restrictedDeveloper) return agent;
            var restricted = (tools.jackson.databind.node.ObjectNode) agent.deepCopy();
            restricted.putArray("fileRoots").add("answer");
            return (tools.jackson.databind.JsonNode) restricted;
        }).toList();
        store.saveGraph(project, new KernelModels.SaveGraph("feedback-" + graph.revision(), graph.revision(),
            "dispatcher", agents, links));
    }

    @ParameterizedTest
    @ValueSource(strings = {"accepted", "revise_twice", "edge_revoked", "restricted", "dirty", "repair_used",
        "unchanged", "superseded_during_fix", "dirty_during_fix", "dirty_after_edit", "superseded_after_turn", "revoked_after_turn", "dirty_in_edit", "replaced_target"})
    void sendsOnlyAuthorizedFeedbackAndReviewsTheNewCheckedPatch(String scenario) throws Exception {
        saveTeamGraph(true, false);
        saveFeedbackGraph(true, scenario.equals("restricted"));
        newTeamRun();
        var copy = workspaces.prepare(store.snapshot(project).project(), store.getRun(project, run)).copy();
        var feedback = "Handle a negative operand.\nСохрани знак.";
        var developerSessions = new ArrayList<String>();
        var reviewerSessions = new ArrayList<String>();
        var scripts = new ArrayList<String>();
        var edits = new AtomicInteger();
        var edit = new AgentCapability() {
            public List<Tool> tools(Context context) {
                return List.of(new Tool("file_edit", "Edit answer", Map.of("type", "object")));
            }
            public String execute(Context context, Call call) {
                int version = edits.incrementAndGet();
                try {
                    Files.writeString(copy.resolve("answer"), (String)call.arguments().get("after"));
                    if (version == 2 && scenario.equals("dirty_in_edit")) writeForeignEdit(copy);
                    if (version == 2 && scenario.equals("replaced_target")) Files.writeString(copy.resolve("answer"), "foreign contents");
                } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
                return "edited";
            }
            public void afterTurn(String projectId, String sessionId) {
                if (edits.get() != 2 || developerSessions.isEmpty() || !developerSessions.getFirst().equals(sessionId)) return;
                if (scenario.equals("superseded_after_turn")) {
                    acceptance.recordReport(project, run, new AcceptanceModels.RecordReport("later", new AcceptanceModels.Pair(1, 1),
                        "owner-check", "later-check", "failed", "new result", "owner"));
                }
                if (scenario.equals("revoked_after_turn")) saveFeedbackGraph(false, false);
            }
        };
        Gateway gateway = req -> {
            var prompt = req.messages().getLast();
            Message reply = switch (req.scope().agentId()) {
                case "dispatcher" -> Message.assistant("Fix the answer", List.of(), null);
                case "developer" -> {
                    if ("tool".equals(prompt.role())) {
                        if (developerSessions.size() == 2 && scenario.equals("dirty_after_edit")) writeForeignEdit(copy);
                        yield Message.assistant("Saved", List.of(), null);
                    }
                    developerSessions.add(req.scope().sessionId());
                    if (developerSessions.size() == 2 && !scenario.equals("repair_used")) {
                        assertTrue(prompt.text().contains(feedback), prompt.text());
                        assertTrue(prompt.text().contains("Recorded output:\nchecked fixed1"), prompt.text());
                        assertTrue(prompt.text().contains("Exit code 0"), prompt.text());
                        if (scenario.equals("dirty_during_fix")) writeForeignEdit(copy);
                        if (scenario.equals("superseded_during_fix")) {
                            acceptance.recordReport(project, run, new AcceptanceModels.RecordReport("later", new AcceptanceModels.Pair(1, 1),
                                "owner-check", "later-check", "failed", "new result", "owner"));
                        }
                    }
                    yield Message.assistant("", List.of(new Call("edit-" + edits.get(), "file_edit", Map.of(
                        "path", "answer", "before", edits.get() == 0 ? "pending\n" : "fixed1\n",
                        "after", edits.get() == 0 || scenario.equals("unchanged") ? "fixed1\n" : "fixed2\n"))), null);
                }
                case "tester" -> {
                    reviewerSessions.add(req.scope().sessionId());
                    int patch = scripts.size();
                    assertTrue(prompt.text().contains("Patch version " + patch));
                    assertTrue(prompt.text().contains("+fixed" + patch));
                    assertTrue(prompt.text().contains("checked fixed" + patch));
                    if (scenario.equals("edge_revoked")) saveFeedbackGraph(false, false);
                    if (scenario.equals("dirty")) writeForeignEdit(copy);
                    String vote = reviewerSessions.size() == 2 && !scenario.equals("revise_twice") ? "PASS" : "REVISE";
                    yield Message.assistant(json.writeValueAsString(Map.of("verdict", vote, "review",
                        reviewerSessions.size() == 1 ? feedback : "Second evaluation")), List.of(), null);
                }
                default -> throw new AssertionError(req.scope());
            };
            return new Reply(req.requestId(), reply, Telemetry.unknown());
        };
        var service = new RunDelegation(store, board, acceptance, new SessionTurns(store, gateway, List.of(edit)), workspaces, gate,
            (checkout, script) -> {
                scripts.add(script);
                return new ContainerRunner.Result(scenario.equals("repair_used") && scripts.size() == 1 ? 7 : 0, false,
                    "checked " + Files.readString(checkout.copy().resolve("answer")), false);
            }, Runnable::run);
        var job = service.start(project, run, teamStart());
        var result = service.status(project, run);
        var reviews = json.valueToTree(result.team()).path("reviews");
        boolean reviewedTwice = List.of("accepted", "revise_twice").contains(scenario);
        boolean twoChecks = reviewedTwice || scenario.equals("repair_used");
        assertEquals(reviewedTwice ? 2 : 1, reviews.size(), result.toString());
        assertEquals(scenario.equals("repair_used") ? 2 : 1, reviews.get(0).path("patchVersion").asInt());
        assertEquals(1, reviews.get(0).path("criteriaVersion").asInt());
        assertEquals("REVISE", reviews.get(0).path("verdict").asString());
        assertEquals(feedback, reviews.get(0).path("review").asString());
        boolean delivered = reviewedTwice || List.of("unchanged", "superseded_during_fix", "dirty_during_fix", "dirty_after_edit",
            "superseded_after_turn", "revoked_after_turn", "dirty_in_edit", "replaced_target").contains(scenario);
        assertEquals(delivered, reviews.get(0).path("feedbackDelivered").asBoolean());
        var messages = new SessionTurns(store, gateway, List.of(edit)).history(project, job.sessionId());
        assertEquals(delivered, messages.stream().anyMatch(m -> m.text() != null && m.text().contains(feedback)));
        assertEquals(delivered || scenario.equals("repair_used") ? 2 : 1, developerSessions.size());
        assertTrue(developerSessions.stream().allMatch(job.sessionId()::equals));
        assertEquals(reviewedTwice ? 2 : 1, reviewerSessions.size());
        assertTrue(reviewerSessions.stream().allMatch(job.team().testerSessionId()::equals));
        assertEquals(twoChecks ? List.of("true", "true") : List.of("true"), scripts);
        var evidence = acceptance.snapshot(project, run);
        assertEquals(scripts.size(), evidence.patches().size());
        assertNull(evidence.application());
        assertEquals("pending\n", Files.readString(repo.resolve("answer")));
        for (var review : reviews) {
            assertTrue(evidence.reports().stream().anyMatch(report ->
                report.pair().patchVersion() == review.path("patchVersion").asLong()
                    && report.checkId().equals(review.path("checkId").asString())));
        }
        var events = store.events(project, null).events();
        assertEquals(reviewerSessions.size(), events.stream().filter(e -> e.type().equals("delegation.reviewing")).count());
        assertEquals(reviews.size(), events.stream().filter(e -> e.type().equals("delegation.review_recorded")).count());
        assertEquals(delivered ? 1 : 0, events.stream().filter(e -> e.type().equals("delegation.developing")
            && e.data().path("fromAgentId").asString("").equals("tester")
            && e.data().path("toAgentId").asString("").equals("developer")).count());
        if (reviewedTwice) {
            assertEquals(2, reviews.get(1).path("patchVersion").asInt());
            assertEquals(1, reviews.get(1).path("criteriaVersion").asInt());
            assertEquals(scenario.equals("accepted") ? "PASS" : "REVISE", reviews.get(1).path("verdict").asString());
            assertEquals("Second evaluation", result.team().review());
            assertFalse(reviews.get(1).path("feedbackDelivered").asBoolean());
        }
        assertEquals(scenario.equals("accepted") ? "passed" : "failed", result.state());
        assertEquals(switch (scenario) {
            case "edge_revoked", "revoked_after_turn" -> "feedback_link_denied";
            case "restricted" -> "feedback_scope_denied";
            case "dirty", "dirty_during_fix", "dirty_after_edit", "dirty_in_edit", "replaced_target" -> "workspace_changed";
            case "superseded_during_fix", "superseded_after_turn" -> "check_superseded";
            case "unchanged" -> "unchanged_diff";
            case "accepted" -> null;
            default -> "tester_revise";
        }, result.reason());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void verifiesEditsAgainstWorkingBytesWhenGitNormalizesLineEndings(boolean concurrentWrite) throws Exception {
        var checkout = workspaces.prepare(store.snapshot(project).project(), store.getRun(project, run));
        var answer = checkout.copy().resolve("answer");
        Files.writeString(checkout.copy().resolve(".gitattributes"), "answer text eol=lf\n");
        Files.writeString(answer, "first\r\nsecond\r\n");
        byte[] reviewed = checkout.capturePatch();
        try (var snapshot = checkout.verificationCopy(reviewed)) {
            assertEquals("first\nsecond\n", Files.readString(snapshot.copy().resolve("answer")));
        }
        try (var revision = new RunWorkspace.RevisionEdits(checkout, reviewed)) {
            var call = new Call("edit", "file_edit", Map.of("path", "answer", "before", Files.readString(answer),
                "after", "replacement\r\n"));
            java.util.function.Supplier<String> edit = () -> {
                try { Files.writeString(answer, "replacement\r\n"); }
                catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
                if (concurrentWrite) writeForeignEdit(checkout.copy());
                return "updated";
            };
            if (concurrentWrite) {
                assertEquals("workspace_changed", assertThrows(ToolFailure.class, () -> revision.edit(call, edit)).getMessage());
            } else {
                assertEquals("updated", revision.edit(call, edit));
                revision.requireCurrent(checkout.capturePatch());
            }
        }
    }

    @ParameterizedTest
    @Timeout(60)
    @ValueSource(strings = {"accepted", "revise", "nonzero", "invalid", "timeout", "stale_criteria", "dirty", "revoked",
        "owner_approve", "owner_deny", "policy_changed", "cancelled", "restarted", "superseded", "review_auto", "review_deny", "review_withheld", "graph_changed", "dirty_waiting",
        "self_review", "explicit_deny", "graph_revise", "format_corrected"})
    void testerChoosesOneCheckForTheImmutableCandidate(String scenario) throws Exception {
        saveTeamGraph(true, false);
        saveFeedbackGraph(true, false);
        boolean graph = scenario.equals("graph_revise");
        boolean revise = graph || scenario.equals("revise");
        boolean correctFormat = scenario.equals("format_corrected");
        boolean succeeds = List.of("accepted", "owner_approve", "review_auto").contains(scenario) || correctFormat || revise;
        boolean waits = List.of("owner_approve", "owner_deny", "policy_changed", "cancelled", "restarted", "superseded",
            "self_review", "review_withheld", "graph_changed", "dirty_waiting").contains(scenario);
        if (graph) {
            addSecondDeveloper();
            newGraphRun();
        } else {
            newTeamRun();
        }
        var copy = workspaces.prepare(store.snapshot(project).project(), store.getRun(project, run)).copy();
        Files.writeString(copy.resolve("private-marker"), "never in verifier context");
        var planCalls = new AtomicInteger();
        var reviewCalls = new AtomicInteger();
        var edits = new AtomicInteger();
        var scripts = new ArrayList<String>();
        String script = "[[ $(cat answer) == fixed* ]]";
        var op = new CommandGate.Operation("BASH", ".", script);
        var commandReviews = new AtomicInteger();
        var gate = new CommandGate(store, (scope, operation, guard) -> {
            throw new AssertionError("A verification ticket reached the mutable workspace executor");
        }, CommandCapability.reviewer(store, request -> {
            commandReviews.incrementAndGet();
            assertEquals("reviewer", request.scope().agentId());
            assertEquals(run, request.scope().runId());
            assertEquals(List.of("review_command"), request.tools().stream().map(Tool::name).toList());
            var detail = request.messages().getLast().text();
            assertEquals(!scenario.equals("review_withheld"), detail.contains(script));
            assertFalse(detail.contains("private-marker"));
            var vote = new Call("vote", "review_command", Map.of(
                "decision", scenario.equals("review_deny") ? "deny" : "approve", "reason", "reviewed"));
            return new Reply(request.requestId(), Message.assistant("", List.of(vote), null), Telemetry.unknown());
        }));
        boolean useReviewer = List.of("review_auto", "review_deny", "review_withheld", "self_review").contains(scenario);
        if (useReviewer) {
            var graphConfig = store.snapshot(project).graph();
            var agents = new ArrayList<>(graphConfig.agents());
            var reviewer = json.createObjectNode().put("id", "reviewer").put("name", "Reviewer");
            reviewer.putArray("permissions").add("review_command");
            reviewer.putObject("route").put("connectionId", "test").put("model", "review-model");
            agents.add(reviewer);
            store.saveGraph(project, new KernelModels.SaveGraph("reviewer", graphConfig.revision(),
                graphConfig.entryAgentId(), agents, graphConfig.links()));
            gate.setPolicy(project, new CommandGate.Policy(0, List.of(), List.of(),
                scenario.equals("review_withheld") ? List.of() : List.of(op), "review",
                scenario.equals("self_review") ? "tester" : "reviewer", true, false));
        } else if (!waits && !scenario.equals("explicit_deny")) {
            gate.setPolicy(project, new CommandGate.Policy(0, List.of(op), List.of(), List.of(), "owner", null, false, false));
        }
        var edit = new AgentCapability() {
            public List<Tool> tools(Context context) {
                return List.of(new Tool("file_edit", "Edit answer", Map.of("type", "object")));
            }
            public String execute(Context context, Call call) {
                edits.incrementAndGet();
                try { Files.writeString(copy.resolve("answer"), (String)call.arguments().get("after")); }
                catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
                return "edited";
            }
        };
        Gateway gateway = req -> {
            String id = req.scope().agentId();
            var last = req.messages().getLast();
            Message reply;
            if (graph && !id.equals("dispatcher")) assertTrue(req.messages().stream()
                .anyMatch(m -> m.text() != null && m.text().contains("answer contains fixed")));
            if (id.equals("dispatcher")) {
                if (graph) {
                    assertTrue(last.text().contains("\"developerId\":\"developer\""));
                    assertTrue(last.text().contains("\"developerId\":\"alternate\""));
                }
                reply = Message.assistant(graph ? graphDecision("alternate") : "Fix the answer", List.of(), null);
            } else if (id.equals(graph ? "alternate" : "developer")) reply = "tool".equals(last.role()) ? Message.assistant("Saved", List.of(), null)
                : Message.assistant("", List.of(new Call("edit" + edits.get(), "file_edit", Map.of("path", "answer",
                    "before", edits.get() == 0 ? "pending\n" : "fixed1\n", "after", "fixed" + (edits.get() + 1) + "\n"))), null);
            else if (planCalls.get() == 0) {
                planCalls.incrementAndGet();
                assertEquals("tester", id);
                assertTrue(req.tools().isEmpty());
                assertTrue(last.text().contains("+fixed1"));
                assertTrue(last.text().contains(".gitignore"));
                assertFalse(last.text().contains("private-marker"));
                assertTrue(req.messages().stream().anyMatch(m -> m.text() != null && m.text().contains(graph ? "answer contains fixed" : "answer is correct")));
                if (scenario.equals("dirty")) writeForeignEdit(copy);
                if (scenario.equals("revoked")) saveTeamGraph(true, true);
                if (scenario.equals("stale_criteria")) {
                    var existing = acceptance.snapshot(project, run).criteria();
                    long version = existing.isEmpty() ? 0L : existing.getLast().version();
                    acceptance.setCriteria(project, run, new AcceptanceModels.SetCriteria("replace", version,
                        List.of(new AcceptanceModels.Criterion("other", "different", "manual"))));
                }
                if (scenario.equals("explicit_deny")) {
                    gate.setPolicy(project, new CommandGate.Policy(0, List.of(),
                        List.of(new CommandGate.Operation("BASH", ".", script)), List.of(), "owner", null, false, false));
                }
                String response = json.writeValueAsString(Map.of("checkScript", script));
                if (correctFormat || scenario.equals("invalid")) response += " final";
                reply = Message.assistant(response, List.of(), null);
            } else if (last.text().contains("Correct the format of your previous check plan")) {
                assertEquals(2, planCalls.incrementAndGet());
                assertEquals("tester", id);
                assertTrue(req.tools().isEmpty());
                assertTrue(req.messages().stream().anyMatch(m -> m.text() != null && m.text().endsWith(" final")));
                String corrected = json.writeValueAsString(Map.of("checkScript", script));
                reply = Message.assistant(correctFormat ? corrected : corrected + " final", List.of(), null);
            } else {
                int review = reviewCalls.incrementAndGet();
                assertTrue(last.text().contains(script));
                assertTrue(last.text().contains("observed fixed" + edits.get()));
                String vote = revise && review == 1 ? "REVISE" : "PASS";
                reply = Message.assistant(json.writeValueAsString(Map.of("verdict", vote, "review", "Reviewed answer")), List.of(), null);
            }
            return new Reply(req.requestId(), reply, Telemetry.unknown());
        };
        var service = new RunDelegation(store, board, acceptance, new SessionTurns(store, gateway, List.of(edit)), workspaces, gate,
            (verification, selected) -> {
                assertFalse(Files.exists(verification.copy().resolve("private-marker")));
                scripts.add(selected);
                return new ContainerRunner.Result(scenario.equals("nonzero") ? 4 : 0, scenario.equals("timeout"),
                    "observed " + Files.readString(verification.copy().resolve("answer")), false);
            }, Runnable::run);
        var input = new RunDelegation.Start("auto", "developer", null, "dispatcher", "tester");
        RunDelegation.Status queued = null;
        if (graph) {
            startGraph(service, "auto");
        } else if (waits) {
            try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                try {
                    var started = pool.submit(() -> service.start(project, run, input));
                    var waiting = service.status(project, run);
                    while (!waiting.state().equals("awaiting_check_approval") && !started.isDone()) {
                        Thread.sleep(10);
                        waiting = service.status(project, run);
                    }
                    assertEquals("awaiting_check_approval", waiting.state(), waiting.toString());
                    assertTrue(scripts.isEmpty());
                    assertTrue(acceptance.snapshot(project, run).reports().isEmpty());
                    var ticket = gate.pendingOwnerCommands(project).getFirst();
                    assertEquals(waiting.checkTicketId(), ticket.id());
                    var target = gate.forOwner(project, ticket.id()).verification();
                    assertEquals(waiting.attempt(), target.attempt());
                    assertEquals(waiting.patchVersion(), target.patchVersion());
                    assertEquals(waiting.criteriaVersion(), target.criteriaVersion());
                    assertEquals(waiting.taskId(), ticket.taskId());
                    assertEquals(waiting.team().testerSessionId(), ticket.sessionId());
                    assertEquals(script, gate.forOwner(project, ticket.id()).operation().script());
                    if (scenario.equals("policy_changed")) gate.setPolicy(project,
                        new CommandGate.Policy(0, List.of(op), List.of(), List.of(), "owner", null, false, false));
                    if (scenario.equals("graph_changed")) saveTeamGraph(true, true);
                    if (scenario.equals("dirty_waiting")) writeForeignEdit(copy);
                    if (scenario.equals("superseded")) acceptance.setCriteria(project, run, new AcceptanceModels.SetCriteria("replace", 1L,
                        List.of(new AcceptanceModels.Criterion("other", "different", "manual"))));
                    if (scenario.equals("cancelled")) store.database().write(c -> { BoardSessions.stop(c, project, run); return null; });
                    if (scenario.equals("restarted")) {
                        store.database().write(c -> { KernelDatabase.execute(c, "UPDATE run_delegations SET worker='old' WHERE run_id=?", run); return null; });
                        new RunDelegation(store, board, acceptance, turns(req -> { throw new AssertionError(); }),
                            workspaces, gate, null, null).status(project, run);
                    }
                    boolean approve = !List.of("owner_deny", "self_review", "review_withheld").contains(scenario);
                    var one = pool.submit(() -> gate.decide(project, ticket.id(), approve));
                    var two = pool.submit(() -> gate.decide(project, ticket.id(), approve));
                    one.get();
                    two.get();
                    queued = started.get();
                } finally {
                    pool.shutdownNow();
                }
            }
        } else {
            queued = service.start(project, run, input);
        }
        assertEquals(useReviewer && !scenario.equals("self_review") ? 1 : 0, commandReviews.get());
        var result = service.status(project, run);
        if (graph) {
            assertEquals("passed", result.state(), result.toString());
            assertEquals("alternate", result.agentId());
            assertEquals(List.of("answer contains fixed"), result.criteria());
            assertEquals("answer contains fixed", board.snapshot(project).tasks().getFirst().expectedResult());
            assertEquals("answer contains fixed", acceptance.snapshot(project, run).criteria().getFirst().items().getFirst().expected());
            assertEquals("Change the answer file", result.team().handoff());
            assertEquals(1, store.events(project, null).events().stream().filter(e -> e.type().equals("delegation.dispatching")).count());
            startGraph(service, "auto");
        } else {
            assertEquals("tester", json.valueToTree(queued).path("checkSource").asString());
            assertNull(queued.checkScript());
            assertEquals(result, service.start(project, run, new RunDelegation.Start("auto", "developer", "  ", "dispatcher", "tester")));
            assertEquals("delegation_exists", assertThrows(KernelProblem.class, () -> service.start(project, run,
                new RunDelegation.Start("auto", "developer", script, "dispatcher", "tester"))).code);
        }
        assertEquals(correctFormat || scenario.equals("invalid") ? 2 : 1, planCalls.get());
        boolean ran = succeeds || List.of("nonzero", "timeout").contains(scenario);
        int checks = !ran ? 0 : revise || scenario.equals("nonzero") ? 2 : 1;
        var tickets = gate.listForOwner(project);
        assertEquals(checks, tickets.stream().filter(ticket -> "done".equals(ticket.state())).count());
        for (var ticket : tickets) {
            assertEquals("tester", ticket.scope().agentId());
            assertEquals(op, ticket.operation());
            assertEquals(result.team().testerSessionId(), ticket.scope().sessionId());
            assertNotNull(ticket.verification());
            assertFalse(List.of("owner", "reviewing", "executing", "allowed").contains(ticket.state()));
        }
        assertEquals(java.util.Collections.nCopies(checks, script), scripts, result.toString());
        assertEquals(revise ? 2 : List.of("accepted", "nonzero", "format_corrected", "owner_approve", "review_auto").contains(scenario) ? 1 : 0, reviewCalls.get());
        assertEquals(succeeds ? "passed" : scenario.equals("restarted") ? "interrupted" : "failed", result.state(), result.toString());
        assertEquals(switch (scenario) {
            case "invalid" -> "invalid_check_plan_after_retry";
            case "nonzero" -> "check_failed";
            case "timeout" -> "check_timeout";
            case "stale_criteria" -> "acceptance_version_conflict";
            case "dirty", "dirty_waiting" -> "workspace_changed";
            case "revoked" -> "tester_unavailable";
            case "explicit_deny", "owner_deny", "review_deny", "review_withheld", "self_review" -> "check_denied";
            case "policy_changed", "superseded", "graph_changed" -> "check_authorization_changed";
            case "cancelled" -> "run_stopped";
            case "restarted" -> "service_restarted";
            default -> null;
        }, result.reason());
        var evidence = acceptance.snapshot(project, run);
        assertEquals(checks, evidence.reports().size());
        if (ran || scenario.equals("explicit_deny")) {
            assertEquals(script, result.checkScript());
            assertEquals(script, evidence.criteria().getLast().items().getFirst().method());
        }
        if (ran) {
            assertEquals(scenario.equals("timeout") ? "unavailable" : scenario.equals("nonzero") ? "failed" : "passed",
                evidence.reports().getLast().status());
        }
        assertNull(evidence.application());
        assertEquals("pending\n", Files.readString(repo.resolve("answer")));
    }

    @Test void onlyTeamCanOmitCheckAndRestrictedTesterCannotChooseIt() {
        var service = new RunDelegation(store, board, acceptance, turns(req -> { throw new AssertionError(); }),
            workspaces, gate, (checkout, script) -> { throw new AssertionError(); }, ignored -> {});
        assertEquals("invalid_request", assertThrows(KernelProblem.class, () ->
            service.start(project, run, new RunDelegation.Start("auto", "developer", ""))).code);
        saveTeamGraph(true, true);
        newTeamRun();
        assertEquals("tester_unavailable", assertThrows(KernelProblem.class, () ->
            service.start(project, run, new RunDelegation.Start("auto", "developer", null, "dispatcher", "tester"))).code);
        assertEquals("idle", service.status(project, run).state());
    }

    @Test void oldPersistedManualJobKeepsItsOwnerCheckOnReadAndReplay() {
        saveTeamGraph(true, false);
        newTeamRun();
        var service = new RunDelegation(store, board, acceptance, turns(req -> { throw new AssertionError(); }),
            workspaces, gate, (checkout, script) -> { throw new AssertionError(); }, ignored -> {});
        var input = teamStart();
        var queued = service.start(project, run, input);
        store.database().write(c -> {
            KernelDatabase.execute(c, "UPDATE run_delegations SET content=json_remove(content,'$.checkSource') WHERE run_id=?", run);
            return null;
        });
        var old = service.status(project, run);
        assertEquals(queued, old);
        assertEquals("owner", old.checkSource());
        assertEquals(old, service.start(project, run, input));
        assertEquals("delegation_exists", assertThrows(KernelProblem.class, () -> service.start(project, run,
            new RunDelegation.Start(input.commandId(), input.agentId(), null, input.dispatcherId(), input.testerId()))).code);
    }

    @Test void planningReservationKeepsProjectBusyBetweenTesterTurns() {
        saveTeamGraph(true, false);
        newTeamRun();
        var service = new RunDelegation(store, board, acceptance, turns(req -> { throw new AssertionError(); }),
            workspaces, gate, (checkout, script) -> { throw new AssertionError(); }, ignored -> {});
        var job = service.start(project, run, new RunDelegation.Start("auto", "developer", null, "dispatcher", "tester"));
        store.database().write(c -> {
            KernelDatabase.execute(c, "UPDATE run_delegations SET content=json_set(content,'$.state','planning_check') WHERE run_id=?", run);
            assertTrue(ProjectActivity.busy(c, project));
            assertEquals("session_reserved", assertThrows(KernelProblem.class, () ->
                RunDelegation.requireInteractiveSession(c, project, job.team().testerSessionId(), run)).code);
            return null;
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"checkScript\":\"   \"}", "{\"checkScript\":\"one\",\"checkScript\":\"two\"}",
        "{\"checkScript\":\"ok\"} {}", "{\"checkScript\":1}", "{\"checkScript\":\"ok\",\"verdict\":\"PASS\"}"})
    void rejectsMalformedProposalsBeforeAnyCommandRuns(String proposal) {
        assertEquals("invalid_check_plan", assertThrows(KernelProblem.class, () -> TesterCheckPlan.parse(proposal)).code);
    }

    private static void writeForeignEdit(Path copy) {
        try { Files.writeString(copy.resolve("unrelated"), "foreign edit"); }
        catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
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
