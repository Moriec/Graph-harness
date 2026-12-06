package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManagedProjectTest {
    @TempDir Path temp;

    @Test void initializesAUsableRepositoryAndMakesADuplicateSubmissionIdempotent() throws Exception {
        var projects = temp.resolve("projects");
        var store = new KernelStore(temp.resolve("kernel.sqlite"));
        var id = UUID.randomUUID();
        var created = ManagedProject.create(store, projects, "Учебный проект", id);
        assertThat(KernelGit.base(created.directory(), null)).matches("[0-9a-f]{40,64}");
        assertThat(Path.of(created.directory())).isEqualTo(projects.resolve("Учебный проект").toRealPath());
        assertThat(ManagedProject.create(store, projects, "Учебный проект", id)).isEqualTo(created);
        assertThatThrownBy(() -> ManagedProject.create(new KernelStore(temp.resolve("kernel.sqlite")), projects, "Другая папка", id)).isInstanceOf(KernelProblem.class);
        assertThat(projects.resolve("Другая папка")).doesNotExist();
        assertThatThrownBy(() -> ManagedProject.create(store, projects, "Учебный проект", UUID.randomUUID())).isInstanceOf(KernelProblem.class);
    }

    @Test void detachedProjectSurvivesRestartAndOnlyExplicitOpenRestoresHistory() throws Exception {
        Path database = temp.resolve("kernel.sqlite");
        var store = new KernelStore(database);
        var command = UUID.randomUUID();
        var project = ManagedProject.create(store, temp, "Example", command);
        Path checkout = Path.of(project.directory());
        Path linked = temp.resolve("linked");
        KernelGit.command(checkout, "worktree", "worktree", "add", "--detach", linked.toString());
        String gitfile = Files.readString(linked.resolve(".git"));
        Files.writeString(linked.resolve("untracked"), "work in progress");
        String base = KernelGit.base(project.directory(), null);
        store.removeProject(project.id());
        var restarted = new KernelStore(database);
        assertThat(restarted.listProjects()).isEmpty();
        assertThatThrownBy(() -> ManagedProject.create(restarted, temp, "Example", command)).isInstanceOf(KernelProblem.class);
        assertThat(restarted.listProjects()).isEmpty();
        assertThat(Files.readString(linked.resolve(".git"))).isEqualTo(gitfile);
        assertThat(Files.readString(linked.resolve("untracked"))).isEqualTo("work in progress");
        assertThat(KernelGit.base(linked.toString(), null)).isEqualTo(base);
        assertThat(restarted.openProject(checkout.toString())).isEqualTo(project);
    }

    @Test void leavesExistingDirectoriesAndFilesOutsideTheRootUntouched() throws Exception {
        var projects = Files.createDirectory(temp.resolve("projects"));
        var store = new KernelStore(temp.resolve("kernel.sqlite"));
        var existing = Files.createDirectory(projects.resolve("existing"));
        Files.writeString(existing.resolve("keep"), "owner data");
        for (String name : new String[]{"../outside", "existing", "C:\\bad", ".git", "NUL", "NUL.txt", "a/b", "bad."}) {
            assertThatThrownBy(() -> ManagedProject.create(store, projects, name, UUID.randomUUID())).as(name).isInstanceOf(KernelProblem.class);
        }
        assertThat(existing.resolve(".git")).doesNotExist();
        assertThat(Files.readString(existing.resolve("keep"))).isEqualTo("owner data");
        assertThat(temp.resolve("outside")).doesNotExist();
    }
}
