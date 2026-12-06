package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.*;

import dev.graphharness.sandbox.WorkspaceTools;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class ProjectDocumentsTest {
    @TempDir Path temp;
    KernelStore store;
    KernelModels.Project project;
    Path repository;
    ProjectDocuments docs;
    String initial;
    String branch;
    String skill = "---\nname: review-code\ndescription: Check changes\n---\n\nRead the diff.\n";

    @BeforeEach void setUp() throws Exception {
        store = new KernelStore(temp.resolve("kernel.sqlite"));
        project = ManagedProject.create(store, temp.resolve("projects"), "Test", UUID.randomUUID());
        repository = Path.of(project.directory());
        docs = new ProjectDocuments(project);
        initial = docs.list().revision();
        branch = docs.list().branch();
    }

    @Test void newRunReadsSingleFileCommitsAndEarlierRunRemainsPinned() throws Exception {
        String agentId = UUID.randomUUID().toString();
        store.saveGraph(project.id(), new KernelModels.SaveGraph("graph", 0L, agentId, List.of(
            new JsonMapper().createObjectNode().put("id", agentId).put("name", "Reviewer")
                .set("skillRefs", new JsonMapper().createArrayNode().add("review-code"))), List.of()));
        var before = store.startRun(project.id(), new KernelModels.StartRun("before", "Before", List.of(), null));
        Files.writeString(repository.resolve("owner.txt"), "staged");
        git("add", "owner.txt");
        Files.writeString(repository.resolve("owner.txt"), "unstaged");
        var rules = docs.save(new ProjectDocuments.Edit(null, initial, branch, "Review changes.\n"));
        var saved = docs.save(new ProjectDocuments.Edit("review-code", rules.revision(), branch, skill));
        assertThat(docs.list().skills()).containsExactly("review-code");
        assertThat(docs.read("review-code")).isEqualTo(saved);
        assertThat(git("diff", "--name-only", initial, rules.revision())).isEqualTo("AGENTS.md");
        assertThat(git("diff", "--name-only", rules.revision(), saved.revision())).isEqualTo(".agents/skills/review-code/SKILL.md");
        assertThat(git("show", ":owner.txt")).isEqualTo("staged");
        assertThat(Files.readString(repository.resolve("owner.txt"))).isEqualTo("unstaged");
        assertThat(docs.save(new ProjectDocuments.Edit("review-code", saved.revision(), branch, skill))).isEqualTo(saved);

        var after = store.startRun(project.id(), new KernelModels.StartRun("after", "After", List.of(), null));
        assertThat(after.gitBase()).isEqualTo(saved.revision());
        var workspaces = new RunWorkspace(temp.resolve("data"));
        var checkout = workspaces.prepare(project, after).copy();
        assertThat(WorkspaceTools.hasProjectSkill(checkout.toRealPath(), "review-code")).isTrue();
        assertThat(Files.readString(checkout.resolve("AGENTS.md"))).isEqualTo("Review changes.\n");
        assertThat(checkout.resolve("owner.txt")).doesNotExist();
        assertThat(workspaces.prepare(project, before).copy().resolve("AGENTS.md")).doesNotExist();
    }

    @Test void refusesOldVersionsAndLocalChangesIncludingUntrackedAndStagedDocuments() throws Exception {
        Files.writeString(repository.resolve("AGENTS.md"), "owner");
        assertThatThrownBy(() -> docs.save(new ProjectDocuments.Edit(null, initial, branch, "new")))
            .isInstanceOf(KernelProblem.class);
        assertThat(Files.readString(repository.resolve("AGENTS.md"))).isEqualTo("owner");
        Files.delete(repository.resolve("AGENTS.md"));
        var first = docs.save(new ProjectDocuments.Edit(null, initial, branch, "first"));
        assertThatThrownBy(() -> docs.save(new ProjectDocuments.Edit(null, initial, branch, "second")))
            .isInstanceOf(KernelProblem.class);
        Files.writeString(repository.resolve("AGENTS.md"), "staged");
        git("add", "AGENTS.md");
        Files.writeString(repository.resolve("AGENTS.md"), "first");
        assertThatThrownBy(() -> docs.save(new ProjectDocuments.Edit(null, first.revision(), branch, "second")))
            .isInstanceOf(KernelProblem.class);
        assertThat(git("show", ":AGENTS.md")).isEqualTo("staged");
        assertThat(docs.read(null)).isEqualTo(first);
    }

    @Test void restrictsNamesContentAndDocumentPaths() throws Exception {
        for (String name : List.of("../escape", "a/b", "NUL", "con", "Upper", "")) {
            assertThatThrownBy(() -> docs.read(name)).isInstanceOf(KernelProblem.class);
        }
        assertThatThrownBy(() -> docs.save(new ProjectDocuments.Edit("other", initial, branch, skill)))
            .isInstanceOf(KernelProblem.class);
        assertThatThrownBy(() -> docs.save(new ProjectDocuments.Edit(null, initial, branch, "я".repeat(12_001))))
            .isInstanceOf(KernelProblem.class);
        assertThatThrownBy(() -> new ProjectDocuments(store.openPersonal())).isInstanceOf(KernelProblem.class);
        Path elsewhere = Files.createDirectory(temp.resolve("outside"));
        try { Files.createSymbolicLink(repository.resolve(".agents"), elsewhere); }
        catch (java.nio.file.FileSystemException | UnsupportedOperationException unsupported) {
            org.junit.jupiter.api.Assumptions.abort("Symbolic links unavailable");
        }
        assertThatThrownBy(() -> docs.save(new ProjectDocuments.Edit("review-code", initial, branch, skill)))
            .isInstanceOf(KernelProblem.class);
        assertThat(elsewhere.resolve("skills")).doesNotExist();
        assertThat(docs.list().revision()).isEqualTo(initial);
    }

    @Test void refusesExternalFiltersInTheWorkingTreeOrIndexBeforeRunningThem() throws Exception {
        Path marker = temp.resolve("filter-ran");
        String filter = "echo executed > '" + marker + "'";
        git("config", "filter.example.clean", filter);
        git("config", "filter.example.smudge", filter);
        Path attrs = Files.writeString(repository.resolve(".gitattributes"), "AGENTS.md filter=example\n");
        assertThatThrownBy(() -> docs.save(new ProjectDocuments.Edit(null, initial, branch, "rules")))
            .isInstanceOf(KernelProblem.class).hasMessageContaining("Git-фильтр");
        git("add", ".gitattributes");
        Files.delete(attrs);
        assertThatThrownBy(() -> docs.save(new ProjectDocuments.Edit(null, initial, branch, "rules")))
            .isInstanceOf(KernelProblem.class).hasMessageContaining("Git-фильтр");
        assertThat(marker).doesNotExist();
        assertThat(docs.list().revision()).isEqualTo(initial);
    }

    @Test void refusesAnotherBranchAtTheSameCommitAndAnUnfinishedOperation() throws Exception {
        git("switch", "-c", "another");
        var edit = new ProjectDocuments.Edit(null, initial, branch, "new rules");
        assertThatThrownBy(() -> docs.save(edit)).isInstanceOf(KernelProblem.class);
        git("switch", "main");
        Files.writeString(repository.resolve(".git/MERGE_HEAD"), initial + "\n");
        assertThatThrownBy(() -> docs.save(edit)).isInstanceOf(KernelProblem.class);
        assertThat(docs.list().revision()).isEqualTo(initial);
        assertThat(repository.resolve("AGENTS.md")).doesNotExist();
    }

    @Test @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="HARNESS_FILES_TEST", matches="1")
    void sandboxReadReturnsSavedRootInstructionsAndTheSelectedSkill() throws Exception {
        var rules = docs.save(new ProjectDocuments.Edit(null, initial, branch, "Review changes."));
        var saved = docs.save(new ProjectDocuments.Edit("review-code", rules.revision(), branch, skill));
        var run = new KernelModels.Run(UUID.randomUUID().toString(), "Read files", List.of(), saved.revision(), 1, "agent", "session");
        var checkout = new RunWorkspace(temp.resolve("data")).prepare(project, run);
        var tools = new WorkspaceTools(new dev.graphharness.sandbox.ContainerRunner(checkout.directory()),
            checkout.copy(), java.util.Set.of("file_read"), List.of("review-code"));
        var result = tools.read("AGENTS.md");
        assertThat(result.path("instructions").get(0).path("text").asString()).isEqualTo("Review changes.");
        assertThat(result.path("skills").get(0).path("text").asString()).isEqualTo(skill);
    }

    private String git(String... args) {
        return KernelGit.command(repository, "fixture git failed", args);
    }
}
