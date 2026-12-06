package dev.graphharness.kernel;

import dev.graphharness.turn.TurnLoop;
import dev.graphharness.turn.TurnLoop.*;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class SessionTurns {
    record Input(String commandId, String text, String leaseId, Boolean ownerDirected) {
        Input {
            ownerDirected = Boolean.TRUE.equals(ownerDirected);
        }
        Input(String commandId, String text, String leaseId) {
            this(commandId, text, leaseId, false);
        }
        Input(String commandId, String text) {
            this(commandId, text, null);
        }
    }
    record Outcome(String state,String text,List<Trace> trace) {}
    private record Key(String project,String session,String command) {}
    private final KernelStore store;
    private final TurnJournal journal;
    private final Gateway gateway;
    private final TurnObservationStore observations;
    private final ContextWindow window;
    private final List<AgentCapability> capabilities;
    private final ComparisonBudgetAccess comparisonBudgets;
    private final ConcurrentHashMap<Key,AtomicBoolean> active = new ConcurrentHashMap<>();
    private final JsonMapper json = new JsonMapper();

    SessionTurns(KernelStore store,Gateway gateway) {
        this(store,gateway,List.of());
    }

    SessionTurns(KernelStore store,Gateway gateway,List<AgentCapability> capabilities) {
        this(store, gateway, capabilities, 131072, ComparisonBudgetAccess.UNAVAILABLE);
    }

    SessionTurns(KernelStore store, Gateway gateway, List<AgentCapability> capabilities, int contextBytes) {
        this(store, gateway, capabilities, contextBytes, ComparisonBudgetAccess.UNAVAILABLE);
    }

    SessionTurns(KernelStore store, Gateway gateway, List<AgentCapability> capabilities,
                 ComparisonBudgetAccess comparisonBudgets) {
        this(store, gateway, capabilities, 131072, comparisonBudgets);
    }

    SessionTurns(KernelStore store, Gateway gateway, List<AgentCapability> capabilities, int contextBytes,
                 ComparisonBudgetAccess comparisonBudgets) {
        this.window = new ContextWindow(contextBytes);
        this.capabilities = List.copyOf(capabilities);
        this.comparisonBudgets = comparisonBudgets;
        this.store = store;
        journal = new TurnJournal(store);
        observations = new TurnObservationStore(store);
        this.gateway = gateway;
    }

    Outcome execute(String project,String sessionId,Input input) {
        return execute(project, sessionId, input, TurnMode.INTERACTIVE, null, null);
    }

    Outcome executeAuthorized(String project, String sessionId, Input input, KernelDatabase.Operation<String> resolveSession) {
        return execute(project, sessionId, input, TurnMode.INTERACTIVE, null, resolveSession);
    }

    private enum TurnMode { INTERACTIVE, FILE_EDITING, HANDOFF, REVIEW, DISCUSSION }

    Outcome executeDelegatedReadOnly(String project, String sessionId, Input input) {
        return execute(project, sessionId, input, TurnMode.HANDOFF, null, null);
    }

    Outcome executeReview(String project, String sessionId, Input input) {
        return execute(project, sessionId, input, TurnMode.REVIEW, null, null);
    }

    record DelegatedOutcome(Outcome outcome, boolean edited) {}

    DelegatedOutcome executeDelegated(String project, String sessionId, Input input,
                                      KernelDatabase.Operation<String> authorizeHandoff, RunWorkspace.RevisionEdits revision) {
        var edited = new FileEdits(revision);
        return new DelegatedOutcome(execute(project, sessionId, input, TurnMode.FILE_EDITING, edited, authorizeHandoff), edited.completed);
    }

    private static final class FileEdits {
        final RunWorkspace.RevisionEdits revision;
        boolean completed;
        FileEdits(RunWorkspace.RevisionEdits revision) { this.revision = revision; }
    }

    private Outcome execute(String project, String sessionId, Input input, TurnMode mode, FileEdits edited,
                            KernelDatabase.Operation<String> resolveSession) {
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
        var reservation = journal.begin(project, sessionId, input, mode != TurnMode.INTERACTIVE, resolveSession);
        if (reservation.prior() != null) return reservation.prior();
        var activeMode = reservation.discussionOnly() ? TurnMode.DISCUSSION : mode;
        var key = new Key(project,sessionId,input.commandId());
        var cancelled = new AtomicBoolean();
        var privateCalendar = new AtomicBoolean();
        active.put(key,cancelled);
        Outcome outcome;
        var trace = new ArrayList<Trace>();
        List<Message> delta = List.of();
        TurnObservationStore.Correlation observed = null;
        long started = System.nanoTime();
        try {
            var snapshot = store.snapshot(project);
            var session = snapshot.sessions().stream().filter(s -> s.id().equals(sessionId)).findFirst().orElseThrow();
            var agent = findAgent(journal.graphUnderLease(project, sessionId, input.commandId(), reservation.leaseId()), session.agentId());
            var route = agent == null ? null : agent.get("route");
            String runId = session.runId() == null ? UUID.randomUUID().toString() : session.runId();
            var scope = new Scope(project, runId, session.agentId(), sessionId, reservation.taskId());
            boolean supported = route != null && !route.path("model").asString("").isBlank()
                && !route.path("connectionId").asString("").isBlank();
            var chosenRoute = supported ? json.treeToValue(route,Route.class) : null;
            var correlation = observations.begin(scope, chosenRoute);
            observed = correlation;
            if (chosenRoute == null) {
                outcome = new Outcome("unsupported_route",null,List.of());
            } else {
                var history = new ArrayList<Message>();
                history.add(HarnessInstructions.MESSAGE);
                var run = session.runId() == null ? null : store.getRun(project,runId);
                String goal = run == null ? input.text() : run.goal();
                var system = agent.path("instructions").asString("");
                if (!system.isBlank()) history.add(new Message("system",system,null,null,null,null,null));
                if (run != null) history.add(new Message("system","Goal: " + run.goal() + "\nCriteria: "
                        + String.join("\n",run.criteria()),null,null,null,null,null));
                if (activeMode == TurnMode.DISCUSSION) {
                    history.add(new Message("system", "The assignment has ended. Answer the owner's follow-up conversationally. "
                        + "Patches are prepared in the run's isolated working copy and require a separate owner action to apply.",
                        null, null, null, null, null));
                }
                int systemMessages = history.size();
                var recorded = reservation.history();
                history.addAll(recorded.all());
                boolean personal = session.isPersonalConversation(snapshot.project());
                var loop = new TurnLoop(request -> {
                    var candidate = request;
                    if (personal) {
                        var graph = checkRoute(scope,chosenRoute,activeMode,key,reservation.leaseId(),"not_sent",Telemetry.unknown());
                        candidate = forPersonalRoute(request, graph, recorded, systemMessages, privateCalendar);
                    }
                    var context = window.fit(candidate);
                    if (context.request() != candidate) {
                        store.database().write(c -> {
                            KernelStore.appendEvent(c,project,"session.context_compacted",Map.of(
                                "sessionId",sessionId,"requestId",request.requestId(),"originalMessages",request.messages().size(),
                                "omittedMessages",context.omitted(),"requestBytes",context.bytes()));
                            return null;
                        });
                    }
                    var beforeSend = checkRoute(scope,chosenRoute,activeMode,key,reservation.leaseId(),"not_sent",Telemetry.unknown());
                    if (privateCalendar.get() && !calendarAllowed(beforeSend, scope.agentId())) {
                        throw new GatewayFailure("permission_denied", "not_sent", Telemetry.unknown());
                    }
                    var reply = gateway.complete(context.request());
                    var telemetry = reply != null && reply.telemetry() != null ? reply.telemetry() : Telemetry.unknown();
                    var latest = checkRoute(scope,chosenRoute,activeMode,key,reservation.leaseId(),"sent", telemetry);
                    if (privateCalendar.get() && !calendarAllowed(latest, scope.agentId())) {
                        throw new GatewayFailure("permission_denied", "sent", telemetry);
                    }
                    return reply;
                });
                var result = loop.run(scope,chosenRoute,history,new GraphTools(goal, chosenRoute, key, reservation, activeMode, edited),
                        entry -> {
                            observations.gateway(correlation, entry);
                            trace.add(entry);
                        }, entry -> {
                            observations.tool(correlation, entry);
                            if (edited != null && "file_edit".equals(entry.name()) && "ok".equals(entry.state())) edited.completed = true;
                        }, cancelled::get,
                        Instant.now().plusSeconds(90), 8, mode == TurnMode.REVIEW ? 4096 : 1024);
                delta = result.messages().subList(history.size(),result.messages().size());
                outcome = new Outcome(result.state(),"completed".equals(result.state()) ? delta.getLast().text() : null,
                        List.copyOf(trace));
            }
        } catch (CapabilityUnavailable failure) {
            outcome = new Outcome(failure.getMessage(),null,List.copyOf(trace));
        } catch (RuntimeException failure) {
            outcome = new Outcome("outcome_unknown",null,List.copyOf(trace));
        } finally {
            for (var capability : capabilities) {
                try { capability.afterTurn(project,sessionId); }
                catch (RuntimeException failure) {
                    System.getLogger(SessionTurns.class.getName()).log(System.Logger.Level.WARNING,
                            "Session capability cleanup failed: {0}", capability.getClass().getSimpleName());
                }
            }
            active.remove(key,cancelled);
        }
        journal.finish(project,sessionId,input.commandId(),reservation.leaseId(),outcome,delta,privateCalendar.get(),observed,
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        return outcome;
    }

    boolean cancel(String project,String session,String command) {
        var flag = active.get(new Key(project,session,command));
        if (flag == null) return false;
        flag.set(true);
        return true;
    }

    List<Message> history(String project,String session) { return journal.history(project,session); }

    private KernelModels.Graph checkRoute(Scope scope, Route expected, TurnMode mode, Key key, String lease, String dispatch, Telemetry telemetry) {
        if (store.database().read(connection -> BoardSessions.stopped(connection, scope.projectId(), scope.runId()))) {
            throw new GatewayFailure("cancelled", dispatch, telemetry);
        }
        if (mode != TurnMode.INTERACTIVE) {
            try {
                store.database().read(connection -> {
                    if (mode == TurnMode.DISCUSSION)
                        RunDelegation.requireDiscussionAccess(connection, scope.projectId(), scope.runId(), scope.sessionId());
                    else RunDelegation.requireTeamTurn(connection, scope.projectId(), scope.runId(), scope.sessionId());
                    return null;
                });
            } catch (KernelProblem denied) {
                throw new GatewayFailure(denied.code, dispatch, telemetry);
            }
        }
        var graph = journal.graphUnderLease(key.project(), key.session(), key.command(), lease);
        var budget = store.comparisonBudget(scope.projectId(), scope.runId());
        if (budget != null && !comparisonBudgets.registered(budget)) {
            throw new GatewayFailure("budget_policy_missing", dispatch, telemetry);
        }
        var agent = findAgent(graph, scope.agentId());
        var current = agent == null ? null : agent.get("route");
        if (current == null || !expected.equals(json.treeToValue(current, Route.class))
                || !store.canUsePresetReferences(scope.projectId(), graph, scope.agentId())) {
            throw new GatewayFailure("permission_denied", dispatch, telemetry);
        }
        return graph;
    }

    private static Request forPersonalRoute(Request request, KernelModels.Graph graph, TurnJournal.History history,
                                            int systemMessages, AtomicBoolean privateCalendar) {
        var current = request.messages().subList(systemMessages + history.all().size(), request.messages().size());
        boolean readThisTurn = current.stream().filter(message -> message.toolCalls() != null)
            .flatMap(message -> message.toolCalls().stream())
            .anyMatch(call -> List.of("calendar_events", "calendar_free_slot").contains(call.name()));
        boolean granted = calendarAllowed(graph, request.scope().agentId());
        if (!granted && (readThisTurn || privateCalendar.get())) {
            privateCalendar.set(true);
            throw new GatewayFailure("permission_denied", "not_sent", Telemetry.unknown());
        }
        if (granted && (history.hasPrivateCalendar() || readThisTurn)) {
            privateCalendar.set(true);
        }
        var prior = granted ? history.all() : history.withoutCalendar();
        if (prior.size() == history.all().size() && prior.stream().noneMatch(message -> message.continuationRef() != null)) {
            return request;
        }
        var messages = new ArrayList<>(request.messages().subList(0, systemMessages));
        // A personal turn has an ephemeral run scope. Only its own live refs are valid for that scope.
        for (var message : prior) {
            messages.add(message.continuationRef() == null ? message :
                new Message(message.role(), message.text(), message.toolCalls(), null,
                    message.callId(), message.status(), message.content()));
        }
        messages.addAll(current);
        return new Request(request.requestId(), request.scope(), request.route(), List.copyOf(messages), request.tools(),
            request.maxOutputTokens(), request.deadline());
    }

    private static boolean calendarAllowed(KernelModels.Graph graph, String agentId) {
        return PersonalTools.hasGrant(findAgent(graph, agentId), PersonalTools.CALENDAR_READ);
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
        private final Key key;
        private final String lease;
        private final String userMessageId;
        private final TurnMode mode;
        private final FileEdits edits;

        GraphTools(String goal, Route route, Key key, TurnJournal.Reservation reservation, TurnMode mode, FileEdits edits) {
            this.edits = edits;
            this.mode = mode;
            this.goal = goal;
            this.route = route;
            this.key = key;
            this.lease = reservation.leaseId();
            this.userMessageId = reservation.userMessageId();
        }

        public List<Tool> allowed(Scope scope) {
            if (mode == TurnMode.DISCUSSION || mode == TurnMode.REVIEW || mode == TurnMode.HANDOFF) return List.of();
            var graph = journal.graphUnderLease(key.project(), key.session(), key.command(), lease);
            var snap = store.snapshot(scope.projectId());
            var allowed = new ArrayList<>(allowed(graph,scope.agentId()));
            var context = context(scope,snap,graph);
            if (context != null) capabilities.forEach(capability -> allowed.addAll(capability.tools(context)));
            return mode == TurnMode.FILE_EDITING ? allowed.stream().filter(tool -> List.of("file_tree", "file_read", "file_edit").contains(tool.name())).toList() : allowed;
        }
        private List<Tool> allowed(KernelModels.Graph graph,String agentId) {
            var agent = findAgent(graph,agentId);
            if (agent == null || !agent.path("permissions").isArray()) return List.of();
            var names = agent.path("permissions").valueStream().map(n -> n.asString("")).toList();
            return GRAPH_TOOLS.stream().filter(t -> names.contains(t.name())).toList();
        }
        private AgentCapability.Context context(Scope scope, KernelModels.Snapshot snap, KernelModels.Graph graph) {
            var agent = findAgent(graph,scope.agentId());
            if (agent == null) return null;
            var run = snap.runs().stream().filter(r -> scope.runId().equals(r.id())).findFirst().orElse(null);
            return new AgentCapability.Context(scope, snap.project(), run, agent, userMessageId);
        }
        public String executeAuthorized(Scope scope,Call call) {
            var graph = checkRoute(scope,route,mode,key,lease,"sent",Telemetry.unknown());
            var snap = store.snapshot(scope.projectId());
            var context = context(scope,snap,graph);
            if (context != null) {
                for (var capability : capabilities) {
                    if (capability.tools(context).stream().anyMatch(tool -> tool.name().equals(call.name()))) {
                        if (edits != null && edits.revision != null && "file_edit".equals(call.name())) {
                            return edits.revision.edit(call, () -> capability.execute(context, call));
                        }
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
