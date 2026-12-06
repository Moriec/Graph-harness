package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.*;
import static dev.graphharness.kernel.KernelStore.*;

import dev.graphharness.turn.TurnLoop.Scope;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Durable gate in front of the sandbox. Model tools cannot grant owner approval. */
final class CommandGate {
    record Operation(String shell, String cwd, String script) {
        Operation {
            if (!List.of("BASH", "POWERSHELL").contains(shell)
                    || cwd == null
                    || cwd.isBlank()
                    || cwd.length() > 1024
                    || script == null
                    || script.isBlank()
                    || script.length() > 8000
                    || cwd.contains("\\")
                    || cwd.contains(":")
                    || cwd.startsWith("/")
                    || cwd.indexOf(0) >= 0
                    || script.indexOf(0) >= 0
                    || (!".".equals(cwd)
                            && java.util.Arrays.stream(cwd.split("/", -1))
                                    .anyMatch(
                                            part ->
                                                    part.isEmpty()
                                                            || part.equals(".")
                                                            || part.equals("..")
                                                            || part.equalsIgnoreCase(".git")))) {
                throw KernelProblem.invalid("Invalid command operation");
            }
        }
    }

    record Policy(
            long version,
            List<Operation> allow,
            List<Operation> deny,
            List<Operation> reviewAuto,
            String unknownRoute,
            String reviewerAgentId,
            boolean shareWithReviewer,
            boolean shareOutput) {
        Policy {
            allow = List.copyOf(allow);
            deny = List.copyOf(deny);
            reviewAuto = List.copyOf(reviewAuto);
            if (!List.of("owner", "review").contains(unknownRoute)
                    || version < 0
                    || allow.size() + deny.size() + reviewAuto.size() > 200)
                throw KernelProblem.invalid("Invalid policy");
        }

        Policy next() {
            return new Policy(
                    version + 1,
                    allow,
                    deny,
                    reviewAuto,
                    unknownRoute,
                    reviewerAgentId,
                    shareWithReviewer,
                    shareOutput);
        }
    }

    record Verdict(String decision, String reason) {}

    record Ticket(
            String id,
            Scope scope,
            Operation operation,
            long graphRevision,
            long policyVersion,
            String state,
            String reason,
            String output) {
        Ticket with(String next, String why, String result) {
            return new Ticket(
                    id, scope, operation, graphRevision, policyVersion, next, why, result);
        }
    }

    interface Executor {
        String execute(Scope scope, Operation operation, Runnable checkBeforeStart)
                throws Exception;
    }

    static final class Stale extends RuntimeException {}

    interface Reviewer {
        Verdict review(AgentCapability.Context context, Policy policy, Operation operation);
    }

    static final String WORKER = UUID.randomUUID().toString();
    private static final JsonMapper JSON = new JsonMapper();
    private static final Policy DEFAULT =
            new Policy(0, List.of(), List.of(), List.of(), "owner", null, false, false);
    private final KernelStore store;
    private final Executor executor;
    private final Reviewer reviewer;
    private boolean initialized;

    CommandGate(KernelStore store, Executor executor, Reviewer reviewer) {
        this.store = store;
        this.executor = executor;
        this.reviewer = reviewer;
    }

    private synchronized void init() {
        if (initialized) return;
        store.database()
                .write(
                        c -> {
                            execute(
                                    c,
                                    "CREATE TABLE IF NOT EXISTS command_policy(project_id TEXT"
                                        + " PRIMARY KEY REFERENCES projects(id),config TEXT NOT"
                                        + " NULL)");
                            execute(
                                    c,
                                    """
                                    CREATE TABLE IF NOT EXISTS command_reviews(project_id TEXT NOT NULL REFERENCES projects(id),
                                      id TEXT NOT NULL, session_id TEXT NOT NULL, call_id TEXT NOT NULL, worker TEXT NOT NULL, content TEXT NOT NULL,
                                      PRIMARY KEY(project_id,id), UNIQUE(project_id,session_id,call_id))
                                    """);
                            execute(c, "CREATE INDEX IF NOT EXISTS command_owner_pending ON command_reviews(project_id) WHERE json_extract(content,'$.state')='owner'");
                            for (var ticket :
                                    list(
                                            c,
                                            """
                                            SELECT content FROM command_reviews WHERE worker<>?
                                            AND json_extract(content,'$.state') IN ('executing','reviewing','allowed')
                                            """,
                                            r -> JSON.readValue(r.getString(1), Ticket.class),
                                            WORKER)) {
                                boolean dispatched = "executing".equals(ticket.state());
                                save(
                                        c,
                                        ticket.with(
                                                dispatched ? "outcome_unknown" : "owner",
                                                "worker_restarted",
                                                null));
                            }
                            return null;
                        });
        initialized = true;
    }

    private static Policy policy(Connection c, String project) throws SQLException {
        var config =
                one(
                        c,
                        "SELECT config FROM command_policy WHERE project_id=?",
                        r -> JSON.readValue(r.getString(1), Policy.class),
                        project);
        return config == null ? DEFAULT : config;
    }

    static void requireTesterCheckAllowed(Connection c, String project, String script) throws SQLException {
        if (KernelRouting.hasTable(c, "command_policy") && policy(c, project).deny().contains(new Operation("BASH", ".", script))) {
            throw KernelProblem.conflict("check_denied", "Project policy denies the selected Bash command");
        }
    }

    Policy setPolicy(String project, Policy rules) {
        init();
        return store.database()
                .write(
                        c -> {
                            graph(c, project);
                            if (policy(c, project).version() != rules.version())
                                throw KernelProblem.conflict("policy_changed", "Policy changed");
                            var next = rules.next();
                            execute(
                                    c,
                                    "INSERT INTO command_policy VALUES(?,?) ON CONFLICT(project_id)"
                                        + " DO UPDATE SET config=excluded.config",
                                    project,
                                    JSON.writeValueAsString(next));
                            appendEvent(
                                    c,
                                    project,
                                    "command.policy_changed",
                                    java.util.Map.of("version", next.version()));
                            return next;
                        });
    }

    Policy currentPolicy(String project) {
        init();
        return store.database()
                .read(
                        c -> {
                            graph(c, project);
                            return policy(c, project);
                        });
    }

    static boolean permitted(JsonNode agent) {
        // A whole-worktree shell cannot enforce a file tool's narrower subtree grant.
        return agent != null
                && (!agent.has("fileRoots")
                        || agent.path("fileRoots").isArray()
                                && agent.path("fileRoots")
                                        .valueStream()
                                        .anyMatch(r -> ".".equals(r.asString())))
                && agent.path("permissions").isArray()
                && agent.path("permissions")
                        .valueStream()
                        .anyMatch(r -> "run_command".equals(r.asString()));
    }

    Ticket submit(AgentCapability.Context context, String callId, Operation op) {
        init();
        var scope = context.scope();
        String project = scope.projectId();
        var reservation =
                store.database()
                        .write(
                                c -> {
                                    var s = session(c, project, scope.sessionId());
                                    if (!Objects.equals(s.runId(), scope.runId())
                                            || !s.agentId().equals(scope.agentId()))
                                        throw KernelProblem.missing("Session");
                                    Ticket prior =
                                            one(
                                                    c,
                                                    "SELECT content FROM command_reviews WHERE"
                                                        + " project_id=? AND session_id=? AND"
                                                        + " call_id=?",
                                                    r ->
                                                            JSON.readValue(
                                                                    r.getString(1), Ticket.class),
                                                    project,
                                                    scope.sessionId(),
                                                    callId);
                                    if (prior != null) {
                                        if (!op.equals(prior.operation()))
                                            throw KernelProblem.conflict(
                                                    "command_conflict", "Operation changed");
                                        return new Reservation(prior, null);
                                    }
                                    var g = graph(c, project);
                                    var agent =
                                            g.agents().stream()
                                                    .filter(
                                                            a ->
                                                                    scope.agentId()
                                                                            .equals(
                                                                                    a.path("id")
                                                                                            .asString()))
                                                    .findFirst()
                                                    .orElse(null);
                                    var rules = policy(c, project);
                                    String state, reason;
                                    if (!permitted(agent) || rules.deny().contains(op)) {
                                        state = "denied";
                                        reason = "policy_denied";
                                    } else if (one(
                                                    c,
                                                    """
                                                    SELECT 1 FROM command_reviews WHERE project_id=? AND json_extract(content,'$.scope.runId')=?
                                                    AND json_extract(content,'$.state')='outcome_unknown' AND json_extract(content,'$.operation')=?
                                                    LIMIT 1
                                                    """,
                                                    r -> r.getInt(1),
                                                    project,
                                                    scope.runId(),
                                                    JSON.writeValueAsString(op))
                                            != null) {
                                        state = "owner";
                                        reason = "confirm_repeat_after_unknown";
                                    } else if (rules.allow().contains(op)) {
                                        state = "allowed";
                                        reason = "exact_allow";
                                    } else if ("review".equals(rules.unknownRoute())
                                            && rules.shareWithReviewer()) {
                                        state = "reviewing";
                                        reason = "delegated";
                                    } else {
                                        state = "owner";
                                        reason = "owner_required";
                                    }
                                    var ticket =
                                            new Ticket(
                                                    UUID.randomUUID().toString(),
                                                    scope,
                                                    op,
                                                    g.revision(),
                                                    rules.version(),
                                                    state,
                                                    reason,
                                                    null);
                                    execute(
                                            c,
                                            "INSERT INTO command_reviews VALUES(?,?,?,?,?,?)",
                                            project,
                                            ticket.id(),
                                            scope.sessionId(),
                                            callId,
                                            WORKER,
                                            JSON.writeValueAsString(ticket));
                                    event(c, ticket);
                                    return new Reservation(ticket, rules);
                                });
        var ticket = reservation.ticket();
        if (reservation.policy() == null) return ticket;
        if ("reviewing".equals(ticket.state())) {
            Verdict verdict;
            try {
                verdict = reviewer.review(context, reservation.policy(), op);
            } catch (RuntimeException failure) {
                verdict = new Verdict("owner", "review_failed");
            }
            boolean automatic = reservation.policy().reviewAuto().contains(op);
            String next =
                    "deny".equals(verdict.decision())
                            ? "denied"
                            : "approve".equals(verdict.decision()) && automatic
                                    ? "allowed"
                                    : "owner";
            ticket = transition(project, ticket.id(), "reviewing", next, verdict.reason(), null);
        }
        return "allowed".equals(ticket.state())
                ? dispatch(project, ticket.id(), "allowed")
                : ticket;
    }

    private record Reservation(Ticket ticket, Policy policy) {}

    Ticket decide(String project, String id, boolean approve) {
        init();
        return approve
                ? dispatch(project, id, "owner")
                : transition(project, id, "owner", "denied", "owner_denied", null);
    }

    private Ticket dispatch(String project, String id, String required) {
        var claim =
                store.database()
                        .write(
                                c -> {
                                    var ticket = read(c, project, id);
                                    if (!required.equals(ticket.state()))
                                        return new Reservation(ticket, null);
                                    var g = graph(c, project);
                                    var rules = policy(c, project);
                                    var agent =
                                            g.agents().stream()
                                                    .filter(
                                                            a ->
                                                                    ticket.scope()
                                                                            .agentId()
                                                                            .equals(
                                                                                    a.path("id")
                                                                                            .asString()))
                                                    .findFirst()
                                                    .orElse(null);
                                    if (BoardSessions.stopped(c, project, ticket.scope().runId())
                                            || g.revision() != ticket.graphRevision()
                                            || rules.version() != ticket.policyVersion()
                                            || !permitted(agent)) {
                                        return new Reservation(
                                                save(
                                                        c,
                                                        ticket.with(
                                                                "stale",
                                                                "authorization_changed",
                                                                null)),
                                                null);
                                    }
                                    return new Reservation(
                                            save(
                                                    c,
                                                    ticket.with(
                                                            "executing",
                                                            required.equals("owner")
                                                                    ? "owner_approved"
                                                                    : ticket.reason(),
                                                            null)),
                                            rules);
                                });
        if (claim.policy() == null) return claim.ticket();
        String state = "done", result;
        try {
            result =
                    executor.execute(
                            claim.ticket().scope(),
                            claim.ticket().operation(),
                            () -> {
                                boolean current =
                                        store.database()
                                                .read(
                                                        c ->
                                                                !BoardSessions.stopped(c, project, claim.ticket().scope().runId())
                                                                        && graph(c, project).revision()
                                                                                == claim.ticket()
                                                                                        .graphRevision()
                                                                        && policy(c, project)
                                                                                        .version()
                                                                                == claim.ticket()
                                                                                        .policyVersion());
                                if (!current) throw new Stale();
                            });
        } catch (Stale changed) {
            state = "stale";
            result = null;
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            state = "outcome_unknown";
            result = null;
        }
        return transition(project, id, "executing", state, "executor_result", result);
    }

    private static Ticket read(Connection c, String project, String id) throws SQLException {
        project(c, project);
        var ticket =
                one(
                        c,
                        "SELECT content FROM command_reviews WHERE project_id=? AND id=?",
                        r -> JSON.readValue(r.getString(1), Ticket.class),
                        project,
                        id);
        if (ticket == null) throw KernelProblem.missing("Command review");
        return ticket;
    }

    record PendingCommand(String id, String runId, String agentId, String sessionId, String taskId, String scriptPreview) {}

    List<PendingCommand> pendingOwnerCommands(String projectId) {
        init();
        return store.database().read(connection -> {
            project(connection, projectId);
            return list(connection, """
                SELECT id, json_extract(content,'$.scope.runId'), json_extract(content,'$.scope.agentId'),
                       json_extract(content,'$.scope.sessionId'), json_extract(content,'$.scope.taskId'),
                       substr(json_extract(content,'$.operation.script'), 1, 120)
                FROM command_reviews WHERE project_id=? AND json_extract(content,'$.state')='owner' ORDER BY rowid DESC
                """, row -> new PendingCommand(row.getString(1), row.getString(2), row.getString(3),
                    row.getString(4), row.getString(5), row.getString(6)), projectId);
        });
    }

    Ticket forOwner(String projectId, String id) {
        init();
        return store.database().read(connection -> read(connection, projectId, id));
    }

    List<Ticket> listForOwner(String project) {
        init();
        return store.database()
                .read(
                        c -> {
                            graph(c, project);
                            return list(
                                    c,
                                    "SELECT content FROM command_reviews WHERE project_id=? ORDER"
                                        + " BY rowid DESC LIMIT 100",
                                    r -> JSON.readValue(r.getString(1), Ticket.class),
                                    project);
                        });
    }

    private Ticket transition(
            String project, String id, String from, String to, String reason, String output) {
        return store.database()
                .write(
                        c -> {
                            var prior = read(c, project, id);
                            return from.equals(prior.state())
                                    ? save(c, prior.with(to, reason, output))
                                    : prior;
                        });
    }

    private static Ticket save(Connection c, Ticket ticket) throws SQLException {
        execute(
                c,
                "UPDATE command_reviews SET content=?, worker=? WHERE project_id=? AND id=?",
                JSON.writeValueAsString(ticket),
                WORKER,
                ticket.scope().projectId(),
                ticket.id());
        event(c, ticket);
        return ticket;
    }

    private static void event(Connection c, Ticket t) throws SQLException {
        appendEvent(
                c,
                t.scope().projectId(),
                "command." + t.state(),
                java.util.Map.of(
                        "id",
                        t.id(),
                        "sessionId",
                        t.scope().sessionId(),
                        "runId",
                        t.scope().runId(),
                        "policyVersion",
                        t.policyVersion()));
    }
}
