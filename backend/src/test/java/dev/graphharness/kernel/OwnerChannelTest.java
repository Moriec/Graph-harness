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

    @BeforeEach
    void configure() {
        db = directories.resolve("owner.sqlite");
        store = new KernelStore(db);
        board = new KernelBoard(store);
        routing = new KernelRouting(store, board);
        channel = new OwnerChannel(store, routing, Clock.fixed(NOW, ZoneOffset.UTC));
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
            Clock.fixed(NOW.plusSeconds(120), ZoneOffset.UTC));
        reopened.publishReminders();
        reopened.publishReminders();
        var outgoing = reopened.reserveDelivery();
        assertThat(outgoing.text()).isEqualTo("First reminder");
        reopened.sent(outgoing.id(), 70);
        assertThat(reopened.reserveDelivery()).isNull();
        assertThat(reopened.reminders()).extracting(OwnerChannel.Reminder::status)
            .containsExactly("delivered", "cancelled");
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
