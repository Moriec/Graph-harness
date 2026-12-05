package dev.graphharness.kernel;

import dev.graphharness.turn.TurnLoop;
import dev.graphharness.turn.TurnLoop.*;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class SessionTurns {
    record Input(String commandId,String text) {}
    record Outcome(String state,String text,List<Trace> trace) {}
    private record Key(String project,String session,String command) {}
    private final KernelStore store;
    private final TurnJournal journal;
    private final Gateway gateway;
    private final List<AgentCapability> capabilities;
    private final ComparisonBudgetAccess comparisonBudgets;
    private final ConcurrentHashMap<Key,AtomicBoolean> active = new ConcurrentHashMap<>();
    private final JsonMapper json = new JsonMapper();

    SessionTurns(KernelStore store,Gateway gateway) {
        this(store,gateway,List.of());
    }

    SessionTurns(KernelStore store,Gateway gateway,List<AgentCapability> capabilities) {
        this(store, gateway, capabilities, ComparisonBudgetAccess.UNAVAILABLE);
    }

    SessionTurns(KernelStore store, Gateway gateway, List<AgentCapability> capabilities, ComparisonBudgetAccess comparisonBudgets) {
        this.capabilities = List.copyOf(capabilities);
        this.comparisonBudgets = comparisonBudgets;
        this.store = store;
        journal = new TurnJournal(store);
        this.gateway = gateway;
    }

    Outcome execute(String project,String sessionId,Input input) {
        if (input == null || input.commandId() == null || input.commandId().isBlank()
                || input.commandId().length() > 200 || input.text() == null || input.text().isBlank()
                || input.text().length() > 32000) throw KernelProblem.invalid("Invalid command or message");
        var assignedBudget = store.database().read(connection -> {
            var session = KernelStore.session(connection, project, sessionId);
            return ComparisonStore.requiredBudget(connection, project, session.runId());
        });
        if (assignedBudget != null && !comparisonBudgets.registered(assignedBudget)) {
            return new Outcome("budget_policy_missing", null, List.of());
        }
        var reservation = journal.begin(project,sessionId,input);
        if (reservation.prior() != null) return reservation.prior();
        var key = new Key(project,sessionId,input.commandId());
        var cancelled = new AtomicBoolean();
        active.put(key,cancelled);
        Outcome outcome;
        var trace = new ArrayList<Trace>();
        List<Message> delta = List.of();
        try {
            var snapshot = store.snapshot(project);
            var session = snapshot.sessions().stream().filter(s -> s.id().equals(sessionId)).findFirst().orElseThrow();
            var agent = findAgent(store.sessionGraph(project, sessionId), session.agentId());
            var route = agent == null ? null : agent.get("route");
            if (route == null || route.path("model").asString("").isBlank()
                    || route.path("connectionId").asString("").isBlank()) {
                outcome = new Outcome("unsupported_route",null,List.of());
            } else {
                String runId = session.runId() == null ? UUID.randomUUID().toString() : session.runId();
                var scope = new Scope(project,runId,session.agentId(),sessionId,null);
                var history = new ArrayList<Message>();
                var run = session.runId() == null ? null : store.getRun(project,runId);
                String goal = run == null ? input.text() : run.goal();
                var system = agent.path("instructions").asString("");
                if (!system.isBlank()) history.add(new Message("system",system,null,null,null,null,null));
                if (run != null) history.add(new Message("system","Goal: " + run.goal() + "\nCriteria: "
                        + String.join("\n",run.criteria()),null,null,null,null,null));
                history.addAll(reservation.history());
                var chosenRoute = json.treeToValue(route,Route.class);
                var loop = new TurnLoop(request -> {
                    checkRoute(scope,chosenRoute,"not_sent");
                    var reply = gateway.complete(request);
                    checkRoute(scope, chosenRoute, "sent", reply == null || reply.telemetry() == null ? Telemetry.unknown() : reply.telemetry());
                    return reply;
                });
                var result = loop.run(scope,chosenRoute,history,new GraphTools(goal,chosenRoute),
                        trace::add,cancelled::get,Instant.now().plusSeconds(90),8,1024);
                delta = result.messages().subList(history.size(),result.messages().size());
                outcome = new Outcome(result.state(),"completed".equals(result.state()) ? delta.getLast().text() : null,
                        List.copyOf(trace));
            }
        } catch (RuntimeException failure) {
            outcome = new Outcome("outcome_unknown",null,List.copyOf(trace));
        } finally {
            active.remove(key,cancelled);
        }
        journal.finish(project,sessionId,input.commandId(),outcome,delta);
        return outcome;
    }

    boolean cancel(String project,String session,String command) {
        var flag = active.get(new Key(project,session,command));
        if (flag == null) return false;
        flag.set(true);
        return true;
    }

    List<Message> history(String project,String session) { return journal.history(project,session); }

    private void checkRoute(Scope scope, Route expected, String dispatch) {
        checkRoute(scope, expected, dispatch, Telemetry.unknown());
    }

    private void checkRoute(Scope scope, Route expected, String dispatch, Telemetry telemetry) {
        var budget = store.comparisonBudget(scope.projectId(), scope.runId());
        if (budget != null && !comparisonBudgets.registered(budget)) {
            throw new GatewayFailure("budget_policy_missing", dispatch, telemetry);
        }
        var agent = findAgent(store.sessionGraph(scope.projectId(), scope.sessionId()), scope.agentId());
        if (budget != null && !store.canUseComparisonReferences(scope.projectId(), scope.sessionId())) {
            throw new GatewayFailure("permission_denied", dispatch, telemetry);
        }
        var current = agent == null ? null : agent.get("route");
        if (current == null || !expected.equals(json.treeToValue(current,Route.class))) {
            throw new GatewayFailure("permission_denied",dispatch,Telemetry.unknown());
        }
    }

    private static JsonNode findAgent(KernelModels.Graph graph,String agentId) {
        return graph.agents().stream().filter(a -> agentId.equals(a.path("id").asString())).findFirst().orElse(null);
    }

    private static final Map<String,Object> NO_ARGS = Map.of("type","object","properties", Map.of(),
            "additionalProperties",false);
    private static final List<Tool> GRAPH_TOOLS = List.of(
            new Tool("list_peers","Read outgoing neighbours in the current project graph",NO_ARGS),
            new Tool("read_goal","Read the current goal",NO_ARGS));

    private final class GraphTools implements Tools {
        private final String goal;
        private final Route route;
        GraphTools(String goal,Route route) { this.goal = goal; this.route = route; }

        public List<Tool> allowed(Scope scope) {
            var snap = store.snapshot(scope.projectId());
            var graph = store.sessionGraph(scope.projectId(), scope.sessionId());
            var allowed = new ArrayList<>(allowed(graph, scope.agentId()));
            var context = context(scope, snap, graph);
            if (context != null) capabilities.forEach(capability -> allowed.addAll(capability.tools(context)));
            return allowed;
        }
        private List<Tool> allowed(KernelModels.Graph graph,String agentId) {
            var agent = findAgent(graph,agentId);
            if (agent == null || !agent.path("permissions").isArray()) return List.of();
            var names = agent.path("permissions").valueStream().map(n -> n.asString("")).toList();
            return GRAPH_TOOLS.stream().filter(t -> names.contains(t.name())).toList();
        }
        private AgentCapability.Context context(Scope scope, KernelModels.Snapshot snap, KernelModels.Graph graph) {
            var agent = findAgent(graph, scope.agentId());
            if (agent == null) return null;
            var run = snap.runs().stream().filter(r -> scope.runId().equals(r.id())).findFirst().orElse(null);
            return new AgentCapability.Context(scope,snap.project(),run,agent);
        }
        public String executeAuthorized(Scope scope,Call call) {
            checkRoute(scope,route,"sent");
            var snap = store.snapshot(scope.projectId());
            var graph = store.sessionGraph(scope.projectId(), scope.sessionId());
            var context = context(scope, snap, graph);
            if (context != null) {
                for (var capability : capabilities) {
                    if (capability.tools(context).stream().anyMatch(tool -> tool.name().equals(call.name()))) {
                        return capability.execute(context,call);
                    }
                }
            }
            if (allowed(graph,scope.agentId()).stream().noneMatch(t -> t.name().equals(call.name()))) {
                throw new SecurityException();
            }
            if (!call.arguments().isEmpty()) throw new IllegalArgumentException("Expected no arguments");
            if ("read_goal".equals(call.name())) return goal;
            var ids = graph.links().stream().filter(l -> scope.agentId().equals(l.path("fromAgentId").asString()))
                    .filter(l -> l.path("permissions").valueStream().anyMatch(type ->
                        List.of("question","handoff","task").contains(type.asString(""))))
                    .map(l -> l.path("toAgentId").asString()).toList();
            return json.writeValueAsString(graph.agents().stream().filter(a -> ids.contains(a.path("id").asString()))
                    .map(a -> Map.of("agentId",a.path("id").asString(),"name",a.path("name").asString())).toList());
        }
    }
}
