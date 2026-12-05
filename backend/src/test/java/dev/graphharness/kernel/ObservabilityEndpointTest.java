package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.graphharness.turn.TurnLoop;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class ObservabilityEndpointTest {
    @TempDir Path temp;

    @Test
    void correlatesNestedToolAndProviderCallsAndJoinsPricingWithoutCountingTwice() throws Exception {
        var repository = Files.createDirectory(temp.resolve("repo"));
        git(repository, "init", "-q");
        git(repository, "-c", "user.name=Tests", "-c", "user.email=tests@example.invalid",
            "commit", "--allow-empty", "-qm", "Fixture");
        var data = temp.resolve("kernel.sqlite");
        var store = new KernelStore(data);
        var project = store.openProject(repository.toString());
        var json = new JsonMapper();
        var agent = json.createObjectNode().put("id", "entry").put("name", "Fixture");
        agent.putObject("route").put("connectionId", "fixture").put("model", "demo");
        agent.putArray("permissions").add("read_goal");
        store.saveGraph(project.id(), new KernelModels.SaveGraph("graph", 0L, "entry", List.of(agent), List.of()));
        var run = store.startRun(project.id(), new KernelModels.StartRun("run", "Goal", List.of(), null));

        var gateway = new DemoTurnGateway();
        var outcome = new SessionTurns(store, request -> {
            var reply = gateway.complete(request);
            boolean afterTool = "tool".equals(request.messages().getLast().role());
            return new TurnLoop.Reply(reply.requestId(), reply.message(), new TurnLoop.Telemetry(
                "demo", "provider-request", afterTool ? new TurnLoop.Usage(900L, 0L, 10L)
                    : new TurnLoop.Usage(100L, 20L, 5L), List.of()));
        }).execute(project.id(), run.entrySessionId(), new SessionTurns.Input("turn", "Fixture prompt must not be a span"));

        var reopened = new ObservabilityEndpoint(new KernelStore(data), "");
        var traces = reopened.traces(project.id(), run.id());
        assertThat(traces).singleElement().satisfies(trace -> {
            assertThat(trace.state()).isEqualTo("completed");
            assertThat(trace.context().runId()).isEqualTo(run.id());
            assertThat(trace.spans()).extracting(TurnObservationStore.Span::kind).containsExactly("gateway", "tool", "gateway");
            assertThat(trace.spans().get(1).parentId()).isEqualTo(trace.spans().getFirst().id());
        });
        assertThat(json.writeValueAsString(traces)).doesNotContain("Fixture prompt must not be a span");
        assertThatThrownBy(() -> reopened.traces("different-project", run.id())).isInstanceOf(KernelProblem.class);

        store.database().write(connection -> {
            var event = json.createObjectNode().put("runId", run.id());
            var report = event.putObject("result").putObject("report");
            report.put("checkId", "browser-check").put("criterionId", "single-submit").put("status", "passed");
            report.put("observation", "Raw tool result is not trace metadata");
            report.putObject("pair").put("patchVersion", 2).put("criteriaVersion", 1);
            KernelStore.appendEvent(connection, project.id(), "acceptance.check_recorded", event);
            return null;
        });
        assertThat(reopened.checks(project.id(), run.id())).singleElement().satisfies(check -> {
            assertThat(check.checkId()).isEqualTo("browser-check");
            assertThat(check.patchVersion()).isEqualTo(2);
            assertThat(check.state()).isEqualTo("passed");
        });

        var calls = List.of(
            new UsageObservability.CallUsage(outcome.trace().getFirst().requestId().toString(), null, null,
                "fixture", "demo", Instant.now(), null, null, null,
                new UsageObservability.Charge("USD", new BigDecimal("0.02"), "fixture estimate")),
            new UsageObservability.CallUsage(UUID.randomUUID().toString(), project.id(), run.id(),
                "fixture", "demo", Instant.now(), null, null, null, null));
        var metadata = temp.resolve("gateway-report.json");
        Files.writeString(metadata, json.writeValueAsString(new ObservabilityEndpoint.GatewayReport(
            "Managed metadata fixture", calls, List.of(), List.of())));
        var result = new ObservabilityEndpoint(new KernelStore(data), metadata.toString())
            .summary(project.id(), "fixture", run.id(), null, null);

        assertThat(result.gatewaySource()).isEqualTo("Managed metadata fixture");
        assertThat(result.summary().calls()).isEqualTo(3);
        assertThat(result.summary().cache().percentage()).isEqualByComparingTo("2");
        assertThat(result.summary().cache().measured()).isEqualTo(2);
        assertThat(result.summary().money()).singleElement().satisfies(amount ->
            assertThat(amount.amount()).isEqualByComparingTo("0.02"));
        assertThat(result.summary().unknownPrices()).isEqualTo(2);
    }

    @Test
    void rejectsRescopingAnObservedCallAndExcludesConflictingReportDuplicates() throws Exception {
        var kernel = new KernelStore(temp.resolve("kernel.sqlite"));
        var project = kernel.openPersonal();
        var graph = kernel.snapshot(project.id()).graph();
        var json = new JsonMapper();
        var agent = json.createObjectNode().put("id", graph.entryAgentId()).put("name", "Fixture");
        agent.putObject("route").put("connectionId", "known-connection").put("model", "controlled");
        kernel.saveGraph(project.id(), new KernelModels.SaveGraph("graph", graph.revision(), graph.entryAgentId(),
            List.of(agent), List.of()));
        var turn = new SessionTurns(kernel, request -> new TurnLoop.Reply(request.requestId(),
            TurnLoop.Message.assistant("Reply", List.of(), null),
            new TurnLoop.Telemetry("controlled", null, new TurnLoop.Usage(10L, 0L, 2L), List.of())))
            .execute(project.id(), project.personalSessionId(), new SessionTurns.Input("probe", "Observe"));
        var id = turn.trace().getFirst().requestId().toString();
        var another = UUID.randomUUID().toString();
        var charge = new UsageObservability.Charge("USD", BigDecimal.ONE, "Fixture");
        var observed = Instant.parse("2026-12-05T20:00:00Z");
        var report = new ObservabilityEndpoint.GatewayReport("Conflicting fixture", List.of(
            new UsageObservability.CallUsage(id, "foreign-project", "foreign-run", "other-connection",
                "controlled", observed, 100L, 100L, 0L, charge),
            new UsageObservability.CallUsage(another, "foreign-project", "foreign-run", "other-connection",
                "controlled", observed, 5L, 5L, 2L, null),
            new UsageObservability.CallUsage(another, project.id(), "another-run", "known-connection",
                "controlled", observed, 7L, 1L, 2L, charge)), List.of(), List.of());
        var path = temp.resolve("report.json");
        Files.writeString(path, json.writeValueAsString(report));
        var endpoint = new ObservabilityEndpoint(kernel, path.toString());

        var own = endpoint.summary(project.id(), null, null, null, null);
        assertThat(own.connections()).containsExactly("known-connection");
        assertThat(own.summary().calls()).isEqualTo(1);
        assertThat(own.summary().money()).isEmpty();
        assertThat(own.summary().cache().percentage()).isEqualByComparingTo("0");
        var foreign = endpoint.summary("foreign-project", null, null, null, null);
        assertThat(foreign.connections()).isEmpty();
        assertThat(foreign.summary().calls()).isZero();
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
