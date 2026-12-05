package dev.graphharness.kernel;

import static dev.graphharness.kernel.ComparisonModels.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ComparisonStoreTest {
    @TempDir Path temp;
    private Path data;
    private Path repo;
    private KernelStore kernel;
    private AcceptanceStore acceptance;
    private ComparisonStore comparisons;
    private KernelModels.Project project;
    private Input input;

    @BeforeEach
    void prepare() throws Exception {
        data = temp.resolve("kernel.sqlite");
        repo = Files.createDirectory(temp.resolve("repo"));
        git("init", "--quiet", "--initial-branch=main");
        git("config", "core.autocrlf", "false");
        Files.writeString(repo.resolve("form.txt"), "before\n");
        git("add", "form.txt");
        git("-c", "user.name=Tests", "-c", "user.email=tests@example.invalid", "-c", "commit.gpgsign=false",
            "commit", "--quiet", "-m", "feat: fixture");
        String base = git("rev-parse", "HEAD").strip();
        kernel = new KernelStore(data);
        acceptance = new AcceptanceStore(kernel);
        comparisons = new ComparisonStore(kernel, acceptance);
        project = kernel.openProject(repo.toString());
        input = new Input("compare", new PresetModels.Selection("artel", 1L), new PresetModels.Selection("specialists", 1L),
            new Scenario("Fix the form", base, List.of(new AcceptanceModels.Criterion("form", "One POST", "Browser check")),
                "double-submit-v1", List.of("Public form fixture")), new Budget(1000L, 5000L, "USD"));
    }

    @Test
    void timesIndependentSessionStatesAcrossParallelWorkRestartAndStop() {
        var pair = comparisons.start(project.id(), input);
        var left = pair.left();
        var right = pair.right();
        String otherAgent = left.graph().agents().stream().map(a -> a.path("id").asString())
            .filter(id -> !id.equals(left.graph().entryAgentId())).findFirst().orElseThrow();
        kernel.database().write(c -> {
            KernelStore.insertSession(c, project.id(), new KernelModels.Session("parallel", left.runId(), otherAgent));
            BoardSessions.set(c, project.id(), left.entrySessionId(), "running", 100);
            BoardSessions.set(c, project.id(), "parallel", "running", 120);
            BoardSessions.set(c, project.id(), right.entrySessionId(), "waiting", 125);
            BoardSessions.set(c, project.id(), left.entrySessionId(), "waiting", 150);
            BoardSessions.set(c, project.id(), left.entrySessionId(), "waiting", 170);
            BoardSessions.set(c, project.id(), "parallel", "completed", 180);
            return null;
        });
        var fresh = new KernelStore(data);
        var reporter = new ComparisonStore(fresh, new AcceptanceStore(fresh));
        var active = reporter.report(project.id(), pair.id(), 200);
        assertThat(active.left().workMs()).isEqualTo(110L);
        assertThat(active.left().waitMs()).isEqualTo(50L);
        assertThat(active.right().workMs()).isZero();
        assertThat(active.right().waitMs()).isEqualTo(75L);
        fresh.database().write(c -> {
            BoardSessions.set(c, project.id(), left.entrySessionId(), "ready", 210);
            BoardSessions.set(c, project.id(), left.entrySessionId(), "running", 250);
            BoardSessions.stop(c, project.id(), right.runId(), 215);
            BoardSessions.stop(c, project.id(), right.runId(), 260);
            BoardSessions.set(c, project.id(), right.entrySessionId(), "completed", 280);
            return null;
        });
        var result = reporter.report(project.id(), pair.id(), 300);
        assertThat(result.left().workMs()).isEqualTo(160L);
        assertThat(result.left().waitMs()).isEqualTo(60L);
        assertThat(result.right().waitMs()).isEqualTo(90L);
        // A restart cannot establish how long an abandoned model reservation actually ran.
        fresh.database().write(c -> {
            KernelDatabase.execute(c, "UPDATE board_sessions SET worker='previous-process' WHERE session_id=?", left.entrySessionId());
            return null;
        });
        var restarted = new ComparisonStore(fresh, new AcceptanceStore(fresh)).report(project.id(), pair.id());
        assertThat(restarted.left().workMs()).isNull();
        assertThat(restarted.left().waitMs()).isEqualTo(60L);
        assertThat(restarted.right().workMs()).isZero();
        assertThat(restarted.right().waitMs()).isEqualTo(90L);
    }

    @Test
    void historicalAttemptsWithoutRecordedStateTimesStayUnknown() {
        var pair = comparisons.start(project.id(), input);
        var traces = new TurnObservationStore(kernel);
        var scope = new dev.graphharness.turn.TurnLoop.Scope(project.id(), pair.left().runId(),
            pair.left().graph().entryAgentId(), pair.left().entrySessionId(), null);
        var finished = traces.begin(scope, null);
        traces.begin(scope, null);
        kernel.database().write(c -> {
            TurnObservationStore.finish(c, finished, "ok", 420);
            return null;
        });
        // Remove the baseline to reproduce an attempt created by a pre-timing kernel.
        kernel.database().write(c -> {
            KernelDatabase.execute(c, "DELETE FROM comparison_timing_runs WHERE project_id=? AND run_id=?",
                project.id(), pair.left().runId());
            return null;
        });
        var report = comparisons.report(project.id(), pair.id());
        assertThat(report.left().workMs()).isNull();
        assertThat(report.left().waitMs()).isNull();
        assertThat(report.left().turnTiming()).isEqualTo(new TurnTiming(420L, 1, 2));
        assertThat(report.right().turnTiming()).isNull();
        assertThat(report.right().workMs()).isZero();
        assertThat(report.right().waitMs()).isZero();
    }

    @Test
    void createsTwoIsolatedRunsFromTheSameInputsAndPreservesOrdinaryProjectGraph() throws Exception {
        var preview = comparisons.preview(project.id(), input);
        assertThat(preview.perSide()).isEqualTo(input.perSide());
        assertThat(preview.total()).isEqualTo(new Budget(2000L, 10000L, "USD"));

        var pair = comparisons.start(project.id(), input);
        assertThatThrownBy(() -> acceptance.setCriteria(project.id(), pair.left().runId(),
            new AcceptanceModels.SetCriteria("change-experiment", 1L,
                List.of(new AcceptanceModels.Criterion("other", "Different goal", "Different check")))))
            .isInstanceOf(KernelProblem.class).hasMessage("Comparison criteria are pinned");
        assertThat(comparisons.start(project.id(), input)).isEqualTo(pair);
        assertThat(pair.left().runId()).isNotEqualTo(pair.right().runId());
        assertThat(pair.left().entrySessionId()).isNotEqualTo(pair.right().entrySessionId());
        assertThat(pair.left().graph().entryAgentId()).isNotEqualTo(pair.right().graph().entryAgentId());
        var leftRun = kernel.getRun(project.id(), pair.left().runId());
        var rightRun = kernel.getRun(project.id(), pair.right().runId());
        assertThat(leftRun.gitBase()).isEqualTo(rightRun.gitBase()).isEqualTo(input.scenario().base());
        assertThat(leftRun.criteria()).isEqualTo(rightRun.criteria()).containsExactly("One POST");
        assertThat(acceptance.snapshot(project.id(), leftRun.id()).criteria().getFirst().items())
            .isEqualTo(acceptance.snapshot(project.id(), rightRun.id()).criteria().getFirst().items());
        assertThat(kernel.snapshot(project.id()).graph().revision()).isZero();
        assertThat(kernel.runGraph(project.id(), leftRun.id())).isEqualTo(pair.left().graph());

        var workspaces = new RunWorkspace(temp.resolve("workspaces"));
        var left = workspaces.prepare(project, leftRun);
        var right = workspaces.prepare(project, rightRun);
        Files.writeString(left.copy().resolve("form.txt"), "variant A\n");
        assertThat(Files.readString(right.copy().resolve("form.txt"))).isEqualTo("before\n");
        assertThat(Files.readString(repo.resolve("form.txt"))).isEqualTo("before\n");

        kernel.appendMessage(project.id(), pair.left().entrySessionId(), new KernelModels.AppendMessage("private-result",
            "assistant", "Left-only result"));
        assertThat(kernel.messages(project.id(), pair.right().entrySessionId()))
            .extracting(KernelModels.Message::text).contains("Public form fixture").doesNotContain("Left-only result");
    }

    @Test
    void reportsPartialEvidenceAndKeepsHistoricalPresetNamesAcrossRestart() throws Exception {
        var pair = comparisons.start(project.id(), input);
        Files.writeString(repo.resolve("form.txt"), "wrong\n");
        String diff = git("diff", "--", "form.txt");
        Files.writeString(repo.resolve("form.txt"), "before\n");
        String left = pair.left().runId();
        var candidate = acceptance.publishPatch(project.id(), left, new AcceptanceModels.PublishPatch("left-patch", 0L,
            input.scenario().base(), "refs/heads/main", diff, null, List.of(pair.left().graph().entryAgentId())));
        acceptance.recordReport(project.id(), left, new AcceptanceModels.RecordReport("left-check",
            new AcceptanceModels.Pair(candidate.version(), 1), "form", "browser-1", "failed", "Observed two POSTs", "report/left"));
        kernel.renamePreset("artel", "Новое имя");
        var reopened = new KernelStore(data);
        var fresh = new ComparisonStore(reopened, new AcceptanceStore(reopened));
        var report = fresh.report(project.id(), pair.id());
        assertThat(report.comparison().plan().left().name()).isEqualTo("Артель");
        assertThat(report.left().observations()).singleElement().satisfies(observation -> {
            assertThat(observation.status()).isEqualTo("failed");
            assertThat(observation.artifactRef()).isEqualTo("report/left");
        });
        assertThat(report.right().observations()).singleElement().satisfies(observation ->
            assertThat(observation.status()).isEqualTo("pending"));
        assertThat(report.left().costMicros()).isNull();
        assertThat(report.right().costMicros()).isNull();

        var other = fresh.start(project.id(), new Input("compare-again", input.left(), input.right(), input.scenario(),
            input.perSide()));
        assertThat(other.id()).isNotEqualTo(pair.id());
        assertThat(other.plan().left().name()).isEqualTo("Новое имя");
    }

    @Test
    void pinsTheSameProjectMemoryWatermarkForBothSides() throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + data);
             var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE memory_findings (seq INTEGER PRIMARY KEY AUTOINCREMENT, project_id TEXT NOT NULL)");
            KernelDatabase.execute(connection, "INSERT INTO memory_findings(project_id) VALUES (?)", project.id());
            KernelDatabase.execute(connection, "INSERT INTO memory_findings(project_id) VALUES (?)", project.id());
            KernelDatabase.execute(connection, "INSERT INTO memory_findings(project_id) VALUES (?)", "another");
        }

        var pair = comparisons.start(project.id(), input);
        assertThat(pair.plan().memoryBaselineSequence()).isEqualTo(2);
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + data)) {
            var scopes = KernelDatabase.list(connection, """
                SELECT baseline_seq FROM comparison_memory_scopes WHERE project_id = ? AND run_id IN (?, ?)
                """, row -> row.getLong(1), project.id(), pair.left().runId(), pair.right().runId());
            assertThat(scopes).containsExactly(2L, 2L);
        }
    }

    @Test
    void keepsBoardAndQuestionOperationsInsideTheirPinnedRunGraph() {
        var pair = comparisons.start(project.id(), input);
        var board = new KernelBoard(kernel);
        var routing = new KernelRouting(kernel, board);
        var left = pair.left();
        var right = pair.right();
        String leftAuthor = left.graph().entryAgentId();
        String leftReviewer = left.graph().agents().getLast().path("id").stringValue();
        String rightActor = right.graph().entryAgentId();
        var task = board.openTask(project.id(), left.runId(), new KernelBoard.NewTask("left-task", left.entrySessionId(),
            "Verify form", "Expected output", null, List.of()));
        assertThatThrownBy(() -> board.claim(project.id(), task.id(), "outside-claim", rightActor))
            .isInstanceOf(KernelProblem.class);
        assertThat(board.claim(project.id(), task.id(), "left-claim", leftReviewer).assigneeAgentId())
            .isEqualTo(leftReviewer);
        assertThatThrownBy(() -> routing.ask(project.id(), left.entrySessionId(),
            new KernelRouting.Ask("ask-across", rightActor, "Send the other result", List.of())))
            .isInstanceOf(KernelProblem.class);
        var question = routing.ask(project.id(), left.entrySessionId(),
            new KernelRouting.Ask("ask-left", leftReviewer, "Verify retry", List.of()));
        assertThat(question.originAgentId()).isEqualTo(leftAuthor);
        assertThat(routing.reply(project.id(), question.id(),
            new KernelRouting.Reply("left-reply", question.answerSessionId(), "Done")).status()).isEqualTo("answered");
    }

    @Test
    void selectsAtMostOneAcceptedOutcomeFromThePair() throws Exception {
        var original = kernel.getPreset("artel", 1L).configuration();
        var voters = original.agents().stream().map(agent -> new PresetModels.Agent(agent.id(), agent.name(),
            agent.description(), agent.instructions(), agent.route(), agent.skillRefs(), agent.mcpRefs(), List.of("vote"),
            agent.fileRoots(), agent.taskLimit())).toList();
        var team = kernel.createPreset(new PresetModels.Create("Fixture reviewers", null, null,
            new PresetModels.Configuration(original.entryAgentId(), voters, original.links(), original.rules())));
        var choice = new PresetModels.Selection(team.id(), team.version());
        var pair = comparisons.start(project.id(), new Input("review-both", choice, choice, input.scenario(), input.perSide()));
        var workspaces = new RunWorkspace(temp.resolve("comparison-patches"));
        var left = workspaces.prepare(project, kernel.getRun(project.id(), pair.left().runId()));
        var right = workspaces.prepare(project, kernel.getRun(project.id(), pair.right().runId()));
        Files.writeString(left.copy().resolve("form.txt"), "left change\n");
        Files.writeString(right.copy().resolve("other.txt"), "right change\n");
        var first = accept(pair.left(), left);
        var second = accept(pair.right(), right);

        assertThat(acceptance.apply(project.id(), pair.left().runId(),
            new AcceptanceModels.ConfirmApply("apply-left", first.pair(), first.id(), true)).state()).isEqualTo("applied");
        assertThatThrownBy(() -> acceptance.apply(project.id(), pair.right().runId(),
            new AcceptanceModels.ConfirmApply("apply-right", second.pair(), second.id(), true)))
            .isInstanceOf(KernelProblem.class).hasMessage("Accepted patch applied");
        assertThat(repo.resolve("other.txt")).doesNotExist();
    }

    private AcceptanceModels.Round accept(Side side, RunWorkspace.Checkout checkout) throws Exception {
        var attempts = side.graph().agents().stream().map(agent -> agent.path("id").stringValue()).toList();
        var encoded = java.util.Base64.getEncoder().encodeToString(checkout.capturePatch());
        acceptance.publishPatch(project.id(), side.runId(), new AcceptanceModels.PublishPatch("patch-" + side.runId(),
            0L, checkout.base(), checkout.branch(), null, encoded, List.of(attempts.getFirst())));
        var pair = new AcceptanceModels.Pair(1, 1);
        acceptance.recordReport(project.id(), side.runId(), new AcceptanceModels.RecordReport("check-" + side.runId(),
            pair, "form", "browser", "passed", "Verified", "snapshot/browser"));
        var round = acceptance.openRound(project.id(), side.runId(),
            new AcceptanceModels.OpenRound("round-" + side.runId(), pair, attempts, null));
        for (var member : round.reviewers()) {
            acceptance.vote(project.id(), side.runId(), round.id(),
                new AcceptanceModels.CastVote("vote-" + member.sessionId(), member.sessionId(), "approve", "Verified"));
        }
        return round;
    }

    @Test
    void drivesBothScopedTurnsThroughARegisteredControlledGatewayAndReportsMeasurements() {
        var scoped = new KernelStore(data, (target, reference) -> target.id().equals(project.id())
            && "fixture-compare".equals(reference.key()));
        var fixture = scoped.getPreset("artel", 1L).configuration();
        var configured = fixture.agents().stream().map(agent -> new PresetModels.Agent(agent.id(), agent.name(),
            agent.description(), agent.instructions(), new PresetModels.Route("fixture-compare", "scripted", null),
            agent.skillRefs(), agent.mcpRefs(), agent.permissions(), agent.fileRoots(), agent.taskLimit())).toList();
        var team = scoped.createPreset(new PresetModels.Create("Fixture route", null, null,
            new PresetModels.Configuration(fixture.entryAgentId(), configured, fixture.links(), fixture.rules())));
        var choice = new PresetModels.Selection(team.id(), team.version());
        var registered = new java.util.HashSet<BudgetRequirement>();
        var comparison = new ComparisonStore(scoped, acceptance, registered::contains);
        var pair = comparison.start(project.id(), new Input("scripted", choice, choice, input.scenario(), input.perSide()));
        var calls = new ArrayList<String>();
        var turns = new SessionTurns(scoped, request -> {
            assertThat(request.messages()).extracting(dev.graphharness.turn.TurnLoop.Message::text)
                .contains("Public form fixture");
            calls.add(request.scope().runId());
            return new dev.graphharness.turn.TurnLoop.Reply(request.requestId(),
                dev.graphharness.turn.TurnLoop.Message.assistant("Checked", List.of(), null),
                new dev.graphharness.turn.TurnLoop.Telemetry("scripted", null,
                    new dev.graphharness.turn.TurnLoop.Usage(7L, 2L, 3L), List.of()));
        }, List.of(), registered::contains);

        assertThat(turns.execute(project.id(), pair.left().entrySessionId(), new SessionTurns.Input("blocked", "Go")).state())
            .isEqualTo("budget_policy_missing");
        assertThat(calls).isEmpty();

        for (var side : List.of(pair.left(), pair.right())) {
            registered.add(new BudgetRequirement(project.id(), pair.id(), side.runId(), pair.plan().perSide(), pair.plan().total()));
        }
        assertThat(turns.execute(project.id(), pair.left().entrySessionId(), new SessionTurns.Input("left", "Go")).state())
            .isEqualTo("completed");
        var interim = comparison.report(project.id(), pair.id());
        assertThat(interim.left().usage().inputTokens()).isEqualTo(7L);
        assertThat(interim.right().usage().inputTokens()).isNull();
        assertThat(turns.execute(project.id(), pair.right().entrySessionId(), new SessionTurns.Input("right", "Go")).state())
            .isEqualTo("completed");
        assertThat(calls).containsExactly(pair.left().runId(), pair.right().runId());
        var finished = comparison.report(project.id(), pair.id());
        assertThat(finished.left().usage()).isEqualTo(finished.right().usage());
        assertThat(finished.left().usage().models()).containsExactly("scripted");
        assertThat(finished.left().usage().measuredInput()).isEqualTo(1);
        assertThat(finished.left().costMicros()).isNull();
    }

    @Test
    void scopesReadyOffersAndTurnsEvenWhenTheProjectGraphReusesAPinnedAgentId() {
        var pair = comparisons.start(project.id(), input);
        var left = pair.left();
        var graph = left.graph();
        kernel.saveGraph(project.id(), new KernelModels.SaveGraph("reuse-agent", 0L, graph.entryAgentId(),
            graph.agents(), graph.links()));
        var ordinary = kernel.startRun(project.id(), new KernelModels.StartRun("ordinary", "Project baseline",
            List.of(), input.scenario().base()));
        var board = new KernelBoard(kernel);
        String entry = graph.entryAgentId();
        assertThat(board.dispatch(project.id(), entry).sessionId()).isEqualTo(ordinary.entrySessionId());
        assertThat(board.dispatch(project.id(), entry, left.runId()).sessionId()).isEqualTo(left.entrySessionId());
        var lease = board.beginTurn(project.id(), ordinary.entrySessionId(), "ordinary-lease");
        assertThat(board.dispatch(project.id(), entry, left.runId()).kind()).isEqualTo("idle");
        board.finishTurn(project.id(), ordinary.entrySessionId(), "finish-ordinary", lease.leaseId(), "ready");
        assertThat(board.beginTurn(project.id(), left.entrySessionId(), "comparison-lease").status()).isEqualTo("running");
    }

    @Test
    void managedLedgerEnforcesRegisteredPairAndSharesOnlyBilledAmountsWithComparison() throws Exception {
        var pair = comparisons.start(project.id(), input);
        var ledger = new GatewayAccounting(kernel);
        ledger.register(new GatewayAccounting.BudgetPolicy(project.id(), null, 0, 1600L, null));
        ledger.putRoute(new GatewayAccounting.RoutePolicy("provider", "model", java.time.Instant.EPOCH, 600,
            new GatewayAccounting.Tariff("USD", 1_000_000, 500_000, 1_000_000, "test prices")));
        var observed = java.time.Instant.parse("2026-02-01T10:00:00Z");
        var left = accountingCall("left", pair.left());
        var right = accountingCall("right", pair.right());
        assertThatThrownBy(() -> ledger.reserve(left, "left", 200, observed))
            .isInstanceOf(GatewayAccounting.Refusal.class).hasMessage("budget_policy_missing");
        ledger.registerComparison(project.id(), pair.left().runId());
        assertThat(ledger.registered(new BudgetRequirement(project.id(), pair.id(), pair.right().runId(),
            pair.plan().perSide(), pair.plan().total()))).isTrue();
        assertThat(ledger.registered(new BudgetRequirement(project.id(), pair.id(), pair.right().runId(),
            pair.plan().total(), pair.plan().total()))).isFalse();
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> ledger.reserve(left, "left", 200, observed));
            var second = pool.submit(() -> ledger.reserve(right, "right", 200, observed));
            ledger.finish(first.get(), new GatewayAccounting.Measurement("reply", "sent", 600L, 10L, 200L, List.of()));
            ledger.finish(second.get(), new GatewayAccounting.Measurement("reply", "sent", 600L, 10L, 200L, List.of()));
        }
        assertThatThrownBy(() -> ledger.reserve(accountingCall("third", pair.right()), "third", 200, observed))
            .isInstanceOf(GatewayAccounting.Refusal.class).hasMessage("budget_exhausted");
        var report = new ComparisonStore(kernel, acceptance, ledger);
        assertThat(report.report(project.id(), pair.id()).left().costMicros()).isNull();
        var billed = new GatewayAccounting.Charge("USD", java.math.BigDecimal.valueOf(805), "Provider export", "billed");
        assertThat(ledger.reconcile("left", billed)).isEqualTo(ledger.reconcile("left", billed));
        assertThat(report.report(project.id(), pair.id()).left().costMicros()).isEqualTo(805);
        assertThat(report.report(project.id(), pair.id()).right().costMicros()).isNull();
    }

    @Test
    void retainsStrictPhysicalCallCapOnBothSidesAfterRestart() {
        var ledger = new GatewayAccounting(kernel, 10);
        var uncapped = new Input("different-pair", input.left(), input.right(), input.scenario(), new Budget(100_000L, null, null));
        var pair = comparisons.start(project.id(), uncapped);
        ledger.register(new GatewayAccounting.BudgetPolicy(project.id(), null, 0, null, null));
        ledger.putRoute(new GatewayAccounting.RoutePolicy("provider", "model", java.time.Instant.EPOCH, 5, null));
        ledger.registerComparison(project.id(), pair.left().runId());
        var replacement = comparisons.start(project.id(), input);
        assertThatThrownBy(() -> ledger.registerComparison(project.id(), replacement.left().runId()))
            .isInstanceOf(GatewayAccounting.Refusal.class).hasMessage("budget_policy_missing");
        var now = java.time.Instant.now();
        var outside = new GatewayAccounting.Invocation("outside", null, null, null, null, "provider", "model");
        assertThatThrownBy(() -> ledger.reserve(outside, "never-dispatch", 5, now))
            .isInstanceOf(GatewayAccounting.Refusal.class).hasMessage("budget_policy_missing");
        var expired = ledger.reserve(accountingCall("not-sent", pair.left()), "expired", 5, now);
        ledger.finish(expired, new GatewayAccounting.Measurement("deadline_exceeded", "not_sent", null, null, null, List.of()));
        for (int attempt = 0; attempt < 10; attempt++) {
            var reservation = ledger.reserve(accountingCall("left-" + attempt, pair.left()), "payload", 5, now);
            ledger.finish(reservation, new GatewayAccounting.Measurement("reply", "sent", 3L, 0L, 2L, List.of()));
        }
        assertThatThrownBy(() -> ledger.reserve(accountingCall("left-11", pair.left()), "payload", 5, now))
            .isInstanceOf(GatewayAccounting.Refusal.class).hasMessage("budget_exhausted");
        for (int attempt = 0; attempt < 10; attempt++) {
            var reservation = ledger.reserve(accountingCall("right-" + attempt, pair.right()), "payload", 5, now);
            ledger.finish(reservation, new GatewayAccounting.Measurement("reply", "sent", 3L, 0L, 2L, List.of()));
        }
        var restarted = new GatewayAccounting(new KernelStore(data));
        assertThatThrownBy(() -> restarted.reserve(accountingCall("pair-21", pair.right()), "payload", 5, now))
            .isInstanceOf(GatewayAccounting.Refusal.class).hasMessage("budget_exhausted");
        assertThat(restarted.entries().stream().filter(entry -> "sent".equals(entry.measurement().dispatch())).count()).isEqualTo(20);
    }

    private GatewayAccounting.Invocation accountingCall(String id, Side side) {
        return new GatewayAccounting.Invocation(id, project.id(), side.runId(), side.graph().entryAgentId(),
            side.entrySessionId(), "provider", "model");
    }

    @Test
    void previewDoesNotStartRunsAndRejectsAnOverflowingLimit() {
        var invalid = new Input("invalid", input.left(), input.right(), input.scenario(),
            new Budget(Long.MAX_VALUE, null, null));
        assertThatThrownBy(() -> comparisons.preview(project.id(), invalid))
            .isInstanceOf(KernelProblem.class);
        assertThat(kernel.snapshot(project.id()).runs()).isEmpty();
    }

    private String git(String... args) throws Exception {
        var command = new ArrayList<>(List.of("git", "-C", repo.toString()));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String diagnostic = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).withFailMessage(diagnostic).isZero();
        return output;
    }
}
