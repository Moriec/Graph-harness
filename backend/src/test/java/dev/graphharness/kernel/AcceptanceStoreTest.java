package dev.graphharness.kernel;

import static dev.graphharness.kernel.AcceptanceModels.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class AcceptanceStoreTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    @TempDir Path temp;
    private Path data;
    private Path repository;
    private KernelModels.Project project;
    private KernelModels.Run run;
    private AcceptanceStore acceptance;
    private String patch;

    @BeforeEach
    void openStore() throws Exception {
        data = temp.resolve("kernel.sqlite");
        repository = Files.createDirectory(temp.resolve("repo"));
        Files.writeString(repository.resolve("form.txt"), "before\n");
        git("init", "--quiet", "--initial-branch=main");
        git("config", "core.autocrlf", "false");
        git("add", "form.txt");
        git("-c", "user.name=Tests", "-c", "user.email=tests@example.invalid", "-c", "commit.gpgsign=false",
            "commit", "--quiet", "-m", "feat: fixture");
        Files.writeString(repository.resolve("form.txt"), "after\n");
        patch = git("diff", "--", "form.txt");
        Files.writeString(repository.resolve("form.txt"), "before\n");

        var kernel = new KernelStore(data);
        project = kernel.openProject(repository.toString());
        kernel.saveGraph(project.id(), new KernelModels.SaveGraph("team", 0L, "a",
            List.of(agent("a"), agent("b"), agent("c")), List.of()));
        run = kernel.startRun(project.id(), new KernelModels.StartRun("run", "Fix the form", List.of(), null));
        acceptance = new AcceptanceStore(kernel);
    }

    @Test
    void projectSummaryIncludesOnlyTheLatestAcceptedUnappliedPair() throws Exception {
        var pair = candidate(List.of("a"));
        report("check", pair, "passed");
        var round = open("round", pair, List.of("a", "b"), null);
        assertThat(acceptance.pendingOwnerPatches(project.id())).isEmpty();
        vote("first", round.id(), round.reviewers().getFirst().sessionId(), "approve");
        vote("second", round.id(), round.reviewers().getLast().sessionId(), "approve");
        var pending = new AcceptanceStore.PendingPatch(run.id(), round.id(), pair.patchVersion(), pair.criteriaVersion());
        assertThat(acceptance.pendingOwnerPatches(project.id())).containsExactly(pending);
        var other = new KernelStore(data).openPersonal();
        assertThat(acceptance.pendingOwnerPatches(other.id())).isEmpty();
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + data); var statement = connection.createStatement()) {
            statement.execute("DROP INDEX acceptance_owner_pending");
        }
        var reopened = new AcceptanceStore(new KernelStore(data));
        assertThat(reopened.pendingOwnerPatches(project.id())).containsExactly(pending);
        reopened.apply(project.id(), run.id(), new ConfirmApply("apply", pair, round.id(), true));
        assertThat(reopened.pendingOwnerPatches(project.id())).isEmpty();
    }

    @Test
    void requiresVerifiedPairBeforeOpeningReviewAndCountsOnlyAssignedSessionVotes() {
        var pair = candidate(List.of("a"));
        var unavailable = report("test-1", pair, "unavailable");
        assertThat(unavailable.admission()).isEqualTo("waiting");
        assertThat(report("test-2", pair, "failed").admission()).isEqualTo("changes_required");
        assertThatThrownBy(() -> open("bad", pair, List.of("a", "b"), null))
            .isInstanceOf(KernelProblem.class).hasMessage("Patch and criteria have not passed mandatory checks");

        assertThat(report("test-3", pair, "passed").admission()).isEqualTo("admitted");
        var round = open("round-1", pair, List.of("a", "b"), null);
        assertThat(round.threshold()).isEqualTo(2);
        assertThat(round.reviewers()).extracting(Reviewer::sessionId).doesNotContain(run.entrySessionId());
        assertThatThrownBy(() -> vote("bad-session", round.id(), run.entrySessionId(), "approve"))
            .isInstanceOf(KernelProblem.class).hasMessage("Vote must come from the assigned review session");

        String authorSession = round.reviewers().getFirst().sessionId();
        String otherSession = round.reviewers().getLast().sessionId();
        var voted = vote("vote-first", round.id(), authorSession, "approve");
        assertThat(voted.state()).isEqualTo("open");
        assertThat(acceptance.reviewContext(project.id(), run.id(), round.id(), otherSession).visibleVotes()).isEmpty();
        assertThat(acceptance.reviewContext(project.id(), run.id(), round.id(), authorSession).visibleVotes()).hasSize(1);
        assertThat(voted.votes()).singleElement().satisfies(vote -> assertThat(vote.author()).isTrue());
        assertThat(vote("vote-first", round.id(), authorSession, "approve")).isEqualTo(voted);
        assertThatThrownBy(() -> vote("second-from-author", round.id(), authorSession, "return"))
            .isInstanceOf(KernelProblem.class).hasMessage("Reviewer already voted in this round");
        var accepted = vote("vote-second", round.id(), otherSession, "approve");
        assertThat(accepted.state()).isEqualTo("accepted");
        assertThat(accepted.votes()).hasSize(2);
    }

    @Test
    void requiresOneNonAuthorApprovalAndWaitsForEveryMemberOfThreePersonRound() {
        var pair = candidate(List.of("a", "b"));
        report("check", pair, "passed");
        var round = open("round", pair, List.of("a", "b", "c"), null);
        vote("v1", round.id(), round.reviewers().get(0).sessionId(), "approve");
        var afterSecond = vote("v2", round.id(), round.reviewers().get(1).sessionId(), "approve");
        assertThat(afterSecond.state()).isEqualTo("open");
        assertThat(vote("v3", round.id(), round.reviewers().get(2).sessionId(), "return").state())
            .isEqualTo("returned");
    }

    @Test
    void acceptsTwoOfThreeWhenAnIndependentReviewerApproves() {
        var pair = candidate(List.of("a"));
        report("check", pair, "passed");
        var round = open("round", pair, List.of("a", "b", "c"), null);
        vote("v1", round.id(), round.reviewers().get(0).sessionId(), "approve");
        vote("v2", round.id(), round.reviewers().get(1).sessionId(), "approve");
        var finished = vote("v3", round.id(), round.reviewers().get(2).sessionId(), "return");
        assertThat(finished.state()).isEqualTo("accepted");
    }

    @Test
    void replacesRoundAndPreservesHistoryAcrossRestartAndCriteriaChanges() {
        var pair = candidate(List.of("a"));
        report("report", pair, "passed");
        var original = open("original", pair, List.of("a", "b"), null);
        vote("initial", original.id(), original.reviewers().getFirst().sessionId(), "approve");
        var replacement = open("replace", pair, List.of("a", "c"), original.id());
        assertThat(replacement.votes()).isEmpty();
        assertThat(replacement.reviewers()).extracting(Reviewer::sessionId)
            .doesNotContainAnyElementsOf(original.reviewers().stream().map(Reviewer::sessionId).toList());
        assertThatThrownBy(() -> vote("old-round", original.id(), original.reviewers().getLast().sessionId(), "approve"))
            .isInstanceOf(KernelProblem.class).hasMessage("Review round is closed");

        var reopened = new AcceptanceStore(new KernelStore(data));
        var stored = reopened.snapshot(project.id(), run.id());
        assertThat(stored.rounds()).extracting(Round::state).containsExactly("replaced", "open");
        assertThat(stored.rounds().getFirst().votes()).hasSize(1);
        assertThat(stored.rounds().getLast().id()).isEqualTo(replacement.id());

        reopened.setCriteria(project.id(), run.id(), new SetCriteria("edit-criteria", 1L,
            List.of(new Criterion("submit", "One request with retained input", "Browser test"))));
        assertThat(reopened.snapshot(project.id(), run.id()).admission()).isEqualTo("waiting");
        assertThatThrownBy(() -> report("stale", pair, "passed")).isInstanceOf(KernelProblem.class);
        assertThatThrownBy(() -> vote("old-version", replacement.id(), replacement.reviewers().getFirst().sessionId(), "approve"))
            .isInstanceOf(KernelProblem.class).hasMessage("Review round is closed");
    }

    @Test
    void appliesOnlyAfterOwnerConfirmsTheAcceptedPairAndLeavesIndexUntouched() throws Exception {
        var pair = candidate(List.of("a"));
        report("passed", pair, "passed");
        var round = acceptedRound(pair);
        var rejected = new ConfirmApply("unconfirmed", pair, round.id(), false);
        assertThatThrownBy(() -> acceptance.apply(project.id(), run.id(), rejected))
            .isInstanceOf(KernelProblem.class);
        assertThat(Files.readString(repository.resolve("form.txt"))).isEqualTo("before\n");

        var confirmation = new ConfirmApply("confirm", pair, round.id(), true);
        var outcome = acceptance.apply(project.id(), run.id(), confirmation);
        assertThat(outcome.state()).isEqualTo("applied");
        assertThat(Files.readString(repository.resolve("form.txt"))).isEqualTo("after\n");
        assertThat(git("diff", "--cached")).isEmpty();
        assertThat(git("rev-parse", "HEAD").strip()).isEqualTo(run.gitBase());
        assertThat(new AcceptanceStore(new KernelStore(data)).apply(project.id(), run.id(), confirmation)).isEqualTo(outcome);
        assertThatThrownBy(() -> acceptance.apply(project.id(), run.id(), new ConfirmApply("again", pair, round.id(), true)))
            .isInstanceOf(KernelProblem.class);
    }

    @Test
    void preservesUsersTouchedFileWhenBaseOrWorkingTreeHasChanged() throws Exception {
        var pair = candidate(List.of("a"));
        report("passed", pair, "passed");
        var round = acceptedRound(pair);
        Files.writeString(repository.resolve("form.txt"), "owner edit\n");
        var result = acceptance.apply(project.id(), run.id(), new ConfirmApply("apply", pair, round.id(), true));
        assertThat(result.state()).isEqualTo("conflict");
        assertThat(result.message()).contains("changed");
        assertThat(Files.readString(repository.resolve("form.txt"))).isEqualTo("owner edit\n");

        Files.writeString(repository.resolve("form.txt"), "before\n");
        git("checkout", "-qb", "another");
        var movedBranch = acceptance.apply(project.id(), run.id(), new ConfirmApply("apply-new", pair, round.id(), true));
        assertThat(movedBranch.state()).isEqualTo("conflict");
        assertThat(movedBranch.message()).contains("branch");
        assertThat(Files.readString(repository.resolve("form.txt"))).isEqualTo("before\n");
    }

    @Test
    void refusesToMoveADirtyRenameSource() throws Exception {
        git("mv", "form.txt", "renamed.txt");
        patch = git("diff", "--cached", "--binary", "--");
        git("mv", "renamed.txt", "form.txt");

        var pair = candidate(List.of("a"));
        report("passed", pair, "passed");
        var round = acceptedRound(pair);
        Files.writeString(repository.resolve("form.txt"), "owner edit\n");
        var result = acceptance.apply(project.id(), run.id(), new ConfirmApply("apply-rename", pair, round.id(), true));

        assertThat(result.state()).isEqualTo("conflict");
        assertThat(Files.readString(repository.resolve("form.txt"))).isEqualTo("owner edit\n");
        assertThat(repository.resolve("renamed.txt")).doesNotExist();
    }

    @Test
    void blocksNewCriteriaPatchAndEvidenceWhileGitIsApplying() throws Exception {
        var pair = candidate(List.of("a"));
        report("passed", pair, "passed");
        var round = acceptedRound(pair);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var applying = new AcceptanceStore(new KernelStore(data), (directory, candidate) -> {
            started.countDown();
            try {
                assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new AssertionError(stopped);
            }
            return GitPatchApplication.apply(directory, candidate);
        });
        try (var pool = Executors.newSingleThreadExecutor()) {
            var result = pool.submit(() -> applying.apply(project.id(), run.id(),
                new ConfirmApply("confirm-live", pair, round.id(), true)));
            try {
                assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(acceptance.snapshot(project.id(), run.id()).application().state()).isEqualTo("applying");
                assertThatThrownBy(() -> acceptance.setCriteria(project.id(), run.id(), new SetCriteria("edit-live", 1L,
                    List.of(new Criterion("changed", "Change", "Browser test")))))
                    .isInstanceOf(KernelProblem.class).hasMessage("Applying accepted patch");
                assertThatThrownBy(() -> acceptance.publishPatch(project.id(), run.id(),
                    new PublishPatch("new-patch", 1L, run.gitBase(), "refs/heads/main", patch, null, List.of("a"))))
                    .isInstanceOf(KernelProblem.class).hasMessage("Applying accepted patch");
                assertThatThrownBy(() -> report("new-report", pair, "failed"))
                    .isInstanceOf(KernelProblem.class).hasMessage("Applying accepted patch");
            } finally {
                release.countDown();
            }
            assertThat(result.get(10, TimeUnit.SECONDS).state()).isEqualTo("applied");
        }
    }

    @Test
    void requiresAnExplicitReplacementWhenThirdReviewerLosesAccess() {
        var pair = candidate(List.of("a"));
        report("check", pair, "passed");
        var round = open("round", pair, List.of("a", "b", "c"), null);
        vote("a-approved", round.id(), round.reviewers().get(0).sessionId(), "approve");
        vote("b-approved", round.id(), round.reviewers().get(1).sessionId(), "approve");

        var current = new KernelStore(data);
        var revoked = JSON.createObjectNode().put("id", "c").put("name", "Reviewer");
        current.saveGraph(project.id(), new KernelModels.SaveGraph("revoke", 1L, "a",
            List.of(agent("a"), agent("b"), revoked), List.of()));
        assertThatThrownBy(() -> vote("revoked", round.id(), round.reviewers().get(2).sessionId(), "approve"))
            .isInstanceOf(KernelProblem.class).hasMessage("Reviewer does not have permission to vote");
        assertThat(acceptance.snapshot(project.id(), run.id()).rounds().getLast().state()).isEqualTo("open");
        var replacement = open("replace", pair, List.of("a", "b"), round.id());
        assertThat(replacement.threshold()).isEqualTo(2);
        assertThat(replacement.votes()).isEmpty();
    }

    @Test
    void exposesInterruptedApplicationAfterRestartAndBlocksEveryRetry() throws Exception {
        var pair = candidate(List.of("a"));
        report("passed", pair, "passed");
        var round = acceptedRound(pair);
        var abandoned = new Application("application", pair, round.id(), "applying", "Applying accepted patch");
        String state = JSON.writeValueAsString(abandoned);
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + data)) {
            KernelDatabase.execute(connection, "INSERT INTO acceptance_applies VALUES (?, ?, ?, ?)",
                project.id(), run.id(), "original-confirmation", state);
        }
        var reopened = new AcceptanceStore(new KernelStore(data));
        assertThat(reopened.snapshot(project.id(), run.id()).application().state()).isEqualTo("unknown");
        assertThat(reopened.apply(project.id(), run.id(), new ConfirmApply("original-confirmation", pair, round.id(), true))
            .state()).isEqualTo("unknown");
        assertThatThrownBy(() -> reopened.apply(project.id(), run.id(), new ConfirmApply("retry", pair, round.id(), true)))
            .isInstanceOf(KernelProblem.class).hasMessage("Application stopped before its result was recorded");
        assertThat(Files.readString(repository.resolve("form.txt"))).isEqualTo("before\n");
    }

    private Round acceptedRound(Pair pair) {
        var round = open("round", pair, List.of("a", "b"), null);
        vote("a-approved", round.id(), round.reviewers().get(0).sessionId(), "approve");
        var accepted = vote("b-approved", round.id(), round.reviewers().get(1).sessionId(), "approve");
        assertThat(accepted.state()).isEqualTo("accepted");
        return accepted;
    }

    private Pair candidate(List<String> authors) {
        acceptance.setCriteria(project.id(), run.id(), new SetCriteria("criteria", 0L,
            List.of(new Criterion("submit", "One request", "Browser test"))));
        var published = acceptance.publishPatch(project.id(), run.id(), new PublishPatch("publish", 0L,
            run.gitBase(), "refs/heads/main", patch, null, authors));
        assertThat(published.contentHash()).hasSize(64);
        return new Pair(published.version(), 1);
    }

    private CheckOutcome report(String id, Pair pair, String status) {
        return acceptance.recordReport(project.id(), run.id(),
            new RecordReport(id, pair, "submit", id, status, "Observed", "report/" + id));
    }

    private Round open(String id, Pair pair, List<String> reviewers, String replace) {
        return acceptance.openRound(project.id(), run.id(), new OpenRound(id, pair, reviewers, replace));
    }

    private Round vote(String id, String roundId, String sessionId, String decision) {
        return acceptance.vote(project.id(), run.id(), roundId, new CastVote(id, sessionId, decision, "Reason"));
    }

    private static JsonNode agent(String id) {
        return JSON.createObjectNode().put("id", id).put("name", id).set("permissions", JSON.createArrayNode().add("vote"));
    }

    private String git(String... args) throws Exception {
        var command = new java.util.ArrayList<>(List.of("git", "-C", repository.toString()));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String diagnostic = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).withFailMessage(diagnostic).isZero();
        return output;
    }
}
