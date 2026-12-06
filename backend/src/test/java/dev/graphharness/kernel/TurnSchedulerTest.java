package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.graphharness.turn.TurnLoop;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class TurnSchedulerTest {
    @TempDir
    Path directories;
    private Path database;
    private KernelStore store;
    private KernelBoard board;
    private String project;
    private String agent;
    private String first;

    @BeforeEach
    void configure() {
        database = directories.resolve("scheduler.sqlite");
        store = new KernelStore(database);
        board = new KernelBoard(store);
        var personal = store.openPersonal();
        project = personal.id();
        first = personal.personalSessionId();
        agent = store.snapshot(project).graph().entryAgentId();
        var json = new JsonMapper();
        var node = json.createObjectNode().put("id", agent).put("name", "Lead");
        node.putObject("route").put("connectionId", "fixture").put("model", "demo");
        node.putArray("permissions").add("read_goal");
        store.saveGraph(project, new KernelModels.SaveGraph("setup", 1L, agent, List.of(node), List.of()));
    }

    @Test
    void runningGatewayOwnsTheBoardsOnlySlotAndThenYieldsToTheNextSession() throws Exception {
        String second = addSession();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var turns = new SessionTurns(store, request -> waitInGateway(request, entered, release));
        try (var workers = Executors.newSingleThreadExecutor()) {
            var active = workers.submit(() -> turns.execute(project, first, input("one")));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(board.work(project, first).status()).isEqualTo("running");
                assertThat(board.dispatch(project, agent).kind()).isEqualTo("idle");
                assertThatThrownBy(() -> board.beginTurn(project, second, "board-attempt"))
                    .isInstanceOfSatisfying(KernelProblem.class, problem -> assertThat(problem.code).isEqualTo("agent_model_busy"));
            } finally {
                release.countDown();
            }
            assertThat(active.get(5, TimeUnit.SECONDS).state()).isEqualTo("completed");
        }
        assertThat(board.dispatch(project, agent).sessionId()).isEqualTo(second);
        assertThatThrownBy(() -> board.beginTurn(project, first, "too-early"))
            .isInstanceOfSatisfying(KernelProblem.class, problem -> assertThat(problem.code).isEqualTo("session_not_ready"));
        assertThat(turns.execute(project, second, input("second")).state()).isEqualTo("completed");
        assertThat(board.dispatch(project, agent).sessionId()).isEqualTo(first);
    }

    @Test
    void manualPersonalTurnCanSelectAnyReadyChatAndStillNeedsTheAgentSlot() {
        String second = store.openPersonalSession(project, new KernelModels.OpenPersonalSession("another-chat")).id();
        var turns = new SessionTurns(store, TurnSchedulerTest::reply);
        assertThat(board.dispatch(project, agent).sessionId()).isEqualTo(first);
        assertThatThrownBy(() -> board.beginTurn(project, second, "not-fifo"))
            .isInstanceOfSatisfying(KernelProblem.class, p -> assertThat(p.code).isEqualTo("session_not_ready"));
        var runSession = addSession();
        assertThatThrownBy(() -> turns.execute(project, runSession, input("run-must-queue")))
            .isInstanceOfSatisfying(KernelProblem.class, p -> assertThat(p.code).isEqualTo("session_not_ready"));
        assertThat(turns.execute(project, second, input("choose-second")).state()).isEqualTo("completed");
        var lease = board.beginTurn(project, first, "first-slot").leaseId();
        assertThatThrownBy(() -> turns.execute(project, second, input("occupied")))
            .isInstanceOfSatisfying(KernelProblem.class, p -> assertThat(p.code).isEqualTo("agent_model_busy"));
        board.finishTurn(project, first, "wait-first", lease, "waiting");
        assertThatThrownBy(() -> turns.execute(project, first, input("waiting")))
            .isInstanceOfSatisfying(KernelProblem.class, p -> assertThat(p.code).isEqualTo("session_not_ready"));
    }

    @Test
    void gatewayCanAdoptABoardLeaseAndOnlyItsOwningTurnCanFinishIt() throws Exception {
        var lease = board.beginTurn(project, first, "board-lease").leaseId();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var turns = new SessionTurns(store, request -> waitInGateway(request, entered, release));
        try (var workers = Executors.newSingleThreadExecutor()) {
            var active = workers.submit(() -> turns.execute(project, first, new SessionTurns.Input("adopt", "Work", lease)));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> board.finishTurn(project, first, "manual-finish", lease, "completed"))
                    .isInstanceOfSatisfying(KernelProblem.class, problem -> assertThat(problem.code).isEqualTo("turn_lease_owned"));
                assertThatThrownBy(() -> turns.execute(project, first, new SessionTurns.Input("competing", "Work", lease)))
                    .isInstanceOfSatisfying(KernelProblem.class, problem -> assertThat(problem.code).isEqualTo("turn_lease_owned"));
            } finally {
                release.countDown();
            }
            assertThat(active.get(5, TimeUnit.SECONDS).state()).isEqualTo("completed");
        }
        var fresh = board.beginTurn(project, first, "fresh").leaseId();
        assertThat(fresh).isNotEqualTo(lease);
        assertThatThrownBy(() -> board.finishTurn(project, first, "late", lease, "completed"))
            .isInstanceOfSatisfying(KernelProblem.class, problem -> assertThat(problem.code).isEqualTo("stale_turn_lease"));
        assertThat(board.finishTurn(project, first, "finish-fresh", fresh, "ready").status()).isEqualTo("ready");
    }

    @Test
    void ambiguousGatewayOutcomeBlocksRedispatchUntilExplicitReconciliation() {
        var requests = new AtomicInteger();
        var failing = new SessionTurns(store, request -> {
            requests.incrementAndGet();
            throw new TurnLoop.GatewayFailure("timeout", "unknown", TurnLoop.Telemetry.unknown());
        });
        var result = failing.execute(project, first, input("ambiguous"));
        assertThat(result.state()).isEqualTo("outcome_unknown");
        assertThat(failing.execute(project, first, input("ambiguous"))).isEqualTo(result);
        assertThat(board.work(project, first).status()).isEqualTo("outcome_unknown");
        assertThatThrownBy(() -> failing.execute(project, first, input("unsafe-retry")))
            .isInstanceOfSatisfying(KernelProblem.class, problem -> assertThat(problem.code).isEqualTo("turn_outcome_unknown"));
        assertThat(requests).hasValue(1);
        var safe = new SessionTurns(store, TurnSchedulerTest::reply);
        String sibling = addSession();
        assertThat(safe.execute(project, sibling, input("independent")).state()).isEqualTo("completed");
        assertThat(board.work(project, first).status()).isEqualTo("outcome_unknown");
        var siblingLease = board.beginTurn(project, sibling, "retire-independent").leaseId();
        board.finishTurn(project, sibling, "retired-independent", siblingLease, "completed");
        board.resume(project, first, "reconcile", true);
        assertThat(safe.execute(project, first, input("confirmed-retry")).state()).isEqualTo("completed");
    }

    @Test
    void replayCannotAdoptAnotherLeaseOrApplyItToAnotherSession() {
        var requests = new AtomicInteger();
        var turns = new SessionTurns(store, request -> {
            requests.incrementAndGet();
            return reply(request);
        });
        var completed = turns.execute(project, first, input("saved"));
        var next = board.beginTurn(project, first, "next-board-attempt");
        var replay = turns.execute(project, first, new SessionTurns.Input("saved", "Work", next.leaseId()));
        assertThat(replay).isEqualTo(completed);
        String sibling = addSession();
        assertThatThrownBy(() -> turns.execute(project, sibling, new SessionTurns.Input("wrong-session", "Work", next.leaseId())))
            .isInstanceOfSatisfying(KernelProblem.class, problem -> assertThat(problem.code).isEqualTo("stale_turn_lease"));
        assertThat(requests).hasValue(1);
        assertThat(board.finishTurn(project, first, "unchanged-lease", next.leaseId(), "ready").status()).isEqualTo("ready");
    }

    @Test
    void reopenedJournalFencesTheLostWorkerAndPreservesTheNewLease() throws Exception {
        var old = new TurnJournal(store);
        var abandoned = old.begin(project, first, input("lost"));
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
             var sql = connection.createStatement()) {
            sql.executeUpdate("UPDATE session_turns SET worker = 'stopped' WHERE state = 'running'");
            sql.executeUpdate("UPDATE board_sessions SET worker = 'stopped' WHERE status = 'running'");
        }
        var reopenedStore = new KernelStore(database);
        var reopened = new TurnJournal(reopenedStore);
        assertThat(reopened.begin(project, first, input("lost")).prior().state()).isEqualTo("outcome_unknown");
        var reopenedBoard = new KernelBoard(reopenedStore);
        assertThat(reopenedBoard.work(project, first).status()).isEqualTo("outcome_unknown");
        reopenedBoard.resume(project, first, "reconcile", true);
        var current = reopened.begin(project, first, input("current"));
        var result = new SessionTurns.Outcome("completed", "Result", List.of());
        assertThatThrownBy(() -> old.finish(project, first, "lost", abandoned.leaseId(), result, List.of(), false, null, 0))
            .isInstanceOf(KernelProblem.class);
        assertThat(reopenedBoard.work(project, first).status()).isEqualTo("running");
        reopened.finish(project, first, "current", current.leaseId(), result,
            List.of(TurnLoop.Message.assistant("Result", List.of(), null)), false, null, 0);
        assertThat(reopenedBoard.work(project, first).status()).isEqualTo("ready");
        assertThat(store.messages(project, first).stream().filter(message -> "assistant".equals(message.role())))
            .singleElement().extracting(KernelModels.Message::text).isEqualTo("Result");
    }

    @Test
    void lostLeasePreventsGatewayContinuationAndToolDispatch() throws Exception {
        var requests = new AtomicInteger();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var turns = new SessionTurns(store, request -> {
            if (requests.incrementAndGet() > 1) {
                return reply(request);
            }
            waitInGateway(request, entered, release);
            return new TurnLoop.Reply(request.requestId(), TurnLoop.Message.assistant("", List.of(
                new TurnLoop.Call("call-1", "read_goal", java.util.Map.of())), null), TurnLoop.Telemetry.unknown());
        });
        try (var workers = Executors.newSingleThreadExecutor()) {
            var active = workers.submit(() -> turns.execute(project, first, input("interrupted")));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                     var sql = connection.createStatement()) {
                    sql.executeUpdate("UPDATE session_turns SET worker = 'stopped' WHERE state = 'running'");
                    sql.executeUpdate("UPDATE board_sessions SET worker = 'stopped' WHERE status = 'running'");
                }
                var replacement = new TurnJournal(new KernelStore(database));
                assertThat(replacement.begin(project, first, input("interrupted")).prior().state())
                    .isEqualTo("outcome_unknown");
            } finally {
                release.countDown();
            }
            assertThatThrownBy(() -> active.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(KernelProblem.class);
        }
        assertThat(requests).hasValue(1);
        assertThat(store.messages(project, first)).extracting(KernelModels.Message::role).containsExactly("user");
    }

    private String addSession() {
        return store.startRun(project, new KernelModels.StartRun("next-run", "Additional request", List.of(), null))
            .entrySessionId();
    }

    private static SessionTurns.Input input(String id) {
        return new SessionTurns.Input(id, "Work");
    }

    private static TurnLoop.Reply waitInGateway(TurnLoop.Request request, CountDownLatch entered, CountDownLatch release) {
        entered.countDown();
        try {
            if (!release.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Gateway was never released");
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new AssertionError(stopped);
        }
        return reply(request);
    }

    private static TurnLoop.Reply reply(TurnLoop.Request request) {
        return new TurnLoop.Reply(request.requestId(), TurnLoop.Message.assistant("Result", List.of(), null),
            TurnLoop.Telemetry.unknown());
    }
}
