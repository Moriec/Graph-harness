package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class KernelRoutingTest {
    private static final JsonMapper JSON = new JsonMapper();
    @TempDir
    Path directories;
    private Path database;
    private KernelStore store;
    private KernelBoard board;
    private KernelRouting routing;
    private String project;
    private KernelModels.Run run;

    @BeforeEach
    void configure() throws Exception {
        database = directories.resolve("routing.sqlite");
        store = new KernelStore(database);
        board = new KernelBoard(store);
        routing = new KernelRouting(store, board);
        project = open("first");
        store.saveGraph(project, graph("graph", 0L, true));
        run = store.startRun(project, new KernelModels.StartRun("run", "Original request", List.of(), null));
    }

    @Test
    void directAndRoutedRepliesReachTheSameRunConversation() throws Exception {
        String entry = run.entrySessionId();
        assertThat(routing.conversation(project, run.id()).agentId()).isEqualTo("entry");
        var first = routing.message(project, run.id(), new KernelRouting.ConversationMessage("direct", entry, "I can help"));
        assertThat(first.message().role()).isEqualTo("assistant");
        routing.message(project, run.id(), new KernelRouting.ConversationMessage("user", null, "Please test the form"));
        var moved = routing.handoff(project, run.id(), new KernelRouting.Handoff("handoff", entry, "worker", "Specialization"));
        assertThat(moved.agentId()).isEqualTo("worker");
        assertThat(store.messages(project, moved.sessionId())).extracting(KernelModels.Message::text)
            .containsExactly("Please test the form");
        assertThatThrownBy(() -> routing.message(project, run.id(),
            new KernelRouting.ConversationMessage("late", entry, "Stale response")))
            .isInstanceOf(KernelProblem.class).hasMessage("Session is no longer the conversation responder");
        var newStore = new KernelStore(database);
        var reopened = new KernelRouting(newStore, new KernelBoard(newStore));
        var routed = reopened.message(project, run.id(),
            new KernelRouting.ConversationMessage("routed", moved.sessionId(), "The form passed"));
        assertThat(routed.sessionId()).isEqualTo(moved.sessionId());
        assertThat(routed.message().text()).isEqualTo("The form passed");
        assertThat(reopened.conversation(project, run.id())).isEqualTo(moved);
        assertThat(store.getRun(project, run.id()).responsibleAgentId()).isEqualTo("entry");
    }

    @Test
    void liveQuestionGrantsAreRecheckedAndReplyWakesOnlyItsOriginatingSession() {
        String entry = run.entrySessionId();
        var other = store.openRunSession(project, run.id(), new KernelModels.OpenSession("independent", "entry"));
        var oldPeers = routing.peers(project, "entry");
        assertThat(oldPeers.peers()).singleElement().satisfies(peer ->
            assertThat(peer.permissions()).containsExactly("question", "handoff", "task"));

        store.saveGraph(project, graph("removed", 1L, false));
        assertThat(routing.peers(project, "entry").peers()).isEmpty();
        var input = new KernelRouting.Ask("ask", "worker", "Did the submit event fire?", List.of("Only selected context"));
        assertThatThrownBy(() -> routing.ask(project, entry, input))
            .isInstanceOf(KernelProblem.class).hasMessage("Current graph does not allow this question");

        store.saveGraph(project, graph("restored", 2L, true));
        var question = routing.ask(project, entry, input);
        assertThat(board.work(project, entry).status()).isEqualTo("waiting");
        assertThat(board.work(project, other.id()).status()).isEqualTo("ready");
        assertThat(store.messages(project, question.answerSessionId())).extracting(KernelModels.Message::text)
            .singleElement().asString().contains("Only selected context");

        store.saveGraph(project, graph("removed-again", 3L, false));
        assertThat(routing.question(project, question.id()).blockReason()).isEqualTo("question_link_revoked");
        var reply = new KernelRouting.Reply("reply", question.answerSessionId(), "Exactly once");
        assertThatThrownBy(() -> routing.reply(project, question.id(), reply)).hasMessage("Question is blocked");
        assertThat(store.events(project, null).events()).anyMatch(event -> event.type().equals("question.blocked"));

        store.saveGraph(project, graph("restored-again", 4L, true));
        var newStore = new KernelStore(database);
        var reopenedBoard = new KernelBoard(newStore);
        var reopened = new KernelRouting(newStore, reopenedBoard);
        assertThat(reopened.peers(project, "worker").peers()).isEmpty();
        var answered = reopened.reply(project, question.id(), reply);
        assertThat(answered.status()).isEqualTo("answered");
        assertThat(reopened.reply(project, question.id(), reply)).isEqualTo(answered);
        assertThat(newStore.messages(project, entry)).extracting(KernelModels.Message::text).containsExactly("Exactly once");
        assertThat(newStore.messages(project, other.id())).isEmpty();
        assertThat(reopenedBoard.work(project, entry).status()).isEqualTo("ready");
    }

    @Test
    void replyDeliveredDuringALiveOriginTurnKeepsItReadyAfterFinish() {
        String entry = run.entrySessionId();
        var lease = board.beginTurn(project, entry, "turn");
        var question = routing.ask(project, entry, new KernelRouting.Ask("ask", "worker", "Question", List.of()));
        assertThat(board.work(project, entry).status()).isEqualTo("running");
        routing.reply(project, question.id(), new KernelRouting.Reply("reply", question.answerSessionId(), "Answer"));
        assertThat(board.work(project, entry).status()).isEqualTo("running");
        assertThat(board.finishTurn(project, entry, "done", lease.leaseId(), "waiting").status()).isEqualTo("ready");
    }

    @Test
    void originCanAwaitOnlyOneQuestionAndLateReplyCannotReopenClosedSession() {
        String entry = run.entrySessionId();
        var lease = board.beginTurn(project, entry, "live");
        var first = routing.ask(project, entry, new KernelRouting.Ask("ask", "worker", "First", List.of()));
        assertThatThrownBy(() -> routing.ask(project, entry,
            new KernelRouting.Ask("other", "worker", "Second", List.of())))
            .hasMessage("Session already has an unanswered question");
        board.finishTurn(project, entry, "done", lease.leaseId(), "completed");
        assertThat(board.work(project, entry).status()).isEqualTo("completed");
        routing.reply(project, first.id(), new KernelRouting.Reply("late", first.answerSessionId(), "Late answer"));
        assertThat(board.work(project, entry).status()).isEqualTo("completed");
        assertThat(board.dispatch(project, "entry").kind()).isEqualTo("idle");
    }

    @Test
    void personalTransferIsAtomicAcrossClientsAndReturnsOnlyTheResult() throws Exception {
        var personal = store.openPersonal();
        var other = open("second");
        store.appendMessage(personal.id(), personal.personalSessionId(),
            new KernelModels.AppendMessage("private-notes", "user", "Personal history stays here"));
        var invalid = new KernelRouting.TransferInput("wrong", other, "Inaccessible entry", List.of());
        assertThatThrownBy(() -> routing.transfer(personal.id(), personal.personalSessionId(), invalid))
            .isInstanceOf(KernelProblem.class).hasMessage("Target project has no entry agent");
        assertThat(board.snapshot(other).tasks()).isEmpty();

        var request = new KernelRouting.TransferInput("transfer", project, "Verify one submission", List.of("form-fixture"));
        var independentStore = new KernelStore(database);
        var secondClient = new KernelRouting(independentStore, new KernelBoard(independentStore));
        var go = new CountDownLatch(1);
        KernelRouting.Transfer transfer;
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> {
                go.await();
                return routing.transfer(personal.id(), personal.personalSessionId(), request);
            });
            var b = pool.submit(() -> {
                go.await();
                return secondClient.transfer(personal.id(), personal.personalSessionId(), request);
            });
            go.countDown();
            transfer = a.get();
            assertThat(transfer).isEqualTo(b.get());
        }
        assertThat(board.snapshot(project).tasks()).singleElement().satisfies(task -> {
            assertThat(task.id()).isEqualTo(transfer.taskId());
            assertThat(task.targetAgentId()).isEqualTo("entry");
            assertThat(task.title()).isEqualTo("Verify one submission");
        });
        assertThat(board.snapshot(other).tasks()).isEmpty();
        var destination = store.getRun(project, transfer.runId());
        assertThat(store.messages(project, destination.entrySessionId())).extracting(KernelModels.Message::text)
            .singleElement().asString().contains("form-fixture").doesNotContain("Personal history stays here");

        var claimed = board.claim(project, transfer.taskId(), "take", "entry");
        board.complete(project, transfer.taskId(), "finish", claimed.sessionId(), "Test passed");
        var follow = secondClient.transferStatus(personal.id(), personal.personalSessionId(), transfer.taskId());
        assertThat(follow.status()).isEqualTo("completed");
        assertThat(follow.result()).isEqualTo("Test passed");
        assertThat(store.messages(personal.id(), personal.personalSessionId()))
            .extracting(KernelModels.Message::text)
            .anyMatch(text -> text.contains(transfer.taskId()) && text.contains("Test passed"));
    }

    private String open(String directory) throws Exception {
        Path path = Files.createDirectory(directories.resolve(directory));
        KernelStoreTest.initGit(path);
        return store.openProject(path.toString()).id();
    }

    private KernelModels.SaveGraph graph(String command, long revision, boolean hasLink) {
        JsonNode link = JSON.createObjectNode().put("fromAgentId", "entry").put("toAgentId", "worker")
            .set("permissions", JSON.createArrayNode().add("question").add("handoff").add("task"));
        return new KernelModels.SaveGraph(command, revision, "entry", List.of(
            JSON.createObjectNode().put("id", "entry").put("name", "Entry"),
            JSON.createObjectNode().put("id", "worker").put("name", "Worker")), hasLink ? List.of(link) : List.of());
    }
}
