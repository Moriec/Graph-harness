package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "harness.api.token=message-test", "HARNESS_DEMO_TURNS=true",
    "HARNESS_LLM_STORAGE_KEY=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "HARNESS_TELEGRAM_TOKEN_FILE="})
class TelegramMiniAppMessageTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String TOKEN = "123456:mini-test-token";
    @TempDir static Path profile;
    @TempDir Path repo;
    @LocalServerPort int port;
    @Autowired OwnerChannel owner;
    @Autowired TelegramTokenCipher cipher;
    @Autowired KernelStore store;
    @Autowired KernelBoard board;
    @Autowired SessionTurns turns;
    @Autowired TelegramMiniAppAuth auth;
    String initData;
    String project;
    KernelModels.Run run;
    KernelBoard.Task task;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("HARNESS_KERNEL_DB_FILE", () -> profile.resolve("kernel.sqlite").toString());
        r.add("HARNESS_LLM_STORAGE_FILE", () -> profile.resolve("vault").toString());
    }

    @BeforeEach void bindAndOpenTask() throws Exception {
        owner.configureBot(123456, "Fixture", cipher.sealTelegramToken(TOKEN), false);
        store.database().write(c -> { KernelDatabase.execute(c, "DELETE FROM telegram_owner"); return null; });
        var binding = owner.newBinding();
        owner.receive(new OwnerChannel.Incoming(System.nanoTime(),
            515, 515, null, "/bind " + binding.code(), true));
        initData = TelegramMiniAppEndpointTest.signed(TOKEN, 515, Instant.now().getEpochSecond() + 2);
        KernelStoreTest.initGit(repo);
        project = store.openProject(repo.toString()).id();
        var entry = JSON.readTree("{\"id\":\"entry\",\"name\":\"Owner\"}");
        var worker = JSON.readTree("""
            {"id":"worker","name":"Writer","taskLimit":2,"route":{"connectionId":"fixture","model":"demo"}}
            """);
        store.saveGraph(project, new KernelModels.SaveGraph("graph", 0L, "entry", List.of(entry, worker), List.of()));
        run = store.startRun(project, new KernelModels.StartRun("run", "Goal", List.of(), null));
        task = claim("a");
    }

    private KernelBoard.Task claim(String id) {
        var opened = board.openTask(project, run.id(), new KernelBoard.NewTask(
            "open-" + id, run.entrySessionId(), id, "Expected", null, List.of()));
        return board.claim(project, opened.id(), "claim-" + id, "worker");
    }

    @Test void ownerFollowupUsesOneDesktopTurnAndCannotBeReplayedAgainstASibling() throws Exception {
        var sibling = claim("b");
        String command = UUID.randomUUID().toString();
        assertThat(conversation(task).path("canWrite").asBoolean()).isTrue();
        assertThat(conversation(sibling).path("canWrite").asBoolean(true)).isFalse();
        // Another ready session is ahead of the sibling in Electron's queue.
        assertThat(send(sibling, UUID.randomUUID().toString(), "Skip queue").statusCode()).isEqualTo(409);
        for (int attempt = 0; attempt < 2; attempt++) {
            var result = send(task, command, "Follow up");
            assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
            assertThat(JSON.readTree(result.body())).isEqualTo(JSON.readTree("{\"state\":\"completed\"}"));
        }
        assertThat(store.messages(project, task.sessionId())).extracting(KernelModels.Message::text)
            .containsExactly("Follow up", "Инструменты не выбраны.");
        assertThat(send(sibling, command, "Follow up").statusCode()).isEqualTo(409);
        assertThat(send(task, command, "Changed").statusCode()).isEqualTo(409);
        assertThat(store.messages(project, sibling.sessionId())).isEmpty();
    }

    @Test void validatesIdentityMessageLimitsAndCurrentTaskBeforeReservingATurn() throws Exception {
        String command = UUID.randomUUID().toString();
        assertThat(send(task, "1-1-1-1-1", "Follow up").statusCode()).isEqualTo(400);
        assertThat(send(task, command, " ").statusCode()).isEqualTo(400);
        assertThat(send(task, command, "x".repeat(4_001)).statusCode()).isEqualTo(400);
        var open = board.openTask(project, run.id(), new KernelBoard.NewTask(
            "open", run.entrySessionId(), "Open", "Expected", null, List.of()));
        assertThat(send(open, command, "Follow up").statusCode()).isEqualTo(404);
        var completed = claim("completed");
        board.complete(project, completed.id(), "complete", completed.sessionId(), "Done");
        assertThat(conversation(completed).path("canWrite").asBoolean(true)).isFalse();
        assertThat(send(completed, command, "Follow up").statusCode()).isEqualTo(409);
        store.database().write(c -> { BoardSessions.stop(c, project, run.id()); return null; });
        assertThat(conversation(task).path("canWrite").asBoolean(true)).isFalse();
        assertThat(send(task, command, "Follow up").statusCode()).isEqualTo(409);
        store.database().write(c -> { KernelDatabase.execute(c, "DELETE FROM telegram_owner"); return null; });
        var denied = send(task, command, "Private prompt");
        assertThat(denied.statusCode()).isEqualTo(401);
        assertThat(denied.body()).doesNotContain("Private prompt", initData, repo.toString());
        assertThat(store.messages(project, task.sessionId())).isEmpty();
        assertThat(store.messages(project, completed.sessionId())).isEmpty();
    }

    @Test void removedAssigneeLeavesHistoryReadableWithoutGrantingAWrite() throws Exception {
        store.appendMessage(project, task.sessionId(), new KernelModels.AppendMessage("old-note", "user", "Earlier note"));
        store.saveGraph(project, new KernelModels.SaveGraph("remove-worker", 1L, "entry",
            List.of(JSON.readTree("{\"id\":\"entry\",\"name\":\"Owner\"}")), List.of()));
        var page = conversation(task);
        assertThat(page.path("messages").findValuesAsString("text")).containsExactly("Earlier note");
        assertThat(page.path("canWrite").asBoolean(true)).isFalse();
        assertThat(send(task, UUID.randomUUID().toString(), "Follow up").statusCode()).isEqualTo(404);
        assertThat(store.messages(project, task.sessionId())).hasSize(1);
    }

    @Test void reservationRechecksBindingEvenForACachedCommand() throws Exception {
        String command = UUID.randomUUID().toString();
        assertThat(send(task, command, "Original").statusCode()).isEqualTo(200);
        KernelDatabase.Operation<String> resolve = db -> {
            auth.requireOwner(db, initData);
            return TelegramMiniAppWork.writableSession(db, project, task.id());
        };
        String previouslyAuthorized = store.database().read(resolve);
        store.database().write(c -> { KernelDatabase.execute(c, "DELETE FROM telegram_owner"); return null; });
        for (String id : List.of(command, UUID.randomUUID().toString())) {
            assertThatThrownBy(() -> turns.executeAuthorized(project, previouslyAuthorized,
                new SessionTurns.Input("telegram:miniapp:" + id, "Original"), resolve))
                .isInstanceOfSatisfying(KernelProblem.class, failure -> assertThat(failure.status.value()).isEqualTo(401));
        }
        assertThat(store.messages(project, task.sessionId())).hasSize(2);
    }

    @Test void neverRoutesThroughASiblingSessionIdFromAnInconsistentAssignment() throws Exception {
        var sibling = claim("sibling");
        store.database().write(c -> {
            KernelDatabase.execute(c, "UPDATE board_tasks SET session_id=? WHERE project_id=? AND id=?",
                sibling.sessionId(), project, task.id());
            return null;
        });
        var denied = send(task, UUID.randomUUID().toString(), "Private followup");
        assertThat(denied.statusCode()).isEqualTo(404);
        assertThat(denied.body()).doesNotContain("Private followup", initData, repo.toString(), sibling.sessionId());
        assertThat(store.messages(project, sibling.sessionId())).isEmpty();
    }

    private JsonNode conversation(KernelBoard.Task target) throws Exception {
        var result = post("conversation", Map.of("initData", initData, "projectId", project, "taskId", target.id()));
        assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
        return JSON.readTree(result.body());
    }

    private HttpResponse<String> send(KernelBoard.Task target, String command, String text) throws Exception {
        return post("message", Map.of("initData", initData, "projectId", project, "taskId", target.id(),
            "commandId", command, "text", text));
    }

    private HttpResponse<String> post(String operation, Map<String, String> body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/miniapp/" + operation))
            .header("Content-Type","application/json")
            .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }
}
