package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class OwnerChannelTest {
    private static final Instant NOW = Instant.parse("2026-12-05T20:00:00Z");
    @TempDir
    Path directories;
    private Path db;
    private KernelStore store;
    private KernelBoard board;
    private KernelRouting routing;
    private OwnerChannel channel;
    private MemoryStore memory;
    private CommandGate commands;
    private int executions;
    private AcceptanceStore acceptance;

    @BeforeEach
    void configure() {
        db = directories.resolve("owner.sqlite");
        store = new KernelStore(db);
        board = new KernelBoard(store);
        routing = new KernelRouting(store, board);
        var index = new MemoryEmbedder() {
            public String model() { return "test-index"; }
            public float[] embed(String text, boolean query) { return new float[]{1, 0}; }
        };
        memory = new MemoryStore(store, index);
        commands = new CommandGate(store, (scope, operation, guard) -> { guard.run(); executions++; return "exit 0"; },
            (context, policy, operation) -> new CommandGate.Verdict("owner", "Review required"));
        acceptance = new AcceptanceStore(store);
        channel = new OwnerChannel(store, routing, memory, acceptance, commands, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void bindsOnlyOneOwnerAndSharesHistoryWithoutLeakingAnUnboundMessage() {
        var binding = channel.newBinding();
        channel.receive(message(1, 200, 201, "/bind wrong"));
        assertThat(channel.owner()).isNull();
        assertThat(channel.reserveDelivery()).isNull();
        channel.receive(message(2, 100, 101, "/bind " + binding.code()));
        assertThat(channel.owner().chatId()).isEqualTo(100);
        assertThat(channel.owner().userId()).isEqualTo(101);
        assertThatThrownBy(channel::newBinding).hasMessage("Telegram owner is already bound");
        var bound = channel.reserveDelivery();
        channel.sent(bound.id(), 40);

        channel.receive(message(3, 100, 201, "forged"));
        channel.receive(message(4, 200, 201, "/bind " + binding.code()));
        var real = message(5, 100, 101, "Когда следующая пара?");
        channel.receive(real);
        channel.receive(real);
        var personal = store.openPersonal();
        assertThat(store.messages(personal.id(), personal.personalSessionId())).extracting(KernelModels.Message::text)
            .containsExactly("Когда следующая пара?");
        assertThat(channel.offset()).isEqualTo(6);
    }

    @Test
    void deletionCancelsPendingTelegramRepliesRemovesSentTextAndKeepsReceipts() {
        bind();
        var personal = store.openPersonal();
        String id = personal.id(), session = personal.personalSessionId();
        var other = store.openPersonalSession(id, new KernelModels.OpenPersonalSession("sibling"));
        var sent = message(11,100,101,"private question");
        channel.receive(sent, (project, command, input) -> "private answer");
        var reserved = channel.reserveDelivery();
        var deletion = new PersonalConversations.Delete("del", List.of());
        assertThatThrownBy(() -> memory.deleteConversation(id, session, deletion)).hasMessageContaining("Telegram");
        channel.sent(reserved.id(), 99);
        var pending = message(12,100,101,"pending question");
        channel.receive(pending, (project, command, input) -> "pending answer");
        channel.receive(message(13,100,101,"/help"));
        // Test a concurrent deletion after computation started, before the final queue write.
        channel.receive(message(14,100,101,"racing question"), (project, command, input) -> {
            memory.deleteConversation(id, session, deletion);
            return "late private answer";
        });
        var remaining = channel.reserveDelivery();
        assertThat(remaining.text()).contains("/projects");
        channel.sent(remaining.id(), 100);
        assertThat(channel.reserveDelivery()).isNull();
        assertThat(outboxText()).noneMatch(text -> text.contains("answer"));
        assertThat(channel.offset()).isEqualTo(15);
        channel.receive(sent);
        channel.receive(pending);
        channel.receive(message(14,100,101,"racing question"));
        assertThat(store.messages(id, other.id())).isEmpty();
        assertThat(channel.reserveDelivery()).isNull();
    }

    @Test
    void migratesLegacyTelegramRowsBySourceAndErasesOnlyTheDeletedChatScheduleCache() {
        bind();
        var personal = store.openPersonal();
        String id = personal.id(), session = personal.personalSessionId();
        var other = store.openPersonalSession(id, new KernelModels.OpenPersonalSession("other")).id();
        var commands = new java.util.HashMap<String,String>();
        store.database().write(c -> {
            KernelDatabase.execute(c, "DROP INDEX telegram_conversation_outbox");
            for (var column : List.of("source_project_id", "source_session_id", "delivery_worker")) {
                KernelDatabase.execute(c, "ALTER TABLE telegram_outbox DROP COLUMN " + column);
            }
            return null;
        });
        for (String chat : List.of(session, other)) {
            int update = chat.equals(session) ? 11 : 12;
            String key = "telegram:" + update;
            String question = "schedule query " + update;
            commands.put(chat, key);
            store.command(id, key, "schedule_reply", question, String.class, (c, project) -> {
                KernelStore.insertMessage(c, id, chat, "user", question);
                KernelStore.insertMessage(c, id, chat, "assistant", "same answer");
                return "same answer";
            });
        }
        store.appendMessage(id, session, new KernelModels.AppendMessage("telegram:13", "user", "old fallback"));
        store.appendMessage(id, other, new KernelModels.AppendMessage("telegram:14", "user", "old sibling"));
        var journal = new TurnJournal(store);
        var turn = journal.begin(id, session, new SessionTurns.Input("telegram:15","model question"));
        journal.finish(id, session, "telegram:15", turn.leaseId(), new SessionTurns.Outcome("completed","model answer",List.of()),
            List.of(), false,null,1);
        store.database().write(c -> {
            for (int update = 11; update <= 15; update++) {
                KernelDatabase.execute(c, """
                    INSERT INTO telegram_outbox(source_key,chat_id,text,state) VALUES(?,100,?,?)
                    """, "tg:" + update, "reply-" + update, update == 11 ? "sent" : "pending");
                KernelDatabase.execute(c, "INSERT INTO telegram_receipts(update_id,received_at) VALUES(?,?)", update,NOW.toEpochMilli());
            }
            KernelDatabase.execute(c, """
                INSERT INTO telegram_outbox(source_key,chat_id,text,reminder_id,state)
                VALUES('reminder:open',100,'reminder','open','pending')
                """);
            KernelDatabase.execute(c, """
                INSERT INTO telegram_outbox(source_key,chat_id,text,task_id,state)
                VALUES('task:open',100,'task','open','sent')
                """);
            return null;
        });
        memory.deleteConversation(id, session, new PersonalConversations.Delete("delete",List.of()));
        assertThat(outboxText()).contains("reply-12","reply-14","reminder","task").doesNotContain("reply-11","reply-13","reply-15");
        assertThatThrownBy(() -> store.command(id, commands.get(session),"schedule_reply","schedule query 11",String.class,
            (c,p) -> "recreated")).isInstanceOf(KernelProblem.class);
        assertThat(store.command(id, commands.get(other),"schedule_reply","schedule query 12",String.class,
            (c,p) -> "recreated")).isEqualTo("same answer");
        assertThat(channel.offset()).isEqualTo(16);
    }

    private List<String> outboxText() {
        return store.database().read(c -> KernelDatabase.list(c, "SELECT text FROM telegram_outbox", r -> r.getString(1)));
    }

    @Test
    void replacementRetiresQueuedRepliesAndLaterCompletionsButKeepsTheTaskAndConversation() throws Exception {
        channel.configureBot(123456, "PreviousBot", new byte[]{1}, false);
        bind();
        String project = repository("replacement");
        channel.receive(message(11, 100, 101, "/project " + project + " First task"));
        var task = board.snapshot(project).tasks().getFirst();
        var confirmation = channel.reserveDelivery();
        channel.sent(confirmation.id(), 90);
        var assigned = board.claim(project, task.id(), "take", "entry");
        channel.receive(message(12, 100, 101, "Question"), (p, cmd, input) -> "Old private response");

        channel.replaceBot(123456, 789012, "NewBot", new byte[]{2});
        assertThat(channel.reserveDelivery()).isNull();
        channel.receive(message(10, 100, 101, "/bind " + channel.newBinding().code()));
        channel.sent(channel.reserveDelivery().id(), 42);
        channel.receive(new OwnerChannel.Incoming(11, 100, 101, 90L, "New conversation", true));
        assertThat(channel.reserveDelivery().text()).contains("личной сессии");
        assertThat(store.messages(project, assigned.sessionId())).extracting(KernelModels.Message::text)
            .doesNotContain("New conversation");
        board.complete(project, task.id(), "finish", assigned.sessionId(), "Result from the previous bot");
        channel.publishCompletedTransfers();
        assertThat(channel.reserveDelivery()).isNull();
        assertThat(board.snapshot(project).tasks().getFirst().status()).isEqualTo("completed");
    }

    @Test
    void freshUnboundBotCannotConsumeAnOutstandingCodeFromThePreviousBot() {
        channel.configureBot(123456, "PreviousBot", new byte[]{1}, false);
        var old = channel.newBinding().code();
        channel.replaceBot(123456, 789012, "NewBot", new byte[]{2});
        channel.receive(message(10, 100, 101, "/bind " + old));
        assertThat(channel.owner()).isNull();
        assertThat(channel.reserveDelivery()).isNull();
    }

    @Test
    void knownReplyIsRoutedByTelegramMessageIdAndTransferDeliversSameTaskResult() throws Exception {
        String first = repository("first");
        String second = repository("second");
        bind();
        var request = message(11, 100, 101, "/project " + first + " Fix the form");
        channel.receive(request);
        channel.receive(request);
        var task = board.snapshot(first).tasks().getFirst();
        assertThat(board.snapshot(first).tasks()).hasSize(1);
        assertThat(board.snapshot(second).tasks()).isEmpty();
        var announcement = channel.reserveDelivery();
        assertThat(announcement.text()).contains(task.id());
        channel.sent(announcement.id(), 60);

        var assigned = board.claim(first, task.id(), "take", "entry");
        channel.receive(new OwnerChannel.Incoming(12, 100, 101, 60L, "Remember the double click", true));
        assertThat(store.messages(first, assigned.sessionId())).extracting(KernelModels.Message::text)
            .containsExactly("Remember the double click");
        var acknowledged = channel.reserveDelivery();
        channel.sent(acknowledged.id(), 61);
        board.complete(first, task.id(), "finish", assigned.sessionId(), "One submission");
        channel.publishCompletedTransfers();
        channel.publishCompletedTransfers();
        var result = channel.reserveDelivery();
        assertThat(result.text()).contains(task.id(), "One submission");
        channel.sent(result.id(), 62);
        assertThat(channel.reserveDelivery()).isNull();
    }

    @Test
    void detachedProjectRejectsTaskCommandsAndHoldsQueuedTaskNotificationsUntilReopened() throws Exception {
        String project = repository("detach");
        bind();
        channel.receive(message(11, 100, 101, "/project " + project + " First task"));
        var task = board.snapshot(project).tasks().getFirst();
        channel.sent(channel.reserveDelivery().id(), 60);
        var assigned = board.claim(project, task.id(), "claim", "entry");
        board.complete(project, task.id(), "finish", assigned.sessionId(), "Saved result");
        channel.publishCompletedTransfers();
        store.removeProject(project);
        assertThat(channel.reserveDelivery()).isNull();
        channel.receive(message(12, 100, 101, "/project " + project + " Late task"));
        assertThat(channel.reserveDelivery().text()).doesNotContain("добавлено на доску");
        channel.receive(message(13, 100, 101, "/status " + task.id()));
        assertThat(channel.reserveDelivery().text()).doesNotContain("Saved result");
        channel.receive(new OwnerChannel.Incoming(14, 100, 101, 60L, "late reply", true));
        assertThat(channel.reserveDelivery().text()).doesNotContain("Saved result", "доставлено");
        assertThat(store.openProject(directories.resolve("detach").toString()).id()).isEqualTo(project);
        assertThat(board.snapshot(project).tasks()).hasSize(1);
        assertThat(channel.reserveDelivery().text()).contains("Saved result");
    }

    @Test
    void reminderSurvivesReopeningAndCancelledReminderIsNeverDelivered() {
        bind();
        var first = channel.remind(new OwnerChannel.NewReminder("one", "First reminder",
            "2026-12-05T23:01:00", "Europe/Moscow"));
        var cancelled = channel.remind(new OwnerChannel.NewReminder("two", "Cancelled reminder",
            "2026-12-05T23:01:00", "Europe/Moscow"));
        channel.cancelReminder(cancelled.id(), "cancel");
        assertThat(first.scheduledAt()).isEqualTo(Instant.parse("2026-12-05T20:01:00Z"));
        assertThat(channel.reserveDelivery()).isNull();

        var reopenedStore = new KernelStore(db);
        var reopened = new OwnerChannel(reopenedStore, new KernelRouting(reopenedStore, new KernelBoard(reopenedStore)),
            memory, acceptance, commands, Clock.fixed(NOW.plusSeconds(120), ZoneOffset.UTC));
        reopened.publishReminders();
        reopened.publishReminders();
        var outgoing = reopened.reserveDelivery();
        assertThat(outgoing.text()).isEqualTo("First reminder");
        reopened.sent(outgoing.id(), 70);
        assertThat(reopened.reserveDelivery()).isNull();
        assertThat(reopened.reminders()).extracting(OwnerChannel.Reminder::status)
            .containsExactly("delivered", "cancelled");
    }

    @Test
    void boundOwnerStopsOneTransferredRunAndItStaysStoppedAfterRestart() throws Exception {
        var first = repository("first-stop");
        var second = repository("other-stop");
        bind();
        channel.receive(message(11,100,101,"/project " + first + " First task"));
        var task = board.snapshot(first).tasks().getFirst();
        channel.sent(channel.reserveDelivery().id(),50);
        channel.receive(message(12,100,101,"/stop " + second + " " + task.id()));
        assertThat(channel.reserveDelivery().text()).doesNotContain("Запуск остановлен");
        channel.receive(message(13,100,101,"/stop " + first + " " + task.id()));
        assertThat(channel.reserveDelivery().text()).contains("Запуск остановлен",task.runId());
        var reopened = new KernelStore(db);
        var freshBoard = new KernelBoard(reopened);
        assertThat(freshBoard.snapshot(first).tasks().getFirst().status()).isEqualTo("stopped");
        assertThat(freshBoard.dispatch(first,"entry").taskId()).isNull();
        assertThatThrownBy(() -> freshBoard.claim(first,task.id(),"late-claim","entry"))
            .hasMessageContaining("stopped");
    }

    @Test
    void telegramFindingUsesTheTransferredProjectAndReturnsTheSameSourceAsElectron() throws Exception {
        String project = repository("memory"), other = repository("unrelated");
        bind();
        channel.receive(message(11, 100, 101, "/project " + project + " Review finding"));
        var task = board.snapshot(project).tasks().getFirst();
        channel.sent(channel.reserveDelivery().id(), 51);
        String session = store.getRun(project, task.runId()).entrySessionId();
        var message = store.appendMessage(project, session, new KernelModels.AppendMessage("origin", "user", "One submission"));
        var proposal = memory.propose(project, session, new MemoryStore.Propose("prop", message.id(), "finding", "One submission", task.id()));
        var found = memory.confirm(project, session, proposal.id(), true);
        String suffix = " " + task.id() + " " + found.id();
        channel.receive(message(12, 100, 101, "/finding " + other + suffix));
        var rejected = channel.reserveDelivery();
        assertThat(rejected.text()).doesNotContain(found.text(), found.sourceUrl());
        channel.sent(rejected.id(), 52);
        channel.receive(message(13, 100, 101, "/finding " + project + suffix));
        var result = channel.reserveDelivery();
        assertThat(result.text()).contains(found.text(), found.sourceUrl());
        channel.sent(result.id(), 53);
        channel.receive(message(13, 100, 101, "/finding " + project + suffix));
        assertThat(channel.reserveDelivery()).isNull();
        channel.receive(message(14, 100, 101, "/review " + project + " " + task.id()));
        var review = channel.reserveDelivery();
        assertThat(review.text()).contains("нет раунда");
        channel.sent(review.id(), 54);
        channel.receive(message(15, 100, 101, "/apply " + project + " " + task.id() + " 1 1 missing-round"));
        var refused = channel.reserveDelivery();
        assertThat(refused.text()).doesNotContain("Применение патча");
        assertThat(acceptance.snapshot(project, task.runId()).application()).isNull();
    }

    @Test
    void commandApprovalRequiresReplyToTheExactDisplayedActionInTheTransferredProject() throws Exception {
        String project = repository("command"), other = repository("wrong-command");
        var agent = new JsonMapper().createObjectNode().put("id", "entry").put("name", "Lead");
        agent.putArray("permissions").add("run_command");
        store.saveGraph(project, new KernelModels.SaveGraph("grant", 1L, "entry", List.of(agent), List.of()));
        bind();
        channel.receive(message(11, 100, 101, "/project " + project + " Review command"));
        var task = board.snapshot(project).tasks().getFirst();
        channel.sent(channel.reserveDelivery().id(), 51);
        var run = store.getRun(project, task.runId());
        var scope = new dev.graphharness.turn.TurnLoop.Scope(project, run.id(), "entry", run.entrySessionId(), task.id());
        var context = new AgentCapability.Context(scope, store.snapshot(project).project(), run, agent, null);
        var ticket = commands.submit(context, "call", new CommandGate.Operation("BASH", ".", "pwd"));
        String args = " " + task.id() + " " + ticket.id();
        channel.receive(message(12, 100, 101, "/command " + other + args));
        var wrong = channel.reserveDelivery();
        assertThat(wrong.text()).doesNotContain("pwd");
        channel.sent(wrong.id(), 52);
        channel.receive(message(13, 100, 101, "/command " + project + args));
        var preview = channel.reserveDelivery();
        assertThat(preview.text()).contains("pwd", ticket.id());
        channel.sent(preview.id(), 53);
        channel.receive(message(14, 100, 101, "/approve " + project + args));
        var noReply = channel.reserveDelivery();
        assertThat(noReply.text()).contains("Сначала откройте");
        channel.sent(noReply.id(), 54);
        assertThat(executions).isZero();
        var approval = new OwnerChannel.Incoming(15, 100, 101, 53L, "/approve " + project + args, true);
        channel.receive(approval);
        channel.receive(approval);
        assertThat(executions).isOne();
        assertThat(commands.forOwner(project, ticket.id()).state()).isEqualTo("done");
    }

    @Test
    void telegramOnlyAppliesTheReviewedVersionInItsOwnProject() throws Exception {
        String project = repository("patch"), other = repository("other-patch");
        var json = new JsonMapper();
        var first = json.createObjectNode().put("id", "entry").put("name", "Writer");
        var second = json.createObjectNode().put("id", "reader").put("name", "Reviewer");
        first.putArray("permissions").add("vote");
        second.putArray("permissions").add("vote");
        store.saveGraph(project, new KernelModels.SaveGraph("reviewers", 1L, "entry", List.of(first, second), List.of()));
        bind();
        channel.receive(message(11, 100, 101, "/project " + project + " Review patch"));
        var task = board.snapshot(project).tasks().getFirst();
        channel.sent(channel.reserveDelivery().id(), 51);
        var run = store.getRun(project, task.runId());
        var directory = directories.resolve("patch");
        String branch = Files.readString(directory.resolve(".git/HEAD")).strip().substring("ref: ".length());
        acceptance.setCriteria(project, run.id(), new AcceptanceModels.SetCriteria("criteria", 0L,
            List.of(new AcceptanceModels.Criterion("read", "Readable", "Test"))));
        String diff = "diff --git a/note.txt b/note.txt\nnew file mode 100644\n--- /dev/null\n+++ b/note.txt\n@@ -0,0 +1 @@\n+Reviewed\n";
        acceptance.publishPatch(project, run.id(), new AcceptanceModels.PublishPatch("publish", 0L,
            run.gitBase(), branch, diff, null, List.of("entry")));
        var pair = new AcceptanceModels.Pair(1,1);
        acceptance.recordReport(project, run.id(), new AcceptanceModels.RecordReport("passed", pair, "read", "read-test", "passed", "Verified", "log"));
        var round = acceptance.openRound(project, run.id(), new AcceptanceModels.OpenRound("round", pair, List.of("entry", "reader"), null));
        for (var reviewer : round.reviewers()) {
            acceptance.vote(project, run.id(), round.id(), new AcceptanceModels.CastVote("vote-" + reviewer.agentId(), reviewer.sessionId(), "approve", "Verified"));
        }
        String versions = " " + task.id() + " 1 1 " + round.id();
        channel.receive(message(12, 100, 101, "/review " + project + " " + task.id()));
        var preview = channel.reserveDelivery();
        assertThat(preview.text()).contains("/apply " + project + versions);
        channel.sent(preview.id(), 52);
        channel.receive(message(13, 100, 101, "/apply " + other + versions));
        var wrong = channel.reserveDelivery();
        assertThat(wrong.text()).doesNotContain("applied");
        channel.sent(wrong.id(), 53);
        assertThat(directory.resolve("note.txt")).doesNotExist();
        var approve = message(14, 100, 101, "/apply " + project + versions);
        channel.receive(approve);
        channel.receive(approve);
        assertThat(channel.reserveDelivery().text()).contains("applied");
        assertThat(Files.readString(directory.resolve("note.txt"))).isEqualTo("Reviewed\n");
    }

    private void bind() {
        channel.receive(message(10, 100, 101, "/bind " + channel.newBinding().code()));
        var bound = channel.reserveDelivery();
        channel.sent(bound.id(), 42);
    }

    private static OwnerChannel.Incoming message(long id, long chat, long user, String text) {
        return new OwnerChannel.Incoming(id, chat, user, null, text, true);
    }

    private String repository(String directory) throws Exception {
        Path path = Files.createDirectory(directories.resolve(directory));
        KernelStoreTest.initGit(path);
        String project = store.openProject(path.toString()).id();
        store.saveGraph(project, new KernelModels.SaveGraph("graph", 0L, "entry", List.of(
            new JsonMapper().createObjectNode().put("id", "entry").put("name", "Lead")), List.of()));
        return project;
    }
}
