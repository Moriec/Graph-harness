package dev.graphharness.llm;

import static dev.graphharness.kernel.ComparisonModels.*;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import dev.graphharness.kernel.AcceptanceModels;
import dev.graphharness.kernel.AcceptanceStore;
import dev.graphharness.kernel.ComparisonStore;
import dev.graphharness.kernel.GatewayAccounting;
import dev.graphharness.kernel.KernelStore;
import dev.graphharness.kernel.PresetModels.Selection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class ComparisonGatewayWireTest {
    @TempDir Path temp;

    @Test
    void admitsTenPhysicalRequestsPerSideAndRejectsAnEleventhWithoutWireTraffic() throws Exception {
        Path repo = Files.createDirectory(temp.resolve("repo"));
        runGit(repo, "init", "--quiet", "--initial-branch=main");
        runGit(repo, "-c", "user.name=Tests", "-c", "user.email=test@example.invalid", "-c", "commit.gpgsign=false",
            "commit", "--allow-empty", "--quiet", "-m", "feat: base");
        String base = runGit(repo, "rev-parse", "HEAD");
        var store = new KernelStore(temp.resolve("kernel.sqlite"));
        var ledger = new GatewayAccounting(store, 10);
        var project = store.openProject(repo.toString());
        var comparisons = new ComparisonStore(store, new AcceptanceStore(store));
        var selection = new Input("create", new Selection("artel", 1L), new Selection("specialists", 1L),
            new Scenario("Check the form", base, List.of(new AcceptanceModels.Criterion("result", "One POST", "Browser")),
                "double-submit-v1", List.of("Controlled fixture")), new Budget(1_000L, null, null));
        var comparison = comparisons.start(project.id(), selection);
        ledger.register(new GatewayAccounting.BudgetPolicy(project.id(), null, 0, null, null));
        ledger.putRoute(new GatewayAccounting.RoutePolicy("fixture-provider", "fixture-model", Instant.EPOCH, 10, null));
        ledger.registerComparison(project.id(), comparison.left().runId());
        var initial = ledger.comparisonCallBudget(project.id(), comparison.left().runId());
        assertEquals(10, initial.callsPerSide());
        assertEquals(20, initial.totalCalls());
        assertEquals(0, initial.attemptsUsed());

        var received = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            if (!"0".equals(exchange.getRequestHeaders().getFirst("x-litellm-num-retries"))) {
                exchange.sendResponseHeaders(400, -1);
                exchange.close();
                return;
            }
            received.incrementAndGet();
            var response = """
                {"id":"physical","model":"fixture-model","choices":[{"message":{"role":"assistant","content":"Observed"}}],
                 "usage":{"prompt_tokens":1,"prompt_tokens_details":{"cached_tokens":0},"completion_tokens":1}}
                """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        var client = new LiteLlmClient(ledger);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var endpoint = new ManagedLiteLlm.Endpoint(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/"), "not-a-real-key");
            var limits = new LiteLlmClient.Limits(5, null, Instant.now().plusSeconds(20));
            var replies = new ArrayList<java.util.concurrent.Future<String>>();
            for (var side : List.of(comparison.left(), comparison.right())) {
                for (int attempt = 0; attempt < 11; attempt++) {
                    String id = side.runId() + "-" + attempt;
                    replies.add(pool.submit(() -> tryComplete(client, endpoint, limits, invocation(id, project.id(), side))));
                }
            }
            var status = new ArrayList<String>();
            for (var reply : replies) status.add(reply.get());
            assertEquals(2, status.stream().filter("budget_exhausted"::equals).count());
            assertEquals(20, status.stream().filter("Observed"::equals).count());
            assertEquals(20, received.get());
            assertEquals(20, ledger.comparisonCallBudget(project.id(), comparison.right().runId()).attemptsUsed());
            assertEquals("budget_policy_missing", tryComplete(client, endpoint, limits,
                new LiteLlmClient.Invocation("outside", null, null, null, null, "fixture-provider", "fixture-model")));
            assertEquals(20, received.get());
        } finally {
            client.close();
            server.stop(0);
        }
    }

    private static String tryComplete(LiteLlmClient client, ManagedLiteLlm.Endpoint endpoint,
                                      LiteLlmClient.Limits limits, LiteLlmClient.Invocation scope) {
        try {
            var messages = new JsonMapper().createArrayNode();
            messages.addObject().put("role", "user").put("content", "Controlled fixture");
            return client.complete(endpoint, "fixture-alias", messages, null, null, limits, scope).text();
        } catch (LlmProblem refusal) {
            return refusal.code();
        }
    }

    private static LiteLlmClient.Invocation invocation(String id, String projectId, Side side) {
        return new LiteLlmClient.Invocation(id, projectId, side.runId(), side.graph().entryAgentId(), side.entrySessionId(),
            "fixture-provider", "fixture-model");
    }

    private static String runGit(Path directory, String... args) throws Exception {
        var command = new ArrayList<>(List.of("git", "-C", directory.toString()));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        var text = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), text);
        return text.strip();
    }
}
