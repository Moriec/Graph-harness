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
