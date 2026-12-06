package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class MemoryStoreTest {
    @TempDir Path temp;
    private static final MemoryEmbedder TEST_INDEX = new MemoryEmbedder() {
        public String model() { return "test-basis"; }
        public float[] embed(String text, boolean query) {
            return text.contains("delivery") || text.contains("courier")
                ? new float[]{1, 0} : new float[]{0, 1};
        }
    };

    @Test
    void requiresConfirmationAndReturnsSourceAfterRestart() {
        var path = temp.resolve("kernel.sqlite");
        var kernel = new KernelStore(path);
        var project = kernel.openPersonal();
        var session = project.personalSessionId();
        var message = kernel.appendMessage(project.id(), session,
            new KernelModels.AppendMessage("origin", "user", "Courier confirmed pickup at eleven"));
        var memory = new MemoryStore(kernel, TEST_INDEX);
        var proposed = memory.propose(project.id(), session, new MemoryStore.Propose(
            "proposal", message.id(), "finding", "courier pickup", null));

        assertThat(memory.search(project.id(), session, null, null, "delivery", 5)).isEmpty();
        assertThat(memory.pending(project.id(), session)).containsExactly(proposed);
        var sibling = kernel.openPersonalSession(project.id(), new KernelModels.OpenPersonalSession("another-chat"));
        assertThat(memory.pending(project.id(), sibling.id())).isEmpty();
        assertThatThrownBy(() -> memory.confirm(project.id(), sibling.id(), proposed.id(), true))
            .isInstanceOf(KernelProblem.class);
        assertThat(memory.review(project.id(), session, proposed.id())).isEqualTo(proposed);
        assertThatThrownBy(() -> memory.confirm(project.id(), session, proposed.id(), false))
            .isInstanceOf(KernelProblem.class);
        var accepted = memory.confirm(project.id(), session, proposed.id(), true);
        assertThat(memory.confirm(project.id(), session, proposed.id(), true)).isEqualTo(accepted);
        assertThat(memory.pending(project.id(), session)).isEmpty();

        var reopened = new MemoryStore(new KernelStore(path), TEST_INDEX);
        assertThat(reopened.search(project.id(), session, null, null, "delivery", 5)).singleElement().satisfies(hit -> {
            assertThat(hit.finding().id()).isEqualTo(accepted.id());
            assertThat(hit.score()).isEqualTo(1);
            assertThat(hit.finding().sourceUrl()).contains("/memory/", accepted.id());
        });
        assertThat(reopened.search(project.id(), sibling.id(), accepted.id(), null, null, 1))
            .singleElement().satisfies(hit -> {
                assertThat(hit.finding().id()).isEqualTo(accepted.id());
                assertThat(hit.finding().sourceSessionId()).isEqualTo(session);
            });
        assertThat(reopened.source(project.id(), session, accepted.id()).message()).isEqualTo(message);
    }

    @Test
    void forgetsExactlyOneConfirmedFindingWithoutReplayingItsSaveOrDeletingItsConversation() {
        var path = temp.resolve("forget.sqlite");
        var kernel = new KernelStore(path);
        var project = kernel.openPersonal();
        String id = project.id(), sourceSession = project.personalSessionId();
        var session = kernel.openPersonalSession(id, new KernelModels.OpenPersonalSession("other")).id();
        var source = kernel.appendMessage(id, sourceSession, new KernelModels.AppendMessage("origin", "user", "courier pickup"));
        var request = kernel.appendMessage(id, session, new KernelModels.AppendMessage("request", "user", "forget pickup"));
        var memory = new MemoryStore(kernel, TEST_INDEX);
        var save = new MemoryStore.Propose("save", source.id(), "finding", "courier pickup", null);
        var target = memory.propose(id, sourceSession, save).id();
        memory.confirm(id, sourceSession, target, true);
        var other = memory.propose(id, sourceSession,
            new MemoryStore.Propose("keep", source.id(), "finding", "courier pickup", null)).id();
        memory.confirm(id, sourceSession, other, true);

        var input = new MemoryStore.ProposeForget("draft", request.id(), target);
        var draft = memory.proposeForget(id, session, input);
        assertThat(memory.proposeForget(id, session, input)).isEqualTo(draft);
        assertThat(memory.pending(id, session)).singleElement().satisfies(p -> {
            assertThat(p.messageId()).isEqualTo(request.id());
            assertThat(p.targetFindingId()).isEqualTo(target);
            assertThat(p.text()).isEqualTo(save.text());
        });
        assertThatThrownBy(() -> memory.confirm(id, session, draft.id(), true)).isInstanceOf(KernelProblem.class);
        assertThatThrownBy(() -> memory.forget(id, sourceSession, draft.id(), true)).isInstanceOf(KernelProblem.class);
        assertThatThrownBy(() -> memory.forget(id, session, draft.id(), false)).isInstanceOf(KernelProblem.class);
        memory.skip(id, session, draft.id());
        memory.skip(id, session, draft.id());
        assertThatThrownBy(() -> memory.forget(id, session, draft.id(), true)).isInstanceOf(KernelProblem.class);
        assertThat(memory.saved(id, sourceSession)).hasSize(2);
        var accepted = memory.proposeForget(id, session, new MemoryStore.ProposeForget("accept", request.id(), target));
        var duplicate = memory.proposeForget(id, session, new MemoryStore.ProposeForget("also", request.id(), target));
        String cursor = kernel.snapshot(id).cursor();
        memory.forget(id, session, accepted.id(), true);
        var reopened = new MemoryStore(new KernelStore(path), TEST_INDEX);
        reopened.forget(id, session, accepted.id(), true);
        assertThat(kernel.events(id, cursor).events()).extracting(KernelModels.Event::type).containsExactly("memory.forgotten");
        assertThat(reopened.pending(id, session)).isEmpty();
        assertThat(reopened.pending(id, sourceSession)).isEmpty();
        assertThatThrownBy(() -> reopened.forget(id, session, duplicate.id(), true)).isInstanceOf(KernelProblem.class);
        assertThatThrownBy(() -> reopened.confirm(id, sourceSession, target, true)).isInstanceOf(KernelProblem.class);
        assertThatThrownBy(() -> reopened.propose(id, sourceSession, save)).isInstanceOf(KernelProblem.class);
        assertThatThrownBy(() -> reopened.source(id, session, target)).isInstanceOf(KernelProblem.class);
        assertThat(reopened.search(id, session, target, null, null, 2)).isEmpty();
        assertThat(reopened.search(id, session, null, null, "delivery", 5))
            .extracting(hit -> hit.finding().id()).containsExactly(other);
        assertThat(kernel.messages(id, sourceSession)).containsExactly(source);
        assertThat(kernel.messages(id, session)).containsExactly(request);
    }

    @Test
    void deletionForgetsOnlySelectedLocalMemoriesAndDetachesTheRest() {
        var path = temp.resolve("delete.sqlite");
        var kernel = new KernelStore(path);
        var project = kernel.openPersonal();
        String id = project.id();
        var session = project.personalSessionId();
        var sibling = kernel.openPersonalSession(id, new KernelModels.OpenPersonalSession("sibling")).id();
        var memory = new MemoryStore(kernel, TEST_INDEX);
        var source = kernel.appendMessage(id, session, new KernelModels.AppendMessage("message", "user", "private transcript"));
        var keep = memory.propose(id, session, new MemoryStore.Propose("keep", source.id(), "finding", "courier pickup", null));
        var forget = memory.propose(id, session, new MemoryStore.Propose("forget", source.id(), "finding", "obsolete", null));
        memory.confirm(id, session, keep.id(), true);
        memory.confirm(id, session, forget.id(), true);
        memory.propose(id, session, new MemoryStore.Propose("pending", source.id(), "finding", "unconfirmed", null));
        var siblingMessage = kernel.appendMessage(id, sibling, new KernelModels.AppendMessage("other-message", "user", "other"));
        var other = memory.propose(id, sibling, new MemoryStore.Propose("other", siblingMessage.id(), "finding", "sibling memory", null));
        memory.confirm(id, sibling, other.id(), true);
        assertThat(memory.saved(id, session)).extracting(MemoryStore.Finding::id).containsExactly(keep.id(), forget.id());
        assertThatThrownBy(() -> memory.deleteConversation(id, session,
            new PersonalConversations.Delete("cross-session", List.of(forget.id(), other.id())))).isInstanceOf(KernelProblem.class);
        assertThat(memory.saved(id, session)).hasSize(2);
        String cursor = kernel.snapshot(id).cursor();
        var delete = new PersonalConversations.Delete("delete", List.of(forget.id()));
        var deleted = memory.deleteConversation(id, session, delete);
        assertThat(deleted.personalSessionId()).isEqualTo(sibling);
        assertThat(memory.deleteConversation(id, session, delete)).isEqualTo(deleted);
        var reopened = new KernelStore(path);
        var persisted = new MemoryStore(reopened, TEST_INDEX);
        assertThat(reopened.openPersonal().personalSessionId()).isEqualTo(sibling);
        assertThat(reopened.snapshot(id).sessions()).extracting(KernelModels.Session::id).containsExactly(sibling);
        assertThat(reopened.events(id, cursor).events()).extracting(KernelModels.Event::type).contains("session.deleted");
        assertThat(reopened.events(id, null).toString()).doesNotContain("private transcript");
        assertThatThrownBy(() -> reopened.messages(id, session)).isInstanceOf(KernelProblem.class);
        assertThatThrownBy(() -> reopened.appendMessage(id, session, new KernelModels.AppendMessage("message", "user", "private transcript")))
            .isInstanceOf(KernelProblem.class);
        assertThat(persisted.search(id, sibling, null, null, "delivery", 10)).extracting(hit -> hit.finding().id())
            .containsExactly(keep.id(), other.id());
        assertThat(persisted.search(id, sibling, keep.id(), null, null, 1)).singleElement().satisfies(hit -> {
            assertThat(hit.finding().sourceUrl()).isNull();
            assertThat(hit.finding().sourceSessionId()).isNull();
        });
        assertThatThrownBy(() -> persisted.source(id, sibling, keep.id())).isInstanceOf(KernelProblem.class);
        assertThat(persisted.saved(id, sibling)).extracting(MemoryStore.Finding::id).containsExactly(other.id());
        assertThat(reopened.messages(id, sibling)).containsExactly(siblingMessage);
        assertThat(persisted.source(id, sibling, other.id()).message()).isEqualTo(siblingMessage);
        var draft = persisted.proposeForget(id, sibling, new MemoryStore.ProposeForget("forget-detached", siblingMessage.id(), keep.id()));
        assertThat(persisted.review(id, sibling, draft.id()).text()).isEqualTo(keep.text());
        persisted.forget(id, sibling, draft.id(), true);
        assertThat(persisted.search(id, sibling, null, null, "delivery", 10))
            .extracting(hit -> hit.finding().id()).containsExactly(other.id());
    }

    @Test
    void migratesExistingConfirmedFindingsWithoutChangingSequenceOrEmbedding() {
        var kernel = new KernelStore(temp.resolve("legacy.sqlite"));
        var project = kernel.openPersonal();
        String id = project.id(), session = project.personalSessionId();
        var message = kernel.appendMessage(id, session, new KernelModels.AppendMessage("old", "user", "courier pickup"));
        kernel.database().write(c -> {
            KernelDatabase.execute(c, """
                CREATE TABLE memory_findings(
                    seq INTEGER PRIMARY KEY AUTOINCREMENT, project_id TEXT NOT NULL REFERENCES projects(id),
                    id TEXT NOT NULL, scope_run_id TEXT, task_id TEXT, kind TEXT NOT NULL, body TEXT NOT NULL,
                    source_session_id TEXT NOT NULL, source_message_id TEXT NOT NULL, confirmed_at TEXT NOT NULL,
                    model TEXT NOT NULL, embedding BLOB NOT NULL, UNIQUE(project_id,id),
                    FOREIGN KEY(project_id,source_session_id) REFERENCES sessions(project_id,id))
                """);
            KernelDatabase.execute(c, """
                INSERT INTO memory_findings VALUES(91,?,'legacy',NULL,NULL,'finding','courier pickup',?,?,
                    '2026-01-01T00:00:00Z','test-basis',X'3F80000000000000')
                """, id, session, message.id());
            return null;
        });
        var memory = new MemoryStore(kernel, TEST_INDEX);
        assertThat(memory.saved(id, session)).singleElement().satisfies(f -> assertThat(f.seq()).isEqualTo(91));
        var replacement = memory.deleteConversation(id, session, new PersonalConversations.Delete("del", List.of()));
        var hits = memory.search(id, replacement.personalSessionId(), null, null, "delivery", 5);
        assertThat(hits).singleElement().satisfies(hit -> {
            assertThat(hit.finding().id()).isEqualTo("legacy");
            assertThat(hit.score()).isEqualTo(1);
            assertThat(hit.finding().sourceUrl()).isNull();
        });
    }

    @Test
    void skipsAreDurableAndCannotRaceConfirmation() {
        var path = temp.resolve("skip.sqlite");
        var kernel = new KernelStore(path);
        var project = kernel.openPersonal();
        String id = project.id(), session = project.personalSessionId();
        var source = kernel.appendMessage(id, session, new KernelModels.AppendMessage("message", "user", "hi"));
        var memory = new MemoryStore(kernel, TEST_INDEX);
        var pending = memory.propose(id, session, new MemoryStore.Propose("one", source.id(), "finding", "one", null));
        var other = kernel.openPersonalSession(id, new KernelModels.OpenPersonalSession("other")).id();
        assertThatThrownBy(() -> memory.skip(id, other, pending.id())).isInstanceOf(KernelProblem.class);

        // Skip from another connection after confirm has read the proposal but before the embedding is stored.
        var racing = new MemoryStore(new KernelStore(path), new MemoryEmbedder() {
            public String model() { return TEST_INDEX.model(); }
            public float[] embed(String text, boolean query) {
                memory.skip(id, session, pending.id());
                return TEST_INDEX.embed(text, query);
            }
        });
        assertThatThrownBy(() -> racing.confirm(id, session, pending.id(), true)).isInstanceOf(KernelProblem.class);
        memory.skip(id, session, pending.id());
        assertThat(new MemoryStore(new KernelStore(path), TEST_INDEX).pending(id, session)).isEmpty();
        assertThat(memory.search(id, session, pending.id(), null, null, 1)).isEmpty();

        var accepted = memory.propose(id, session, new MemoryStore.Propose("two", source.id(), "finding", "two", null));
        memory.confirm(id, session, accepted.id(), true);
        assertThatThrownBy(() -> memory.skip(id, session, accepted.id())).isInstanceOf(KernelProblem.class);
        assertThat(memory.saved(id, session)).hasSize(1);
    }

    @Test
    void deletingLastChatCreatesUsableReplacementAndGuardsActiveTurns() {
        var kernel = new KernelStore(temp.resolve("active.sqlite"));
        var project = kernel.openPersonal();
        String id = project.id(), session = project.personalSessionId();
        var memory = new MemoryStore(kernel, TEST_INDEX);
        var journal = new TurnJournal(kernel);
        var turn = journal.begin(id, session, new SessionTurns.Input("turn", "hello", null));
        var request = new PersonalConversations.Delete("delete", List.of());
        assertThatThrownBy(() -> memory.deleteConversation(id, session, request))
            .isInstanceOf(KernelProblem.class).hasMessageContaining("завершения");
        journal.finish(id, session, "turn", turn.leaseId(), new SessionTurns.Outcome("completed", "answer", List.of()),
            List.of(), false, null, 10);
        var replacement = memory.deleteConversation(id, session, request).personalSessionId();
        assertThat(replacement).isNotEqualTo(session);
        assertThat(kernel.openPersonal().personalSessionId()).isEqualTo(replacement);
        assertThat(kernel.messages(id, replacement)).isEmpty();
        kernel.appendMessage(id, replacement, new KernelModels.AppendMessage("new-user", "user", "new"));
    }

    @Test
    void isolatesProjectsAndFreezesComparisonBaselineWithoutHidingOwnWrites() throws Exception {
        var kernel = new KernelStore(temp.resolve("kernel.sqlite"));
        var a = openRepository(kernel, "a");
        var b = openRepository(kernel, "b");
        var aNormal = newRun(kernel, a, "normal");
        var bNormal = newRun(kernel, b, "normal");
        var memory = new MemoryStore(kernel, TEST_INDEX);
        var baseline = note(kernel, memory, a, aNormal, "courier baseline");
        var outside = note(kernel, memory, b, bNormal, "courier other project");
        var first = newRun(kernel, a, "first");
        var second = newRun(kernel, a, "second");

        kernel.database().write(connection -> {
            for (var run : List.of(first, second)) {
                KernelDatabase.execute(connection, """
                    INSERT INTO comparison_memory_scopes(project_id, run_id, baseline_seq)
                    VALUES (?, ?, ?)
                    """, a.id(), run.id(), baseline.seq());
            }
            return null;
        });
        var own = note(kernel, memory, a, first, "courier own note");
        var later = note(kernel, memory, a, aNormal, "courier added later");

        assertThat(memory.search(a.id(), first.entrySessionId(), null, null, "delivery", 5))
            .extracting(hit -> hit.finding().id()).containsExactlyInAnyOrder(baseline.id(), own.id());
        assertThat(memory.search(a.id(), second.entrySessionId(), null, null, "delivery", 5))
            .extracting(hit -> hit.finding().id()).containsExactly(baseline.id());
        assertThat(memory.search(a.id(), aNormal.entrySessionId(), null, null, "delivery", 5))
            .extracting(hit -> hit.finding().id()).containsExactlyInAnyOrder(baseline.id(), later.id());
        assertThat(memory.search(b.id(), bNormal.entrySessionId(), outside.id(), null, null, 5))
            .extracting(hit -> hit.finding().id()).containsExactly(outside.id());
        assertThat(memory.search(b.id(), bNormal.entrySessionId(), baseline.id(), null, null, 5)).isEmpty();
        assertThatThrownBy(() -> memory.source(a.id(), second.entrySessionId(), own.id()))
            .isInstanceOf(KernelProblem.class);
        var challenge = kernel.appendMessage(a.id(), first.entrySessionId(), new KernelModels.AppendMessage("forget", "user", "forget"));
        for (var forbidden : List.of(baseline, later, outside)) {
            assertThatThrownBy(() -> memory.proposeForget(a.id(), first.entrySessionId(),
                new MemoryStore.ProposeForget("denied-" + forbidden.id(), challenge.id(), forbidden.id())))
                .isInstanceOf(KernelProblem.class);
        }
        var draft = memory.proposeForget(a.id(), first.entrySessionId(),
            new MemoryStore.ProposeForget("forget-own", challenge.id(), own.id()));
        String cursor = kernel.snapshot(a.id()).cursor();
        memory.forget(a.id(), first.entrySessionId(), draft.id(), true);
        assertThat(kernel.events(a.id(), cursor).events()).isEmpty();
        assertThat(memory.search(a.id(), first.entrySessionId(), null, null, "delivery", 5))
            .extracting(hit -> hit.finding().id()).containsExactly(baseline.id());
    }

    @Test
    void exactTaskSearchOnlyIndexesTasksInTheSourceSessionRun() throws Exception {
        var kernel = new KernelStore(temp.resolve("kernel.sqlite"));
        var project = openRepository(kernel, "tasks");
        var first = newRun(kernel, project, "first");
        var second = newRun(kernel, project, "second");
        kernel.database().write(connection -> {
            KernelDatabase.execute(connection, """
                CREATE TABLE board_tasks(project_id TEXT, run_id TEXT, id TEXT, PRIMARY KEY(project_id, id))
                """);
            KernelDatabase.execute(connection, "INSERT INTO board_tasks VALUES (?, ?, ?)", project.id(), first.id(), "task");
            return null;
        });
        String session = first.entrySessionId();
        var message = kernel.appendMessage(project.id(), session, new KernelModels.AppendMessage("origin", "user", "Courier"));
        var wrongMessage = kernel.appendMessage(project.id(), second.entrySessionId(),
            new KernelModels.AppendMessage("foreign-origin", "user", "Courier"));
        var memory = new MemoryStore(kernel, TEST_INDEX);
        assertThatThrownBy(() -> memory.propose(project.id(), session,
            new MemoryStore.Propose("foreign-source", wrongMessage.id(), "finding", "courier pickup", null)))
            .isInstanceOf(KernelProblem.class);
        assertThatThrownBy(() -> memory.propose(project.id(), second.entrySessionId(),
            new MemoryStore.Propose("wrong-run", wrongMessage.id(), "finding", "courier pickup", "task")))
            .isInstanceOf(KernelProblem.class);
        var proposal = memory.propose(project.id(), session, new MemoryStore.Propose(
            "same-run", message.id(), "finding", "courier pickup", "task"));
        var confirmed = memory.confirm(project.id(), session, proposal.id(), true);
        assertThat(memory.search(project.id(), second.entrySessionId(), null, "task", null, 5))
            .extracting(hit -> hit.finding().id()).containsExactly(confirmed.id());
    }

    private KernelModels.Project openRepository(KernelStore kernel, String label) throws Exception {
        var root = Files.createDirectory(temp.resolve(label));
        git(root, "init", "-q");
        git(root, "-c", "user.name=Tests", "-c", "user.email=tests@example.invalid",
            "commit", "--allow-empty", "-qm", "Fixture");
        var project = kernel.openProject(root.toString());
        var agent = new JsonMapper().createObjectNode().put("id", "entry").put("name", "Agent");
        kernel.saveGraph(project.id(), new KernelModels.SaveGraph("graph", 0L, "entry", List.of(agent), List.of()));
        return project;
    }

    private static KernelModels.Run newRun(KernelStore kernel, KernelModels.Project project, String name) {
        return kernel.startRun(project.id(), new KernelModels.StartRun("run-" + name, name, List.of(), null));
    }

    private static MemoryStore.Finding note(KernelStore kernel, MemoryStore memory, KernelModels.Project project,
                                            KernelModels.Run run, String text) {
        String session = run.entrySessionId();
        var message = kernel.appendMessage(project.id(), session, new KernelModels.AppendMessage(
            "message-" + text, "user", text));
        var pending = memory.propose(project.id(), session, new MemoryStore.Propose(
            "proposal-" + text, message.id(), "finding", text, null));
        return memory.confirm(project.id(), session, pending.id(), true);
    }

    private static void git(Path repository, String... args) throws Exception {
        var command = new java.util.ArrayList<>(List.of("git", "-C", repository.toString()));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try (var output = process.getInputStream()) {
            assertThat(process.waitFor()).withFailMessage(new String(output.readAllBytes())).isZero();
        }
    }
}
