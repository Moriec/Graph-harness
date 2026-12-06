package dev.graphharness.kernel;

import static dev.graphharness.kernel.AcceptanceModels.*;
import static dev.graphharness.turn.TurnLoop.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@EnabledIfEnvironmentVariable(named = "HARNESS_GH16_TEST", matches = "1")
class DoubleSubmitScenarioTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String ANSWER = "The delayed form must retain the user's input after an error.";
    @TempDir Path temp;

    @ParameterizedTest
    @ValueSource(strings = {"artel", "specialists"})
    void runsTheFormThroughPatchedVersionsAndReview(String presetId) throws Exception {
        Path fixture = Path.of("..", "fixtures", "double-submit").toAbsolutePath().normalize();
        Path repo = createRepo(fixture, "project").toRealPath();
        Path database = temp.resolve("kernel.sqlite");
        var kernel = kernel(database, repo);
        var project = kernel.openProject(repo.toString());
        String id = project.id();
        boolean specialists = "specialists".equals(presetId);
        String writer = specialists ? "developer" : "agent-a";
        String tester = specialists ? "tester" : "agent-b";

        var selection = new PresetModels.Selection(presetId, 1L);
        var preview = kernel.previewPreset(id, selection);
        var applied = kernel.applyPreset(id, new PresetModels.Apply("preset", selection, preview.before().revision(), true));
        var configured = applied.agents().stream().map(agent -> configured(agent, writer)).toList();
        var graph = kernel.saveGraph(id, new KernelModels.SaveGraph("configure", applied.revision(), applied.entryAgentId(),
            configured, applied.links()));
        var run = kernel.startRun(id, new KernelModels.StartRun("run", "Fix duplicate form submission",
            List.of("Single POST while pending and a successful retry after error"), null));
        assertThat(run.presetAtStart().selection()).isEqualTo(selection);
        var workspace = new RunWorkspace(temp.resolve("service"));
        var turns = turns(kernel, workspace);
        var board = new KernelBoard(kernel);
        var routing = new KernelRouting(kernel, board);

        var entry = turns.execute(id, run.entrySessionId(), new SessionTurns.Input("entry", "List available peers"));
        assertThat(entry.state()).isEqualTo("completed");
        String authorSession = run.entrySessionId();
        if (specialists) {
            assertThat(entry.text()).contains(writer);
            var moved = routing.handoff(id, run.id(),
                new KernelRouting.Handoff("handoff", authorSession, writer, "Assign implementation"));
            assertThat(moved.agentId()).isEqualTo(writer);
            authorSession = moved.sessionId();
        }
        var peers = turns.execute(id, authorSession, new SessionTurns.Input("peers", "Find a tester before writing"));
        assertThat(peers.state()).isEqualTo("completed");
        assertThat(peers.text()).contains(tester);

        var task = board.openTask(id, run.id(), new KernelBoard.NewTask("task", authorSession, "Check the form",
            "Reproducible browser output", specialists ? tester : null, List.of()));
        var claimed = board.claim(id, task.id(), "claim", tester);
        assertThat(claimed.assigneeAgentId()).isEqualTo(tester);

        var question = routing.ask(id, authorSession, new KernelRouting.Ask("ask", tester, "What should retry preserve?", List.of()));
        var revoked = graph.links().stream()
            .filter(link -> !(writer.equals(link.path("fromAgentId").stringValue()) && tester.equals(link.path("toAgentId").stringValue())))
            .toList();
        var changed = kernel.saveGraph(id, new KernelModels.SaveGraph("revoke", graph.revision(), graph.entryAgentId(),
            graph.agents(), revoked));
        assertThat(routing.question(id, question.id()).status()).isEqualTo("blocked");

        kernel = kernel(database, repo);
        board = new KernelBoard(kernel);
        routing = new KernelRouting(kernel, board);
        turns = turns(kernel, workspace);
        assertThat(routing.question(id, question.id()).originSessionId()).isEqualTo(authorSession);
        kernel.saveGraph(id, new KernelModels.SaveGraph("restore", changed.revision(), graph.entryAgentId(), graph.agents(),
            graph.links()));
        var answered = routing.reply(id, question.id(), new KernelRouting.Reply("answer", question.answerSessionId(), ANSWER));
        assertThat(answered.status()).isEqualTo("answered");
        var resumed = turns.execute(id, authorSession, new SessionTurns.Input("resume", "Continue this same session"));
        assertThat(resumed.state()).isEqualTo("completed");
        assertThat(resumed.text()).contains(ANSWER);

        var acceptance = new AcceptanceStore(kernel);
        var criteria = acceptance.setCriteria(id, run.id(), new SetCriteria("criteria", 0L,
            List.of(new Criterion("form", "Single requests, pending indicator and successful error retry", "Chromium form checks"))));
        var checkout = workspace.prepare(project, run);
        var firstTurn = turns.execute(id, authorSession, new SessionTurns.Input("first-edit", "Prepare the incomplete candidate"));
        assertThat(firstTurn.state()).isEqualTo("completed");
        var first = publish(acceptance, id, run.id(), checkout, writer, 0);
        var firstPair = new Pair(first.version(), criteria.version());
        var failed = browser(fixture, first);
        assertThat(failed.status()).isEqualTo(1);
        assertThat(failed.output()).contains("2 !== 1", "double Enter");
        assertThat(acceptance.recordReport(id, run.id(), new RecordReport("check-bad", firstPair, "form", "chromium-v1",
            "failed", "Double Enter produced two POST requests", presetId + "/chromium-v1.txt")).admission())
            .isEqualTo("changes_required");
        assertThatThrownBy(() -> acceptance.openRound(id, run.id(), new OpenRound("denied", firstPair,
            List.of(writer, tester), null))).isInstanceOf(KernelProblem.class);

        var secondTurn = turns.execute(id, authorSession, new SessionTurns.Input("second-edit", "Prepare the fixed candidate"));
        assertThat(secondTurn.state()).isEqualTo("completed");
        var second = publish(acceptance, id, run.id(), checkout, writer, 1);
        var secondPair = new Pair(second.version(), criteria.version());
        var passed = browser(fixture, second);
        assertThat(passed.status()).withFailMessage(passed.output()).isZero();
        assertThat(passed.output()).contains("pass 5");
        board.complete(id, task.id(), "checked", claimed.sessionId(), "Chromium checks passed");
        assertThat(acceptance.recordReport(id, run.id(), new RecordReport("check-ok", secondPair, "form", "chromium-v2",
            "passed", "Enter, click, pending indicator and retry passed", presetId + "/chromium-v2.txt")).admission())
            .isEqualTo("admitted");
        var reviewers = specialists ? List.of(writer, tester, "designer") : List.of(writer, tester);
        var round = acceptance.openRound(id, run.id(), new OpenRound("round", secondPair, reviewers, null));
        assertThat(round.reviewers()).extracting(Reviewer::sessionId).doesNotContain(authorSession, claimed.sessionId());
        var counted = round;
        for (var member : round.reviewers()) {
            String decision = "designer".equals(member.agentId()) ? "return" : "approve";
            counted = acceptance.vote(id, run.id(), round.id(), new CastVote("vote-" + member.agentId(),
                member.sessionId(), decision, "Observed browser result"));
        }
        assertThat(counted.state()).isEqualTo("accepted");
        assertThat(counted.votes()).filteredOn(vote -> vote.author() && "approve".equals(vote.decision())).hasSize(1);
        assertThat(counted.votes()).filteredOn(vote -> !vote.author() && "approve".equals(vote.decision())).hasSize(1);
        assertThat(Files.readString(repo.resolve("index.html"))).doesNotContain("submitting = true");
        assertThat(acceptance.apply(id, run.id(), new ConfirmApply("owner", secondPair, round.id(), true)).state())
            .isEqualTo("applied");
        assertThat(Files.readString(repo.resolve("index.html"))).contains("submitting = true");
        assertThat(run.gitBase()).isEqualTo(command(repo, Map.of(), "git", "rev-parse", "HEAD").output().strip());

        var events = kernel.events(id, null).events();
        assertThat(events).extracting(KernelModels.Event::type).contains("task.claimed", "question.blocked",
            "question.unblocked", "question.answered", "acceptance.patch_published", "acceptance.apply_finished");
        var history = turns.history(id, authorSession);
        assertThat(history).filteredOn(message -> "tool".equals(message.role()))
            .anyMatch(message -> message.content().contains("contextId"))
            .anyMatch(message -> message.content().contains("\"updated\":true"));
        saveEvidence(presetId, acceptance.snapshot(id, run.id()), events, history, first, failed, second, passed);
    }

    @Test
    void comparesTwoPresetVersionsOnTheSameFormThroughRegisteredControlledLimits() throws Exception {
        Path fixture = Path.of("..", "fixtures", "double-submit").toAbsolutePath().normalize();
        Path repo = createRepo(fixture, "comparison-project").toRealPath();
        var kernel = kernel(temp.resolve("comparison.sqlite"), repo);
        var project = kernel.openProject(repo.toString());
        String id = project.id();
        var artel = configuredPreset(kernel, "artel", "agent-a");
        var specialists = configuredPreset(kernel, "specialists", "developer");
        var acceptance = new AcceptanceStore(kernel);
        var registered = new java.util.HashSet<ComparisonModels.BudgetRequirement>();
        var comparison = new ComparisonStore(kernel, acceptance, registered::contains);
        String gitBase = command(repo, Map.of(), "git", "rev-parse", "HEAD").output().strip();
        var scenario = new ComparisonModels.Scenario("Fix duplicate form submission", gitBase, List.of(
            new Criterion("form", "Single requests and successful retry", "Chromium form checks")),
            "gh16-form-v1", List.of("Inspect index.html and keep its existing labels."));
        var request = new ComparisonModels.Input("compare", artel, specialists, scenario,
            new ComparisonModels.Budget(2048L, null, null));
        assertThat(comparison.preview(id, request).total().tokens()).isEqualTo(4096);
        var pair = comparison.start(id, request);
        var workspace = new RunWorkspace(temp.resolve("comparison-copies"));
        for (var side : List.of(pair.left(), pair.right())) {
            registered.add(new ComparisonModels.BudgetRequirement(id, pair.id(), side.runId(),
                pair.plan().perSide(), pair.plan().total()));
        }
        var totals = new java.util.HashMap<String, Long>();
        var turns = new SessionTurns(kernel, input -> {
            assertThat(input.messages()).extracting(Message::text)
                .contains("Inspect index.html and keep its existing labels.");
            long used = totals.getOrDefault(input.scope().runId(), 0L);
            if (used + 34 > pair.plan().perSide().tokens()
                    || totals.values().stream().mapToLong(Long::longValue).sum() + 34 > pair.plan().total().tokens()) {
                throw new GatewayFailure("budget_exhausted", "not_sent", Telemetry.unknown());
            }
            totals.put(input.scope().runId(), used + 34);
            var reply = complete(input);
            return new dev.graphharness.turn.TurnLoop.Reply(reply.requestId(), reply.message(),
                new Telemetry("scripted", null, new Usage(30L, 10L, 4L), List.of()));
        }, List.of(new ProjectFileTools(workspace, kernel)), registered::contains);

        var leftRun = kernel.getRun(id, pair.left().runId());
        var left = workspace.prepare(project, leftRun);
        var leftTurn = turns.execute(id, leftRun.entrySessionId(), new SessionTurns.Input("left-edit", "Prepare the incomplete candidate"));
        assertThat(leftTurn.state()).isEqualTo("completed");
        var incomplete = publish(acceptance, id, leftRun.id(), left, leftRun.responsibleAgentId(), 0);
        var failed = browser(fixture, incomplete, "left-check");
        assertThat(failed.status()).isEqualTo(1);
        assertThat(failed.output()).contains("2 !== 1");
        acceptance.recordReport(id, leftRun.id(), new RecordReport("left-result",
            new Pair(incomplete.version(), 1), "form", "left", "failed", "Observed two POSTs", "comparison-left.txt"));
        var partial = comparison.report(id, pair.id());
        assertThat(partial.left().observations().getFirst().status()).isEqualTo("failed");
        assertThat(partial.right().observations().getFirst().status()).isEqualTo("pending");
        assertThat(partial.right().usage().inputTokens()).isNull();

        var rightRun = kernel.getRun(id, pair.right().runId());
        var right = workspace.prepare(project, rightRun);
        var developer = pair.right().graph().agents().stream().map(agent -> agent.path("id").stringValue())
            .filter(agent -> agent.endsWith("/developer")).findFirst().orElseThrow();
        var rightSession = kernel.openRunSession(id, rightRun.id(), new KernelModels.OpenSession("right-developer", developer));
        assertThat(turns.execute(id, rightSession.id(), new SessionTurns.Input("right-incomplete", "Prepare the incomplete candidate"))
            .state()).isEqualTo("completed");
        assertThat(turns.execute(id, rightSession.id(), new SessionTurns.Input("right-fixed", "Prepare the fixed candidate"))
            .state()).isEqualTo("completed");
        var fixed = publish(acceptance, id, rightRun.id(), right, developer, 0);
        var passed = browser(fixture, fixed, "right-check");
        assertThat(passed.status()).withFailMessage(passed.output()).isZero();
        acceptance.recordReport(id, rightRun.id(), new RecordReport("right-result",
            new Pair(fixed.version(), 1), "form", "right", "passed", "All browser checks passed", "comparison-right.txt"));

        var completed = comparison.report(id, pair.id());
        assertThat(completed.right().observations().getFirst().status()).isEqualTo("passed");
        assertThat(completed.left().usage().models()).containsExactly("scripted");
        assertThat(completed.right().usage().models()).containsExactly("scripted");
        assertThat(completed.left().usage().inputTokens() + completed.right().usage().inputTokens()
            + completed.left().usage().outputTokens() + completed.right().usage().outputTokens())
            .isLessThanOrEqualTo(pair.plan().total().tokens());
        assertThat(Files.readString(left.copy().resolve("index.html"))).doesNotContain("submitting = true");
        assertThat(Files.readString(repo.resolve("index.html"))).doesNotContain("submitting = true");

        String artifacts = System.getenv("HARNESS_GH16_ARTIFACTS");
        if (artifacts != null && !artifacts.isBlank()) {
            var directory = Files.createDirectories(Path.of(artifacts).resolve("comparison"));
            Files.writeString(directory.resolve("comparison.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(completed));
            Files.writeString(directory.resolve("comparison-left.txt"), failed.output());
            Files.writeString(directory.resolve("comparison-right.txt"), passed.output());
            Files.writeString(directory.resolve("left.diff"), incomplete.diff());
            Files.writeString(directory.resolve("right.diff"), fixed.diff());
        }
    }

    private static PresetModels.Selection configuredPreset(KernelStore kernel, String presetId, String author) {
        var original = kernel.getPreset(presetId, 1L);
        var config = original.configuration();
        var graph = KernelStore.graphFromPreset(original, 0);
        var restricted = new KernelModels.Graph(graph.revision(), graph.entryAgentId(),
            graph.agents().stream().map(agent -> configured(agent, author)).toList(), graph.links(), config.rules(),
            graph.sourcePreset());
        var derived = kernel.createPreset(new PresetModels.Create("Fixture " + original.name(), null, null,
            PresetLibrary.fromGraph(restricted)));
        return new PresetModels.Selection(derived.id(), derived.version());
    }

    private static KernelStore kernel(Path db, Path repo) {
        return new KernelStore(db, (project, reference) -> Path.of(project.directory()).equals(repo)
            && "connection".equals(reference.type()) && "controlled-gh16".equals(reference.key()));
    }

    private static JsonNode configured(JsonNode node, String writer) {
        var agent = ((ObjectNode) node).deepCopy();
        agent.putObject("route").put("connectionId", "controlled-gh16").put("model", "scripted");
        var grants = agent.putArray("permissions").add("list_peers").add("vote");
        if (writer.equals(agent.path("id").stringValue())) {
            grants.add("file_read").add("file_edit");
            agent.putArray("fileRoots").add(".");
        }
        return agent;
    }

    private static SessionTurns turns(KernelStore kernel, RunWorkspace workspace) {
        return new SessionTurns(kernel, DoubleSubmitScenarioTest::complete, List.of(new ProjectFileTools(workspace, kernel)));
    }

    private static dev.graphharness.turn.TurnLoop.Reply complete(Request request) {
        var messages = request.messages();
        var latestPrompt = messages.reversed().stream().filter(message -> "user".equals(message.role()))
            .map(Message::text).findFirst().orElseThrow();
        var last = messages.getLast();
        Message next;
        boolean edit = latestPrompt.startsWith("Prepare");
        if ("tool".equals(last.role()) && edit
                && messages.get(messages.size() - 2).toolCalls().getFirst().name().equals("file_read")) {
            var file = JSON.readTree(last.content());
            String before = file.path("text").stringValue();
            String after = latestPrompt.contains("incomplete")
                ? before.replace("status.textContent = '';", "status.textContent = 'Submitting…';")
                : fixed(before);
            assertThat(after).isNotEqualTo(before);
            next = call("file_edit", Map.of("path", "index.html", "before", before, "after", after,
                "contextId", file.path("contextId").stringValue()));
        } else if ("tool".equals(last.role())) {
            next = Message.assistant(last.content(), List.of(), null);
        } else if (edit) {
            next = call("file_read", Map.of("path", "index.html"));
        } else if (latestPrompt.startsWith("Continue")) {
            boolean found = messages.stream().anyMatch(message -> ANSWER.equals(message.text()));
            next = Message.assistant(found ? ANSWER : "Missing prior question reply", List.of(), null);
        } else {
            next = call("list_peers", Map.of());
        }
        return new dev.graphharness.turn.TurnLoop.Reply(request.requestId(), next,
            new Telemetry("scripted", null, new Usage(null, null, null), List.of()));
    }

    private static Message call(String name, Map<String, Object> args) {
        return Message.assistant("", List.of(new Call(UUID.randomUUID().toString(), name, args)), null);
    }

    private static String fixed(String text) {
        return text.replace("    form.addEventListener", "    let submitting = false;\n\n    form.addEventListener")
            .replace("      status.textContent = 'Submitting…';",
                "      if (submitting) return;\n      submitting = true;\n      status.textContent = 'Submitting…';")
            .replace("        status.textContent = 'Submission failed. Try again.';\n      }",
                "        status.textContent = 'Submission failed. Try again.';\n      } finally {\n        submitting = false;\n      }");
    }

    private static Patch publish(AcceptanceStore acceptance, String projectId, String runId, RunWorkspace.Checkout checkout,
                                 String writer, long expected) throws Exception {
        var encoded = java.util.Base64.getEncoder().encodeToString(checkout.capturePatch());
        return acceptance.publishPatch(projectId, runId, new PublishPatch("patch-" + runId + "-" + expected, expected, checkout.base(),
            checkout.branch(), null, encoded, List.of(writer)));
    }

    private Path createRepo(Path fixture, String name) throws Exception {
        var directory = temp.resolve(name);
        var result = command(fixture, Map.of(), "node", "create-repo.mjs", directory.toString());
        assertThat(result.status()).withFailMessage(result.output()).isZero();
        return directory;
    }

    private CommandResult browser(Path fixture, Patch patch) throws Exception {
        return browser(fixture, patch, "check-" + patch.version());
    }

    private CommandResult browser(Path fixture, Patch patch, String name) throws Exception {
        var candidate = createRepo(fixture, name);
        assertThat(command(candidate, Map.of(), "git", "rev-parse", "HEAD").output().strip()).isEqualTo(patch.base());
        var diff = temp.resolve("patch-" + patch.version() + ".diff");
        Files.writeString(diff, patch.diff());
        var installed = command(candidate, Map.of(), "git", "apply", "--", diff.toString());
        assertThat(installed.status()).withFailMessage(installed.output()).isZero();
        return command(fixture, Map.of("FORM_REPO", candidate.toString()), "npm", "test");
    }

    private CommandResult command(Path cwd, Map<String, String> environment, String... args) throws Exception {
        var log = Files.createTempFile(temp, "command-", ".log");
        var builder = new ProcessBuilder(args).directory(cwd.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().remove("FORM_EXPECT_V1");
        builder.environment().putAll(environment);
        var process = builder.start();
        try {
            assertThat(process.waitFor(60, TimeUnit.SECONDS)).withFailMessage(String.join(" ", args)).isTrue();
            return new CommandResult(process.exitValue(), Files.readString(log, StandardCharsets.UTF_8));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static void saveEvidence(String preset, Snapshot snapshot, List<KernelModels.Event> events,
                                     List<Message> history, Patch first, CommandResult failed, Patch second, CommandResult passed) throws Exception {
        String destination = System.getenv("HARNESS_GH16_ARTIFACTS");
        if (destination == null || destination.isBlank()) {
            return;
        }
        var directory = Files.createDirectories(Path.of(destination).resolve(preset));
        Files.writeString(directory.resolve("acceptance.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(snapshot));
        Files.writeString(directory.resolve("events.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(events));
        Files.writeString(directory.resolve("author-session.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(history));
        Files.writeString(directory.resolve("v1.diff"), first.diff());
        Files.writeString(directory.resolve("v2.diff"), second.diff());
        Files.writeString(directory.resolve("chromium-v1.txt"), failed.output());
        Files.writeString(directory.resolve("chromium-v2.txt"), passed.output());
    }

    private record CommandResult(int status, String output) {}
}
