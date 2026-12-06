package dev.graphharness.kernel;

import static dev.graphharness.turn.TurnLoop.*;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class CollectiveDelegationTest {
    @TempDir Path temp;
    final JsonMapper json = new JsonMapper();
    final List<String> ids = List.of("lead", "artist", "qa");
    final List<String> calls = new ArrayList<>();
    KernelStore store;
    RunDelegation service;
    String project, run;
    boolean failArtist = true;
    boolean badBallot;
    boolean revokeDuringCall;

    @BeforeEach void setup() throws Exception {
        var repo = Files.createDirectory(temp.resolve("repo"));
        for (var args : List.of(List.of("init", "-b", "main"), List.of("-c", "user.name=T", "-c",
                "user.email=t@example.org", "commit", "--allow-empty", "-m", "base"))) {
            var git = new ArrayList<>(List.of("git", "-C", repo.toString()));
            git.addAll(args);
            assertEquals(0, new ProcessBuilder(git).start().waitFor());
        }
        store = new KernelStore(temp.resolve("db"));
        project = store.openProject(repo.toString()).id();
        saveGraph(true);
        var started = store.startRun(project, new KernelModels.StartRun("run", "Ask everyone to propose a change and vote", List.of(), null));
        run = started.id();
        store.appendMessage(project, started.entrySessionId(), new KernelModels.AppendMessage("private", "user", "private-history-marker"));
        service = new RunDelegation(store, new KernelBoard(store), new AcceptanceStore(store),
            new SessionTurns(store, request -> {
                var id = request.scope().agentId();
                String prompt = request.messages().getLast().text();
                assertTrue(request.tools().isEmpty());
                assertFalse(request.messages().stream().anyMatch(m -> m.text() != null && m.text().contains("private-history-marker")));
                String result;
                if (prompt.contains("developerId")) {
                    calls.add("plan");
                    result = json.writeValueAsString(Map.of("mode","collective","assignments",ids.stream()
                        .map(agent -> Map.of("agentId", agent, "assignment", "Concrete task for " + agent)).toList()));
                } else if (prompt.contains("APPROVE")) {
                    calls.add("vote:" + id);
                    assertTrue(prompt.contains("shared result"));
                    result = badBallot && id.equals("qa") ? "guess" : id.equals("qa") ? "REVISE" : "APPROVE";
                } else if (prompt.contains("Synthesize")) {
                    calls.add("synthesis");
                    ids.forEach(agent -> assertTrue(prompt.contains("answer by " + agent)));
                    result = "shared result";
                } else {
                    calls.add("contribution:" + id);
                    assertTrue(prompt.contains("Concrete task for " + id));
                    assertFalse(prompt.contains("answer by "));
                    if (revokeDuringCall && id.equals("artist")) saveGraph(false);
                    result = failArtist && id.equals("artist") ? "" : "answer by " + id;
                }
                return new Reply(request.requestId(), Message.assistant(result, List.of(), null), Telemetry.unknown());
            }), new RunWorkspace(temp.resolve("data")), null, (copy, script) -> { throw new AssertionError(); }, Runnable::run);
    }

    private void saveGraph(boolean includeArtistLink) {
        var graph = store.snapshot(project).graph();
        var agents = ids.stream().map(id -> (JsonNode) json.valueToTree(Map.of("id",id,"name",id,
            "description","profile for " + id,"route",Map.of("connectionId","test","model","test-model")))).toList();
        var links = ids.stream().skip(1).filter(id -> includeArtistLink || !id.equals("artist")).map(id -> (JsonNode)
            json.valueToTree(Map.of("fromAgentId","lead","toAgentId",id,"permissions",List.of("handoff","question")))).toList();
        store.saveGraph(project, new KernelModels.SaveGraph("graph-" + graph.revision(), graph.revision(), "lead", agents, links));
    }

    JsonNode status() { return json.valueToTree(service.status(project,run)); }
    void start() { service.startGraph(project,run,new RunDelegation.GraphStart("s",null)); }

    @Test void otherAgentsFinishAndOnlyMissingResponsesAreRetried() throws Exception {
        start();
        assertEquals("waiting_for_members", status().path("state").asString(), status().toString());
        assertEquals(List.of("plan","contribution:lead","contribution:artist","contribution:qa"), calls);
        assertEquals("answer by qa",status().at("/collective/members/2/contribution").asString());
        assertTrue(status().at("/collective/summary").isNull());
        failArtist = false;
        badBallot = true;
        retry("retry1");
        assertEquals("waiting_for_members",status().path("state").asString());
        assertEquals("shared result",status().at("/collective/summary").asString());
        assertNull(status().at("/collective/outcome").asString(null));
        badBallot = false;
        retry("retry1");
        assertEquals("waiting_for_members",status().path("state").asString());
        retry("retry2");
        assertEquals("collective_completed",status().path("state").asString());
        assertEquals("approved",status().at("/collective/outcome").asString());
        assertEquals("REVISE",status().at("/collective/members/2/vote").asString());
        assertEquals(List.of("plan","contribution:lead","contribution:artist","contribution:qa","contribution:artist",
            "synthesis","vote:lead","vote:artist","vote:qa","vote:qa"), calls);
    }

    @Test void inaccessibleMemberBlocksBallotsUntilTheGrantIsRestored() throws Exception {
        failArtist = false;
        saveGraph(false);
        start();
        assertEquals("waiting_for_members",status().path("state").asString(),status().toString());
        assertEquals("collective_link_denied",status().at("/collective/members/1/reason").asString());
        assertEquals(List.of("plan","contribution:lead","contribution:qa"),calls);
        saveGraph(true);
        retry("retry");
        assertEquals("collective_completed",status().path("state").asString());
    }

    @Test void linkRevokedDuringTheMemberTurnSuppressesItsResponse() {
        failArtist = false;
        revokeDuringCall = true;
        start();
        assertEquals("waiting_for_members", status().path("state").asString());
        assertTrue(status().at("/collective/members/1/contribution").isNull());
        assertEquals("answer by qa", status().at("/collective/members/2/contribution").asString());
        assertFalse(calls.contains("synthesis"));
    }

    @Test void restartPreservesACompletedTurnBetweenTheJournalAndTheCollectiveCheckpoint() throws Exception {
        start();
        var active = (tools.jackson.databind.node.ObjectNode) status();
        var saved = active.at("/collective/members/2");
        active.put("state", "collecting").put("agentId", "qa").put("sessionId", saved.get("sessionId").asString());
        ((tools.jackson.databind.node.ObjectNode)saved).putNull("contribution");
        store.database().write(c -> {
            KernelDatabase.execute(c, "UPDATE run_delegations SET content=?, worker='old-process' WHERE project_id=? AND run_id=?",
                json.writeValueAsString(active), project, run);
            return null;
        });
        var restarted = new RunDelegation(store, new KernelBoard(store), new AcceptanceStore(store),
            new SessionTurns(store, req -> { throw new AssertionError("Recovery dispatched a model turn"); }),
            new RunWorkspace(temp.resolve("data")), null, null, Runnable::run);
        var recovered = json.valueToTree(restarted.status(project, run));
        assertEquals("waiting_for_members", recovered.get("state").asString());
        assertEquals("answer by qa", recovered.at("/collective/members/2/contribution").asString());
        assertTrue(recovered.at("/collective/members/1/contribution").isNull());
    }

    private void retry(String key) throws Exception {
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(new RunDelegationController(service)).build();
        var result = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
            .post("/api/v1/kernel/projects/{p}/runs/{r}/delegation/graph/retry",project,run)
            .contentType("application/json").content(json.writeValueAsString(Map.of("commandId",key)))).andReturn();
        assertEquals(202,result.getResponse().getStatus(), result.getResponse().getContentAsString());
    }
}
