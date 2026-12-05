package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class KernelStoreTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String AGENT = "entry";

    @TempDir
    Path temp;
    private Path database;
    private Path repository;
    private KernelStore store;
    private String gitBase;

    @BeforeEach
    void openStore() throws Exception {
        database = temp.resolve("kernel.sqlite");
        repository = Files.createDirectory(temp.resolve("repository"));
        gitBase = initGit(repository);
        store = new KernelStore(database);
    }

    @Test
    void restoresGraphRunAndEventsAcrossConnections() throws Exception {
        Path other = Files.createDirectory(temp.resolve("other"));
        initGit(other);
        var project = store.openProject(repository.toString());
        var another = store.openProject(other.toString());
        assertThat(another.id()).isNotEqualTo(project.id());

        Path alias = Files.createDirectory(repository.resolve("nested"));
        assertThat(store.openProject(alias.resolve("..").toString())).isEqualTo(project);
        var graph = store.saveGraph(project.id(), graph("graph", 0));
        var run = store.startRun(project.id(), start("run", "Fix the form"));

        var reopened = new KernelStore(database);
        var snapshot = reopened.snapshot(project.id());
        assertThat(snapshot.project()).isEqualTo(project);
        assertThat(snapshot.graph()).isEqualTo(graph);
        assertThat(snapshot.graph().revision()).isEqualTo(1);
        assertThat(reopened.getRun(project.id(), run.id())).isEqualTo(run);
        assertThat(run).extracting(KernelModels.Run::goal, KernelModels.Run::gitBase,
            KernelModels.Run::graphRevision, KernelModels.Run::responsibleAgentId)
            .containsExactly("Fix the form", gitBase, 1L, AGENT);
        assertThat(snapshot.sessions()).singleElement().satisfies(session -> {
            assertThat(session.id()).isEqualTo(run.entrySessionId());
            assertThat(session.runId()).isEqualTo(run.id());
            assertThat(session.agentId()).isEqualTo(AGENT);
        });
        assertThat(reopened.events(project.id(), null).events())
            .extracting(KernelModels.Event::type).containsExactly("project.opened", "graph.saved", "run.started");
        assertThatThrownBy(() -> reopened.getRun(another.id(), run.id()))
            .isInstanceOf(KernelProblem.class).hasMessage("Run not found");
    }

    @Test
    void repeatedCommandReturnsOriginalRunAcrossConcurrentConnections() throws Exception {
        var project = store.openProject(repository.toString());
        store.saveGraph(project.id(), graph("graph", 0));
        var otherStore = new KernelStore(database);
        var together = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> {
                together.await();
                return store.startRun(project.id(), start("same", "Fix the form"));
            });
            var second = executor.submit(() -> {
                together.await();
                return otherStore.startRun(project.id(), start("same", "Fix the form"));
            });
            together.countDown();
            assertThat(first.get()).isEqualTo(second.get());
        }
        var snapshot = store.snapshot(project.id());
        assertThat(snapshot.runs()).hasSize(1);
        assertThat(snapshot.sessions()).hasSize(1);
        assertThat(store.events(project.id(), null).events())
            .filteredOn(event -> event.type().equals("run.started")).hasSize(1);
        assertThatThrownBy(() -> store.startRun(project.id(), start("same", "Changed goal")))
            .isInstanceOf(KernelProblem.class).hasMessage("Command ID already used with different content");
    }

    @Test
    void eventFailureRollsBackRunSessionAndCommand() throws Exception {
        var project = store.openProject(repository.toString());
        store.saveGraph(project.id(), graph("graph", 0));
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
             var sql = connection.createStatement()) {
            sql.execute("""
                CREATE TRIGGER reject_run_event BEFORE INSERT ON events
                WHEN NEW.type = 'run.started'
                BEGIN SELECT RAISE(ABORT, 'forced write failure'); END
                """);
            assertThatThrownBy(() -> store.startRun(project.id(), start("run", "Fix the form")))
                .isInstanceOf(KernelProblem.class);
            var snapshot = new KernelStore(database).snapshot(project.id());
            assertThat(snapshot.runs()).isEmpty();
            assertThat(snapshot.sessions()).isEmpty();
            assertThat(store.events(project.id(), null).events()).hasSize(2);
            sql.execute("DROP TRIGGER reject_run_event");
        }
        assertThat(store.startRun(project.id(), start("run", "Fix the form")).id()).isNotBlank();
        assertThat(store.snapshot(project.id()).runs()).hasSize(1);
    }

    @Test
    void graphCommandsCheckRevisionAndReuseOriginalResponse() {
        var project = store.openProject(repository.toString());
        var first = store.saveGraph(project.id(), graph("first", 0));
        store.saveGraph(project.id(), graph("second", 1));
        assertThat(store.saveGraph(project.id(), graph("first", 0))).isEqualTo(first);
        assertThatThrownBy(() -> store.saveGraph(project.id(), graph("stale", 1)))
            .isInstanceOf(KernelProblem.class).hasMessage("Graph revision has changed");
    }

    @Test
    void personalSessionIsSharedAndIndependentRunHistoriesStaySeparate() throws Exception {
        var otherStore = new KernelStore(database);
        var together = new CountDownLatch(1);
        KernelModels.Project personal;
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> { together.await(); return store.openPersonal(); });
            var second = executor.submit(() -> { together.await(); return otherStore.openPersonal(); });
            together.countDown();
            personal = first.get();
            assertThat(personal).isEqualTo(second.get());
        }
        assertThat(personal.directory()).isNull();
        assertThat(store.snapshot(personal.id()).graph().agents()).hasSize(1);
        assertThat(store.events(personal.id(), null).events()).hasSize(1);
        var project = store.openProject(repository.toString());
        store.saveGraph(project.id(), graph("graph", 0));
        var first = store.startRun(project.id(), start("first", "Same goal"));
        var second = store.startRun(project.id(), start("second", "Same goal"));
        store.appendMessage(personal.id(), personal.personalSessionId(), message("chat", "Telegram"));
        store.appendMessage(project.id(), first.entrySessionId(), message("work", "First run"));
        store.appendMessage(project.id(), second.entrySessionId(), message("work-two", "Second run"));
        var reopened = new KernelStore(database);
        reopened.appendMessage(personal.id(), personal.personalSessionId(), message("continue", "Electron"));
        assertThat(reopened.messages(personal.id(), personal.personalSessionId()))
            .extracting(KernelModels.Message::text).containsExactly("Telegram", "Electron");
        assertThat(reopened.messages(project.id(), first.entrySessionId()))
            .extracting(KernelModels.Message::text).containsExactly("First run");
        assertThat(reopened.messages(project.id(), second.entrySessionId()))
            .extracting(KernelModels.Message::text).containsExactly("Second run");
        assertThatThrownBy(() -> reopened.messages(project.id(), personal.personalSessionId()))
            .isInstanceOf(KernelProblem.class).hasMessage("Session not found");
    }

    @Test
    void replayIsScopedToTheCursorProjectAndStartsAfterSnapshot() throws Exception {
        var project = store.openProject(repository.toString());
        var personal = store.openPersonal();
        String cursor = store.snapshot(project.id()).cursor();
        store.saveGraph(project.id(), graph("graph", 0));
        store.startRun(project.id(), start("run", "Fix the form"));
        var events = store.events(project.id(), cursor);
        assertThat(events.events()).extracting(KernelModels.Event::type)
            .containsExactly("graph.saved", "run.started");
        assertThat(store.events(project.id(), events.nextCursor()).events()).isEmpty();
        assertThatThrownBy(() -> store.events(personal.id(), cursor))
            .isInstanceOf(KernelProblem.class).hasMessage("Event cursor unavailable");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
             var sql = connection.createStatement()) {
            sql.execute("DELETE FROM events WHERE type = 'graph.saved'");
        }
        assertThatThrownBy(() -> store.events(project.id(), events.events().getFirst().cursor()))
            .isInstanceOf(KernelProblem.class).hasMessage("Event cursor unavailable");
        assertThat(store.events(project.id(), store.snapshot(project.id()).cursor()).events()).isEmpty();
    }

    private KernelModels.StartRun start(String commandId, String goal) {
        return new KernelModels.StartRun(commandId, goal, List.of("Submit form once"), gitBase);
    }

    private static KernelModels.SaveGraph graph(String commandId, long revision) {
        return new KernelModels.SaveGraph(commandId, revision, AGENT,
            List.of(JSON.createObjectNode().put("id", AGENT).put("name", "Dispatcher")), List.of());
    }

    private static KernelModels.AppendMessage message(String commandId, String text) {
        return new KernelModels.AppendMessage(commandId, "user", text);
    }

    static String initGit(Path repository) throws Exception {
        git(repository, "init", "-q");
        git(repository, "-c", "user.name=Kernel Test", "-c", "user.email=kernel@example.test",
            "-c", "commit.gpgsign=false", "commit", "--allow-empty", "-qm", "Initial state");
        return git(repository, "rev-parse", "HEAD");
    }

    private static String git(Path repository, String... args) throws Exception {
        var command = new java.util.ArrayList<>(List.of("git", "-C", repository.toString()));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as(output).isZero();
        return output.strip();
    }
}
