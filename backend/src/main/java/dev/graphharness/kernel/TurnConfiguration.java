package dev.graphharness.kernel;

import dev.graphharness.llm.ProviderTurnGateway;
import dev.graphharness.turn.HttpTurnGateway;
import dev.graphharness.turn.TurnLoop.*;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;

@Configuration(proxyBeanMethods = false)
class TurnConfiguration {
    static final class ConfiguredGateway implements Gateway, AutoCloseable {
        private final HttpTurnGateway http;
        private final DemoTurnGateway fixture;
        private final ProviderTurnGateway managed;
        private final KernelStore store;

        ConfiguredGateway(String url, String token, boolean demo, ProviderTurnGateway managed, KernelStore store) {
            this.managed = managed;
            this.store = store;
            http = url.isBlank() ? null : new HttpTurnGateway(URI.create(url), token);
            fixture = demo ? new DemoTurnGateway() : null;
        }

        public Reply complete(Request request) {
            if (fixture != null && "fixture".equals(request.route().connectionId())) {
                if (store.comparisonBudget(request.scope().projectId(), request.scope().runId()) != null) {
                    throw new GatewayFailure("budget_policy_missing", "not_sent", Telemetry.unknown());
                }
                return fixture.complete(request);
            }
            return http == null ? managed.complete(request) : http.complete(request);
        }

        public void close() {
            if (http != null) http.close();
        }
    }

    @Bean
    McpTools mcpTools(@Value("${HARNESS_MCP_CONFIG_FILE:}") String file, ObjectProvider<KernelStore> store) {
        return new McpTools(new ProjectMcpRegistry(file.isBlank() ? null : Path.of(file),
                () -> store.getObject().database()));
    }

    @Bean
    ConfiguredGateway gateway(ProviderTurnGateway managed, KernelStore store,
            @Value("${HARNESS_TURN_GATEWAY_URL:}") String url,
            @Value("${HARNESS_TURN_GATEWAY_TOKEN:}") String token,
            @Value("${harness.api.token}") String ownerToken,
            @Value("${HARNESS_DEMO_TURNS:false}") boolean demo) {
        if (!url.isBlank() && token.equals(ownerToken))
            throw new IllegalArgumentException("Dedicated gateway token required");
        return new ConfiguredGateway(url, token, demo, managed, store);
    }

    @Bean
    RunWorkspace workspaces(
            @Value("${HARNESS_KERNEL_DB_FILE:}") String database,
            @Value("${HARNESS_DATA_DIR:}") String data) {
        var path =
                !data.isBlank()
                        ? Path.of(data)
                        : database.isBlank()
                                ? Path.of(System.getProperty("user.home"), ".graph-harness")
                                : Path.of(database).toAbsolutePath().getParent();
        return new RunWorkspace(path);
    }

    @Bean
    ProjectFileTools fileTools(RunWorkspace manager) {
        return new ProjectFileTools(manager);
    }

    @Bean
    CommandGate commandGate(KernelStore store, RunWorkspace manager, ConfiguredGateway gateway) {
        return new CommandGate(
                store,
                CommandCapability.sandbox(store, manager),
                CommandCapability.reviewer(store, gateway));
    }

    @Bean
    CommandCapability commands(CommandGate gate) {
        return new CommandCapability(gate);
    }

    @Bean
    GatewayMemoryEmbedder memoryEmbedder(
            @Value("${HARNESS_MEMORY_GATEWAY_URL:}") String url,
            @Value("${HARNESS_MEMORY_GATEWAY_TOKEN:}") String token,
            @Value("${HARNESS_MEMORY_EMBEDDING_MODEL:}") String model,
            @Value("${harness.api.token}") String ownerToken) {
        return new GatewayMemoryEmbedder(url, token, model, ownerToken);
    }

    @Bean
    MemoryStore memory(KernelStore store, GatewayMemoryEmbedder embedder) {
        return new MemoryStore(store, embedder);
    }

    @Bean
    MemoryTools memoryTools(MemoryStore memory) {
        return new MemoryTools(memory);
    }

    @Bean
    SessionTurns turns(
            KernelStore store, ConfiguredGateway gateway, List<AgentCapability> capabilities,
            @Value("${HARNESS_CONTEXT_BYTES:131072}") int contextBytes,
            ObjectProvider<ComparisonBudgetAccess> budgetAccess) {
        var budgets = gateway.http == null ? budgetAccess.getIfAvailable(() -> ComparisonBudgetAccess.UNAVAILABLE)
            : ComparisonBudgetAccess.UNAVAILABLE;
        return new SessionTurns(store, gateway, capabilities, contextBytes, budgets);
    }
}
