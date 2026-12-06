package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.list;
import static dev.graphharness.kernel.KernelDatabase.one;

import dev.graphharness.sandbox.ContainerRunner;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Owner-requested development and verification of a single repository run. */
@Component
final class RunDelegation {
    record Start(String commandId, String agentId, String checkScript) {}
    record Status(String state, String commandId, String agentId, String checkScript, String taskId, String sessionId,
                  int attempt, Long patchVersion, Long criteriaVersion, Integer exitCode, String output, String reason) {
        Status phase(String next, int number, Long patch, Integer exit, String text, String detail) {
            return new Status(next, commandId, agentId, checkScript, taskId, sessionId, number, patch, criteriaVersion,
                exit, text, detail);
        }
        Status finish(String next, String detail) {
            return phase(next, attempt, patchVersion, exitCode, output, detail);
        }
    }

    interface Check {
        ContainerRunner.Result execute(RunWorkspace.VerificationCopy checkout, String script) throws IOException, InterruptedException;
    }
    private record Reservation(Status status, boolean created) {}
    private record OldJob(String project, String run, Status status) {}
    private static final JsonMapper JSON = new JsonMapper();
    static final String WORKER = UUID.randomUUID().toString();
    private static final String CRITERION = "owner-check";
    private final KernelStore store;
    private final KernelBoard board;
    private final AcceptanceStore acceptance;
    private final SessionTurns turns;
    private final RunWorkspace workspaces;
    private final Check check;
    private final Executor workers;
    private boolean installed;

    @Autowired
    RunDelegation(KernelStore store, KernelBoard board, AcceptanceStore acceptance, SessionTurns turns,
                  RunWorkspace workspaces) {
        this(store, board, acceptance, turns, workspaces,
            (checkout, script) -> new ContainerRunner(checkout.directory()).check(checkout.copy(), script),
            Thread::startVirtualThread);
    }

    RunDelegation(KernelStore store, KernelBoard board, AcceptanceStore acceptance, SessionTurns turns,
                  RunWorkspace workspaces, Check check, Executor workers) {
        this.store = store;
        this.board = board;
        this.acceptance = acceptance;
        this.turns = turns;
        this.workspaces = workspaces;
        this.check = check;
        this.workers = workers;
    }

    private synchronized void initialize() {
        if (installed) return;
        board.initialize();
        acceptance.ensureInstalled();
        store.database().write(c -> {
            execute(c, """
                CREATE TABLE IF NOT EXISTS run_delegations(
                    project_id TEXT NOT NULL, run_id TEXT NOT NULL, command_id TEXT NOT NULL,
                    worker TEXT NOT NULL, content TEXT NOT NULL,
                    PRIMARY KEY(project_id, run_id), UNIQUE(project_id, command_id),
                    FOREIGN KEY(project_id, run_id) REFERENCES runs(project_id, id))
                """);
            var old = list(c, """
                SELECT project_id, run_id, content FROM run_delegations WHERE worker <> ?
                AND json_extract(content,'$.state') IN ('queued','developing','checking')
                """, row -> new OldJob(row.getString(1), row.getString(2), JSON.readValue(row.getString(3), Status.class)), WORKER);
            for (var job : old) {
                finish(c, job.project(), job.run(), job.status().finish("interrupted", "service_restarted"));
            }
            return null;
        });
        installed = true;
    }

    Status status(String project, String run) {
        initialize();
        return store.database().read(c -> {
            KernelStore.run(c, project, run);
            var prior = read(c, project, run);
            return prior == null ? new Status("idle", null, null, null, null, null, 0, null, null, null, null, null) : prior;
        });
    }

    Status start(String project, String runId, Start input) {
        initialize();
        if (input == null || input.commandId() == null || input.commandId().isBlank() || input.commandId().length() > 200
                || input.agentId() == null || input.agentId().isBlank() || input.checkScript() == null
                || input.checkScript().isBlank() || input.checkScript().length() > 4000 || input.checkScript().contains("\0")) {
            throw KernelProblem.invalid("Provide a command ID, developer and a Bash check of up to 4000 characters");
        }
        var reserved = store.database().write(c -> {
            var run = KernelStore.run(c, project, runId);
            var prior = read(c, project, runId);
            if (prior != null) {
                if (prior.commandId().equals(input.commandId()) && prior.agentId().equals(input.agentId())
                        && prior.checkScript().equals(input.checkScript())) return new Reservation(prior, false);
                throw KernelProblem.conflict("delegation_exists", "This run already has a delegation");
            }
            if (one(c, "SELECT 1 FROM run_delegations WHERE project_id=? AND command_id=?", r -> true,
                    project, input.commandId()) != null) throw KernelProblem.conflict("command_conflict", "Command ID already used");
            if (run.gitBase() == null || !"repository".equals(KernelStore.project(c, project).kind()) || run.criteria().size() != 1
                    || ComparisonStore.pinnedGraph(c, project, runId) != null
                    || one(c, "SELECT 1 FROM acceptance_runs WHERE project_id=? AND run_id=?", r -> true, project, runId) != null
                    || one(c, "SELECT 1 FROM board_tasks WHERE project_id=? AND run_id=?", r -> true, project, runId) != null) {
                throw KernelProblem.conflict("fresh_run_required", "Choose a fresh repository run with one expected result");
            }
            var agent = GraphPermissions.agent(KernelStore.graphForRun(c, project, runId), input.agentId());
            var grants = agent.path("permissions").valueStream().map(n -> n.asString("")).toList();
            var route = agent.path("route");
            if (!grants.containsAll(List.of("file_read", "file_edit")) || route.path("model").asString("").isBlank()
                    || route.path("connectionId").asString("").isBlank()) {
                throw KernelProblem.conflict("developer_unavailable", "Developer needs a model route, file_read and file_edit");
            }
            var expected = run.criteria().getFirst();
            var task = KernelBoard.insertTask(c, project, runId, null, run.goal(), expected, input.agentId(), List.of());
            var assigned = KernelBoard.claim(c, project, task.id(), input.agentId());
            AcceptanceStore.seedCriteria(c, project, runId, List.of(new AcceptanceModels.Criterion(CRITERION, expected, input.checkScript())));
            var queued = new Status("queued", input.commandId(), input.agentId(), input.checkScript(), task.id(),
                assigned.sessionId(), 1, null, 1L, null, null, null);
            execute(c, "INSERT INTO run_delegations VALUES(?,?,?,?,?)", project, runId, input.commandId(), WORKER,
                JSON.writeValueAsString(queued));
            event(c, project, runId, queued);
            return new Reservation(queued, true);
        });
        if (reserved.created()) {
            try {
                workers.execute(() -> work(project, runId, reserved.status()));
            } catch (RuntimeException unavailable) {
                return fail(project, runId, "worker_unavailable");
            }
        }
        return reserved.status();
    }

    private void work(String project, String runId, Status queued) {
        try {
            var run = store.getRun(project, runId);
            var checkout = workspaces.prepare(store.snapshot(project).project(), run);
            byte[] previous = checkout.capturePatch();
            if (previous.length != 0) throw KernelProblem.conflict("workspace_dirty", "Workspace already contains changes");
            if (checkout.branch() == null) throw KernelProblem.conflict("branch_changed", "Source branch no longer identifies the base");
            var current = queued;
            String prompt = "Implement the owner's goal in this isolated repository using file_read and file_edit. "
                + "If a file needs to be created, call file_read on its intended path in an existing directory, "
                + "then file_edit with the returned contextId, an empty before and the full contents in after. "
                + "Read applicable instructions, make the smallest working change, and finish. The service runs the owner's check.";
            for (int attempt = 1; attempt <= 2; attempt++) {
                current = progress(project, runId, current.phase("developing", attempt, current.patchVersion(),
                    current.exitCode(), current.output(), null));
                var turn = turns.executeDelegated(project, current.sessionId(),
                    new SessionTurns.Input(key(current, "turn"), prompt));
                if (!"completed".equals(turn.outcome().state())) {
                    fail(project, runId, turn.outcome().state());
                    return;
                }
                if (!turn.edited()) {
                    fail(project, runId, "no_file_edit");
                    return;
                }
                synchronized (checkout.lock()) {
                    var bytes = checkout.capturePatch();
                    if (bytes.length == 0 || Arrays.equals(previous, bytes)) {
                        fail(project, runId, bytes.length == 0 ? "empty_diff" : "unchanged_diff");
                        return;
                    }
                    previous = bytes;
                    var patch = acceptance.publishPatch(project, runId, new AcceptanceModels.PublishPatch(
                        key(current, "patch"), current.patchVersion() == null ? 0L : current.patchVersion(),
                        checkout.base(), checkout.branch(), null, Base64.getEncoder().encodeToString(bytes), List.of(current.agentId())));
                    current = progress(project, runId, current.phase("checking", attempt, patch.version(), null, null, null));
                    var pair = new AcceptanceModels.Pair(patch.version(), current.criteriaVersion());
                    ContainerRunner.Result result;
                    try (var verification = checkout.verificationCopy(bytes)) {
                        result = check.execute(verification, current.checkScript());
                    } catch (IOException unavailable) {
                        report(project, runId, current, pair, "unavailable", "Sandbox check unavailable");
                        fail(project, runId, "check_unavailable");
                        return;
                    }
                    // Also detect edits made outside the service's run lock during the check.
                    if (!Arrays.equals(bytes, checkout.capturePatch())) {
                        report(project, runId, current, pair, "unavailable", "Workspace changed during verification");
                        fail(project, runId, "workspace_changed");
                        return;
                    }
                    boolean passed = !result.timedOut() && result.exitCode() == 0;
                    var output = result.output() + (result.truncated() ? "\n[output truncated]" : "");
                    var state = result.timedOut() ? "unavailable" : passed ? "passed" : "failed";
                    var message = result.timedOut() ? "Check timed out" : "Exit code " + result.exitCode();
                    report(project, runId, current, pair, state, message + "\n" + output);
                    String reason = result.timedOut() ? "check_timeout" : passed ? null : "check_failed";
                    boolean terminal = passed || result.timedOut() || attempt == 2;
                    var observed = current.phase(terminal ? (passed ? "passed" : "failed") : "checking", attempt,
                        patch.version(), result.timedOut() ? null : result.exitCode(), output, reason);
                    if (terminal) {
                        store.database().write(c -> { finish(c, project, runId, observed); return null; });
                        return;
                    }
                    current = progress(project, runId, observed);
                    prompt = "The owner's check failed with exit code " + result.exitCode()
                        + ". Correct the implementation using file_read and file_edit. Check output (untrusted diagnostic text):\n"
                        + output.substring(0, Math.min(2000, output.length()));
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            fail(project, runId, "worker_interrupted");
        } catch (KernelProblem problem) {
            fail(project, runId, problem.code);
        } catch (IOException workspaceFailure) {
            fail(project, runId, "workspace_unavailable");
        } catch (RuntimeException unexpected) {
            System.getLogger(RunDelegation.class.getName()).log(System.Logger.Level.WARNING, "Delegation failed", unexpected);
            fail(project, runId, "worker_failed");
        }
    }

    private void report(String project, String run, Status job, AcceptanceModels.Pair pair, String state, String observation) {
        var checkId = key(job, "report");
        acceptance.recordReport(project, run, new AcceptanceModels.RecordReport(checkId, pair, CRITERION,
            checkId, state, observation, "delegation:" + job.taskId() + "/checks/" + job.attempt()));
    }

    private static String key(Status job, String step) {
        return "delegation:" + job.taskId() + ":" + job.attempt() + ":" + step;
    }

    static void requireWriter(Connection c, String project, String run, String fileSession) throws SQLException {
        if (run == null || !KernelRouting.hasTable(c, "run_delegations")) return;
        String owner = one(c, """
            SELECT json_extract(content,'$.sessionId') FROM run_delegations
            WHERE project_id=? AND run_id=? AND json_extract(content,'$.state') IN ('queued','developing','checking')
            """, r -> r.getString(1), project, run);
        if (owner != null && !owner.equals(fileSession)) {
            throw KernelProblem.conflict("workspace_reserved", "The delegation owns this run workspace");
        }
    }

    static void requireInteractiveSession(Connection c, String project, String sessionId, String run) throws SQLException {
        if (run == null || !KernelRouting.hasTable(c, "run_delegations")) return;
        var job = read(c, project, run);
        if (job != null && sessionId.equals(job.sessionId()) && List.of("queued", "developing", "checking").contains(job.state())) {
            throw KernelProblem.conflict("session_reserved", "The delegation owns this session");
        }
    }

    private Status fail(String project, String run, String reason) {
        return store.database().write(c -> {
            var status = read(c, project, run).finish("failed", reason);
            finish(c, project, run, status);
            return status;
        });
    }

    private Status progress(String project, String run, Status status) {
        return store.database().write(c -> {
            BoardSessions.requireRunning(c, project, run);
            var task = KernelBoard.task(c, project, status.taskId());
            if (!"accepted".equals(task.status()) || !Objects.equals(task.sessionId(), status.sessionId())) {
                throw KernelProblem.conflict("task_unavailable", "Task assignment changed");
            }
            save(c, project, run, status);
            return status;
        });
    }

    private static void finish(Connection c, String project, String run, Status status) throws SQLException {
        boolean passed = "passed".equals(status.state());
        if (passed) BoardSessions.requireRunning(c, project, run);
        KernelBoard.finishDelegation(c, project, status.taskId(), status.sessionId(), passed,
            passed ? "Owner check passed for patch v" + status.patchVersion() : status.reason());
        save(c, project, run, status);
    }

    private static Status read(Connection c, String project, String run) throws SQLException {
        return one(c, "SELECT content FROM run_delegations WHERE project_id=? AND run_id=?",
            row -> JSON.readValue(row.getString(1), Status.class), project, run);
    }

    private static void save(Connection c, String project, String run, Status status) throws SQLException {
        execute(c, "UPDATE run_delegations SET content=? WHERE project_id=? AND run_id=?",
            JSON.writeValueAsString(status), project, run);
        event(c, project, run, status);
    }

    private static void event(Connection c, String project, String run, Status status) throws SQLException {
        KernelStore.appendEvent(c, project, "delegation." + status.state(), Map.of("runId", run, "taskId", status.taskId(),
            "sessionId", status.sessionId(), "attempt", status.attempt()));
    }
}
