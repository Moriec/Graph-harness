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
import tools.jackson.databind.json.JsonMapper;

class KernelBoardTest {
    private static final JsonMapper JSON = new JsonMapper();
    @TempDir
    Path root;
    private KernelStore store;
    private KernelBoard board;
    private Path database;
    private String project;
    private KernelModels.Run run;

    @BeforeEach
    void openBoard() throws Exception {
        database = root.resolve("board.sqlite");
        var repository = Files.createDirectory(root.resolve("repository"));
        KernelStoreTest.initGit(repository);
        store = new KernelStore(database);
        project = store.openProject(repository.toString()).id();
        store.saveGraph(project, new KernelModels.SaveGraph("graph", 0L, "entry", List.of(
            JSON.createObjectNode().put("id", "entry").put("name", "Entry"),
            JSON.createObjectNode().put("id", "a").put("name", "Worker").put("taskLimit", 1),
            JSON.createObjectNode().put("id", "b").put("name", "Worker").put("taskLimit", 1)),
            List.of(JSON.createObjectNode().put("fromAgentId", "entry").put("toAgentId", "a")
                .set("permissions", JSON.createArrayNode().add("task")),
                JSON.createObjectNode().put("fromAgentId", "a").put("toAgentId", "b")
                .set("permissions", JSON.createArrayNode().add("task")))));
        run = store.startRun(project, new KernelModels.StartRun("run", "Fix form", List.of(), null));
        board = new KernelBoard(store);
    }

    @Test
    void oneTaskHasOneWinnerAcrossConcurrentConnections() throws Exception {
        var task = publish("common", null, List.of());
        var otherBoard = new KernelBoard(new KernelStore(database));
        var go = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> {
                go.await();
                return attempt(board, task.id(), "claim-a", "a");
            });
            var b = pool.submit(() -> {
                go.await();
                return attempt(otherBoard, task.id(), "claim-b", "b");
            });
            go.countDown();
            assertThat(List.of(a.get(), b.get())).containsExactlyInAnyOrder("accepted", "task_unavailable");
        }
        var card = board.snapshot(project).tasks().getFirst();
        assertThat(card.assigneeAgentId()).isIn("a", "b");
        assertThat(card.sessionId()).isNotBlank();
        assertThat(store.events(project, null).events())
            .filteredOn(event -> event.type().equals("task.claimed")).hasSize(1);
    }

    @Test
    void capacityIsAtomicForDifferentTasksAndPersistsWhileWaiting() throws Exception {
        var first = publish("first", null, List.of());
        var second = publish("second", null, List.of());
        var otherBoard = new KernelBoard(new KernelStore(database));
        var go = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> {
                go.await();
                return attempt(board, first.id(), "claim-a", "a");
            });
            var b = pool.submit(() -> {
                go.await();
                return attempt(otherBoard, second.id(), "claim-b", "a");
            });
            go.countDown();
            assertThat(List.of(a.get(), b.get())).containsExactlyInAnyOrder("accepted", "task_capacity_exhausted");
        }
        var accepted = board.snapshot(project).tasks().stream()
            .filter(task -> task.status().equals("accepted")).findFirst().orElseThrow();
        var firstTurn = board.beginTurn(project, accepted.sessionId(), "begin");
        board.finishTurn(project, accepted.sessionId(), "wait", firstTurn.leaseId(), "waiting");
        assertThat(board.dispatch(project, "a").kind()).isEqualTo("idle");
        var standalone = store.openRunSession(project, run.id(), new KernelModels.OpenSession("independent", "a"));
        assertThat(board.dispatch(project, "a").sessionId()).isEqualTo(standalone.id());
        var independentTurn = board.beginTurn(project, standalone.id(), "standalone-begin");
        assertThat(board.dispatch(project, "a").kind()).isEqualTo("idle");
        board.finishTurn(project, standalone.id(), "standalone-finished", independentTurn.leaseId(), "completed");
        board.resume(project, accepted.sessionId(), "reply", false);
        assertThat(board.dispatch(project, "a").sessionId()).isEqualTo(accepted.sessionId());
    }

    @Test
    void addressedAndDependentTasksKeepResultsAndScopeAfterReopening() {
        var parent = publish("parent", "a", List.of());
        var child = publish("child", null, List.of(parent.id()));
        assertThat(parent.targetAgentId()).isEqualTo("a");
        assertThat(parent.assigneeAgentId()).isNull();
        assertThatThrownBy(() -> board.claim(project, parent.id(), "denied", "b"))
            .hasMessage("Task is addressed to another agent");
        assertThatThrownBy(() -> board.claim(project, child.id(), "blocked", "b"))
            .hasMessage("Task dependencies are incomplete");
        var accepted = board.claim(project, parent.id(), "claim", "a");
        var completed = board.complete(project, parent.id(), "complete", accepted.sessionId(), "Fixed");
        assertThat(completed.status()).isEqualTo("completed");
        assertThat(board.dispatch(project, "b").taskId()).isEqualTo(child.id());

        var reopened = new KernelBoard(new KernelStore(database));
        assertThat(reopened.snapshot(project).tasks().getFirst()).isEqualTo(completed);
        assertThat(store.snapshot(project).sessions()).anyMatch(session -> session.id().equals(completed.sessionId()));
        var other = store.openPersonal();
        assertThat(reopened.snapshot(other.id()).tasks()).isEmpty();
        assertThatThrownBy(() -> reopened.claim(other.id(), parent.id(), "foreign", "a")).hasMessage("Task not found");
    }

    @Test
    void transferKeepsOldAssigneeUntilNewAgentAccepts() {
        var task = publish("handover", null, List.of());
        var original = board.claim(project, task.id(), "assign-first", "a");
        var proposed = board.proposeTransfer(project, task.id(), "propose", original.sessionId(), "b");
        assertThat(proposed.assigneeAgentId()).isEqualTo("a");
        assertThat(proposed.transferToAgentId()).isEqualTo("b");
        var transferred = board.claim(project, task.id(), "assign-second", "b");
        assertThat(transferred.assigneeAgentId()).isEqualTo("b");
        assertThat(transferred.sessionId()).isNotEqualTo(original.sessionId());
        assertThat(board.dispatch(project, "a").kind()).isEqualTo("idle");
        assertThatThrownBy(() -> board.complete(project, task.id(), "wrong", original.sessionId(), "Old result"))
            .hasMessage("Task belongs to another session");
    }

    @Test
    void yieldingRequeuesAtTailAndStaleFinishCannotReleaseTheNewLease() {
        var first = store.openRunSession(project, run.id(), new KernelModels.OpenSession("first-session", "a"));
        var second = store.openRunSession(project, run.id(), new KernelModels.OpenSession("second-session", "a"));
        var turn = board.beginTurn(project, first.id(), "begin-first");
        board.finishTurn(project, first.id(), "yield-first", turn.leaseId(), "ready");
        assertThat(board.dispatch(project, "a").sessionId()).isEqualTo(second.id());
        var other = board.beginTurn(project, second.id(), "begin-second");
        board.finishTurn(project, second.id(), "done-second", other.leaseId(), "completed");
        var next = board.beginTurn(project, first.id(), "begin-again");
        assertThat(next.leaseId()).isNotEqualTo(turn.leaseId());
        assertThatThrownBy(() -> board.finishTurn(project, first.id(), "stale", turn.leaseId(), "completed"))
            .hasMessage("Turn lease is no longer active");
        assertThat(board.dispatch(project, "a").kind()).isEqualTo("idle");
        board.finishTurn(project, first.id(), "done-first", next.leaseId(), "completed");
    }

    @Test
    void completingTaskKeepsItsModelSlotUntilItsOwnTurnFinishes() {
        var first = publish("first", null, List.of());
        var second = publish("second", null, List.of());
        var assigned = board.claim(project, first.id(), "assign-first", "a");
        var active = board.beginTurn(project, assigned.sessionId(), "live");
        board.complete(project, first.id(), "publish-result", assigned.sessionId(), "Done");
        var next = board.claim(project, second.id(), "assign-second", "a");
        assertThatThrownBy(() -> board.beginTurn(project, next.sessionId(), "blocked"))
            .hasMessage("Agent model slot is occupied");
        assertThat(board.finishTurn(project, assigned.sessionId(), "actual-finish", active.leaseId(), "ready").status())
            .isEqualTo("completed");
        assertThat(board.dispatch(project, "a").sessionId()).isEqualTo(next.sessionId());
    }

    @Test
    void previousProcessTurnRequiresExplicitReconciliation() throws Exception {
        var session = store.openRunSession(project, run.id(), new KernelModels.OpenSession("session", "a"));
        board.beginTurn(project, session.id(), "begin");
        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + database);
             var sql = connection.createStatement()) {
            sql.executeUpdate("UPDATE board_sessions SET worker = 'stopped-process' WHERE status = 'running'");
        }
        var reopened = new KernelBoard(new KernelStore(database));
        assertThat(reopened.work(project, session.id()).status()).isEqualTo("outcome_unknown");
        assertThat(reopened.dispatch(project, "a").kind()).isEqualTo("idle");
        assertThatThrownBy(() -> reopened.resume(project, session.id(), "unsafe", false))
            .hasMessage("Previous turn outcome must be reconciled before resuming");
        reopened.resume(project, session.id(), "reconciled", true);
        assertThat(reopened.dispatch(project, "a").sessionId()).isEqualTo(session.id());
    }

    private KernelBoard.Task publish(String id, String target, List<String> dependsOn) {
        return board.openTask(project, run.id(), new KernelBoard.NewTask(id, run.entrySessionId(), id,
            "Verified output", target, dependsOn));
    }

    private String attempt(KernelBoard board, String task, String command, String agent) {
        try {
            return board.claim(project, task, command, agent).status();
        } catch (KernelProblem problem) {
            return problem.code;
        }
    }
}
