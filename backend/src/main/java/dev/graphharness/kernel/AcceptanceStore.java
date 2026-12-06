package dev.graphharness.kernel;

import static dev.graphharness.kernel.AcceptanceModels.*;
import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.one;
import static dev.graphharness.kernel.KernelDatabase.list;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.UUID;
import java.util.function.BiFunction;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
public final class AcceptanceStore {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int PATCH_LIMIT = 8 * 1024 * 1024;
    private static final String OPEN = "open";
    private static final String ACCEPTED = "accepted";
    private static final String ADMITTED = "admitted";
    private static final Set<String> ACTIVE_APPLICATIONS = ConcurrentHashMap.newKeySet();
    private final KernelStore kernel;
    private final BiFunction<String, Patch, GitPatchApplication.Result> worktreeApplier;
    private boolean installed;

    @Autowired
    public AcceptanceStore(KernelStore kernel) {
        this(kernel, GitPatchApplication::apply);
    }

    AcceptanceStore(KernelStore kernel, BiFunction<String, Patch, GitPatchApplication.Result> worktreeApplier) {
        this.kernel = kernel;
        this.worktreeApplier = worktreeApplier;
    }

    record PendingPatch(String runId, String roundId, long patchVersion, long criteriaVersion) {}

    // Matching expressions let SQLite read the small projected fields from the partial index.
    private static final String PENDING_COLUMNS = """
        json_extract(content,'$.rounds[#-1].id'), json_extract(content,'$.rounds[#-1].pair.patchVersion'),
        json_extract(content,'$.rounds[#-1].pair.criteriaVersion')
        """;
    private static final String PENDING_PAIR = """
        json_extract(content,'$.rounds[#-1].state')='accepted'
        AND json_extract(content,'$.rounds[#-1].pair.patchVersion')=json_extract(content,'$.patches[#-1].version')
        AND json_extract(content,'$.rounds[#-1].pair.criteriaVersion')=json_extract(content,'$.criteria[#-1].version')
        """;

    static final String UNAPPLIED_ACCEPTED_PAIR = PENDING_PAIR + """
        AND NOT EXISTS (SELECT 1 FROM acceptance_applies a WHERE a.project_id=r.project_id AND a.run_id=r.run_id
          AND json_extract(a.content,'$.roundId')=json_extract(r.content,'$.rounds[#-1].id'))
        """;

    List<PendingPatch> pendingOwnerPatches(String projectId) {
        ensureInstalled();
        return kernel.database().read(connection -> {
            KernelStore.project(connection, projectId);
            var sql = "SELECT run_id, " + PENDING_COLUMNS + " FROM acceptance_runs AS r WHERE project_id=? AND "
                + UNAPPLIED_ACCEPTED_PAIR + " ORDER BY run_id";
            return list(connection, sql, row -> new PendingPatch(row.getString(1), row.getString(2),
                row.getLong(3), row.getLong(4)), projectId);
        });
    }

    public Snapshot snapshot(String projectId, String runId) {
        ensureInstalled();
        return kernel.database().read(connection -> {
            KernelStore.run(connection, projectId, runId);
            var state = read(connection, projectId, runId);
            return state.snapshot(view(currentAttempt(connection, projectId, runId)), reviewedPair(connection, projectId, runId, state));
        });
    }

    public Criteria setCriteria(String projectId, String runId, SetCriteria input) {
        return update(projectId, runId, input.commandId(), "acceptance.criteria_set", input, Criteria.class,
            (connection, run, state) -> {
                if (ComparisonStore.pinnedGraph(connection, projectId, runId) != null) {
                    throw KernelProblem.conflict("comparison_criteria_pinned", "Comparison criteria are pinned");
                }
                checkRevision(input.expectedVersion(), state.pair().criteriaVersion());
                checkCriteria(input.criteria());
                var revised = new Criteria(state.pair().criteriaVersion() + 1, List.copyOf(input.criteria()));
                state.criteria().add(revised);
                state.invalidateRound();
                return revised;
            });
    }

    public Patch publishPatch(String projectId, String runId, PublishPatch input) {
        return publishPatch(projectId, runId, input, null);
    }

    Patch publishPatch(String projectId, String runId, PublishPatch input, KernelDatabase.Operation<Void> authorize) {
        return update(projectId, runId, input.commandId(), "acceptance.patch_published", input, Patch.class,
            (connection, run, state) -> {
                if (authorize != null) authorize.run(connection);
                checkRevision(input.expectedVersion(), state.pair().patchVersion());
                if (run.gitBase() == null || !run.gitBase().equals(input.base())) {
                    throw KernelProblem.conflict("patch_base_mismatch", "Patch base does not match the run");
                }
                if (input.branch() == null || !("HEAD".equals(input.branch()) || input.branch().startsWith("refs/heads/"))) {
                    throw KernelProblem.invalid("Patch branch or detached HEAD is required");
                }
                byte[] bytes = patchBytes(input.diff(), input.diffBase64());
                String preview = new String(bytes, UTF_8);
                if (!preview.startsWith("diff --git ")) {
                    throw KernelProblem.invalid("Expected a Git diff");
                }
                String encoded = Arrays.equals(preview.getBytes(UTF_8), bytes) ? null : Base64.getEncoder().encodeToString(bytes);
                var authors = distinctIds(input.authorIds(), "Patch authors are required");
                var graph = KernelStore.graphForRun(connection, projectId, runId);
                for (String id : authors) {
                    if (graph.agents().stream().noneMatch(agent -> id.equals(agent.path("id").stringValue()))) {
                        throw KernelProblem.invalid("Patch authors must belong to the project graph");
                    }
                }
                var patch = new Patch(state.pair().patchVersion() + 1, run.gitBase(), input.branch(), contentHash(bytes),
                    preview, encoded, authors);
                state.patches().add(patch);
                state.invalidateRound();
                return patch;
            });
    }

    public CheckOutcome recordReport(String projectId, String runId, RecordReport input) {
        return update(projectId, runId, input.commandId(), "acceptance.check_recorded", input, CheckOutcome.class,
            (connection, run, state) -> {
                state.requireCurrent(input.pair());
                requireText(input.checkId(), "Check ID is required");
                requireText(input.observation(), "Check observation is required");
                requireText(input.artifactRef(), "Report reference is required");
                if (!List.of("passed", "failed", "unavailable").contains(Objects.toString(input.status(), ""))) {
                    throw KernelProblem.invalid("Invalid check status");
                }
                if (state.criteria().getLast().items().stream().noneMatch(item -> item.id().equals(input.criterionId()))) {
                    throw KernelProblem.invalid("Criterion does not belong to this version");
                }
                if (state.reports().stream().anyMatch(report -> report.checkId().equals(input.checkId()))) {
                    throw KernelProblem.conflict("duplicate_check", "Check report already exists");
                }
                var report = new Report(input.pair(), input.criterionId(), input.checkId(), input.status(),
                    input.observation(), input.artifactRef());
                state.reports().add(report);
                String admission = state.admission();
                if (!ADMITTED.equals(admission)) {
                    state.invalidateRound();
                }
                return new CheckOutcome(report, admission);
            });
    }

    public Round openRound(String projectId, String runId, OpenRound input) {
        return update(projectId, runId, input.commandId(), "acceptance.review_opened", input, Round.class,
            (connection, run, state) -> {
                state.requireCurrent(input.pair());
                if (!ADMITTED.equals(state.admission())) {
                    throw KernelProblem.conflict("patch_not_admitted", "Patch and criteria have not passed mandatory checks");
                }
                var reviewers = distinctIds(input.reviewerIds(), "Reviewers are required");
                if (reviewers.size() < 2 || reviewers.size() > 3) {
                    throw KernelProblem.invalid("A round requires two or three reviewers");
                }
                if (state.patches().getLast().authorIds().containsAll(reviewers)) {
                    throw KernelProblem.invalid("A round requires a non-author reviewer");
                }
                var previous = state.activeRound();
                if (previous != null) {
                    if (!OPEN.equals(previous.state()) || !previous.id().equals(input.replaceRoundId())) {
                        throw KernelProblem.conflict("round_exists", "A review round already exists for this pair");
                    }
                    state.replaceLast(withState(previous, "replaced"));
                } else if (input.replaceRoundId() != null) {
                    throw closedRound();
                }

                var graph = KernelStore.graphForRun(connection, projectId, runId);
                reviewers.forEach(id -> requireEligible(graph, id));
                var assignments = new ArrayList<Reviewer>();
                for (String id : reviewers) {
                    var session = new KernelModels.Session(UUID.randomUUID().toString(), runId, id);
                    KernelStore.insertSession(connection, projectId, session);
                    assignments.add(new Reviewer(id, session.id()));
                }
                var round = new Round(UUID.randomUUID().toString(), input.pair(), 2, List.copyOf(assignments), List.of(), OPEN);
                state.rounds().add(round);
                return round;
            });
    }

    public ReviewContext reviewContext(String projectId, String runId, String roundId, String sessionId) {
        ensureInstalled();
        return kernel.database().read(connection -> {
            KernelStore.run(connection, projectId, runId);
            var state = read(connection, projectId, runId);
            var round = state.activeRound();
            if (round == null || !round.id().equals(roundId)) {
                throw closedRound();
            }
            var reviewer = reviewer(round, sessionId);
            requireEligible(KernelStore.graphForRun(connection, projectId, runId), reviewer.agentId());
            boolean hasVoted = round.votes().stream().anyMatch(vote -> vote.agentId().equals(reviewer.agentId()));
            return new ReviewContext(round.id(), round.pair(), reviewer, state.criteria().getLast(), state.patches().getLast(),
                state.reports().stream().filter(report -> round.pair().equals(report.pair())).toList(),
                hasVoted ? round.votes() : List.of());
        });
    }

    public Round vote(String projectId, String runId, String roundId, CastVote input) {
        return update(projectId, runId, input.commandId(), "acceptance.review_vote", new RoundVote(roundId, input), Round.class,
            (connection, run, state) -> {
                var round = state.activeRound();
                if (round == null || !round.id().equals(roundId) || !OPEN.equals(round.state())) {
                    throw closedRound();
                }
                var reviewer = reviewer(round, input.sessionId());
                if (round.votes().stream().anyMatch(vote -> vote.agentId().equals(reviewer.agentId()))) {
                    throw KernelProblem.conflict("duplicate_vote", "Reviewer already voted in this round");
                }
                if (!List.of("approve", "return").contains(Objects.toString(input.decision(), ""))) {
                    throw KernelProblem.invalid("Invalid review decision");
                }
                requireText(input.reason(), "Review reason is required");
                var graph = KernelStore.graphForRun(connection, projectId, runId);
                requireEligible(graph, reviewer.agentId());

                var votes = new ArrayList<>(round.votes());
                boolean author = state.patches().getLast().authorIds().contains(reviewer.agentId());
                votes.add(new Vote(reviewer.agentId(), reviewer.sessionId(), input.decision(), input.reason(), author));
                String outcome = OPEN;
                if (votes.size() == round.reviewers().size()) {
                    round.reviewers().forEach(entry -> requireEligible(graph, entry.agentId()));
                    var positive = votes.stream().filter(vote -> "approve".equals(vote.decision())).toList();
                    outcome = positive.size() >= round.threshold() && positive.stream().anyMatch(vote -> !vote.author())
                        ? ACCEPTED : "returned";
                }
                var updated = new Round(round.id(), round.pair(), round.threshold(), round.reviewers(), List.copyOf(votes), outcome);
                state.replaceLast(updated);
                return updated;
            });
    }

    public Application apply(String projectId, String runId, ConfirmApply input) {
        requireText(input.commandId(), "Command ID is required");
        if (input.commandId().length() > 200) {
            throw KernelProblem.invalid("Command ID is too long");
        }
        if (!input.confirmed()) {
            throw KernelProblem.invalid("Patch application requires owner confirmation");
        }
        ensureInstalled();
        String applicationId = UUID.randomUUID().toString();
        ACTIVE_APPLICATIONS.add(applicationId);
        try {
            return applyReserved(projectId, runId, input, applicationId);
        } finally {
            ACTIVE_APPLICATIONS.remove(applicationId);
        }
    }

    private Application applyReserved(String projectId, String runId, ConfirmApply input, String applicationId) {
        var reservation = kernel.database().write(connection -> {
            var project = KernelStore.project(connection, projectId);
            KernelStore.run(connection, projectId, runId);
            var prior = findAttempt(connection, projectId, runId, input.commandId());
            if (prior != null) {
                if (!prior.pair().equals(input.pair()) || !Objects.equals(prior.roundId(), input.roundId())) {
                    throw KernelProblem.conflict("command_id_conflict", "Command ID already used with different content");
                }
                return new Reservation(view(prior), null, null);
            }
            requireWritable(currentAttempt(connection, projectId, runId));
            String counterpart = ComparisonStore.counterpart(connection, projectId, runId);
            if (counterpart != null) {
                requireWritable(currentAttempt(connection, projectId, counterpart));
            }
            var state = read(connection, projectId, runId);
            state.requireCurrent(input.pair());
            if (input.roundId() == null) {
                if (!input.pair().equals(reviewedPair(connection, projectId, runId, state))) {
                    throw KernelProblem.conflict("patch_not_reviewed", "Эта версия патча больше не доступна для применения из отчёта.");
                }
            } else {
                var round = state.activeRound();
                if (round == null || !round.id().equals(input.roundId()) || !ACCEPTED.equals(round.state())
                        || !ADMITTED.equals(state.admission())) {
                    throw KernelProblem.conflict("round_not_accepted", "This patch and criteria need an accepted review round");
                }
                var graph = KernelStore.graphForRun(connection, projectId, runId);
                round.reviewers().forEach(entry -> requireEligible(graph, entry.agentId()));
            }
            var pending = new Application(applicationId, input.pair(), input.roundId(), "applying", "Applying accepted patch");
            execute(connection, """
                INSERT INTO acceptance_applies(project_id, run_id, command_id, content) VALUES (?, ?, ?, ?)
                """, projectId, runId, input.commandId(), JSON.writeValueAsString(pending));
            appendAttempt(connection, projectId, runId, "acceptance.apply_reserved", pending);
            return new Reservation(pending, project.directory(), state.patches().getLast());
        });
        if (reservation.patch() == null) {
            return reservation.application();
        }

        var result = worktreeApplier.apply(reservation.directory(), reservation.patch());
        var pending = reservation.application();
        var finished = new Application(pending.id(), pending.pair(), pending.roundId(), result.state(), result.message());
        return kernel.database().write(connection -> {
            execute(connection, """
                UPDATE acceptance_applies SET content = ? WHERE project_id = ? AND run_id = ? AND command_id = ?
                """, JSON.writeValueAsString(finished), projectId, runId, input.commandId());
            appendAttempt(connection, projectId, runId, "acceptance.apply_finished", finished);
            return finished;
        });
    }

    private static Pair reviewedPair(Connection c, String project, String run, State state) throws SQLException {
        var pair = state.pair();
        if (!ADMITTED.equals(state.admission()) || state.rounds().stream().anyMatch(round -> pair.equals(round.pair()))) return null;
        String checkId = RunDelegation.approvedCheck(c, project, run, pair);
        if (checkId == null) return null;
        var latest = state.latestReport(pair, RunDelegation.CRITERION);
        return latest != null && checkId.equals(latest.checkId()) && "passed".equals(latest.status()) ? pair : null;
    }

    private static void appendAttempt(Connection connection, String projectId, String runId, String event,
                                      Application application) throws SQLException {
        KernelStore.appendEvent(connection, projectId, event, JSON.createObjectNode().put("runId", runId)
            .set("result", JSON.valueToTree(application)));
    }

    private static Application currentAttempt(Connection connection, String projectId, String runId) throws SQLException {
        return one(connection, """
            SELECT content FROM acceptance_applies WHERE project_id = ? AND run_id = ? ORDER BY rowid DESC LIMIT 1
            """, row -> JSON.readValue(row.getString(1), Application.class), projectId, runId);
    }

    private static Application findAttempt(Connection connection, String projectId, String runId, String commandId)
            throws SQLException {
        return one(connection, """
            SELECT content FROM acceptance_applies WHERE project_id = ? AND run_id = ? AND command_id = ?
            """, row -> JSON.readValue(row.getString(1), Application.class), projectId, runId, commandId);
    }

    static boolean applying(Connection c, String projectId) throws SQLException {
        if (ACTIVE_APPLICATIONS.isEmpty() || !KernelRouting.hasTable(c, "acceptance_applies")) return false;
        return KernelDatabase.list(c, """
            SELECT json_extract(content,'$.id') FROM acceptance_applies
            WHERE project_id=? AND json_extract(content,'$.state')='applying'
            """, row -> row.getString(1), projectId).stream().anyMatch(ACTIVE_APPLICATIONS::contains);
    }

    private static Application view(Application application) {
        if (application == null) {
            return null;
        }
        if ("applying".equals(application.state()) && !ACTIVE_APPLICATIONS.contains(application.id())) {
            return new Application(application.id(), application.pair(), application.roundId(), "unknown",
                "Application stopped before its result was recorded");
        }
        return application;
    }

    private static void requireWritable(Application attempt) {
        var application = view(attempt);
        if (application == null || "conflict".equals(application.state())) {
            return;
        }
        throw KernelProblem.conflict("application_" + application.state(), application.message());
    }

    private record Reservation(Application application, String directory, Patch patch) {}

    private <T> T update(String projectId, String runId, String commandId, String event, Object input, Class<T> resultType,
                         Mutation<T> mutation) {
        ensureInstalled();
        return kernel.command(projectId, commandId, event, new RunCommand(runId, input), resultType, (connection, project) -> {
            var run = KernelStore.run(connection, projectId, runId);
            requireWritable(currentAttempt(connection, projectId, runId));
            var state = read(connection, projectId, runId);
            T result = mutation.apply(connection, run, state);
            save(connection, projectId, runId, state);
            var eventData = JSON.createObjectNode().put("runId", runId);
            if (result instanceof Patch patch) {
                eventData.put("patchVersion", patch.version()).put("contentHash", patch.contentHash());
            } else {
                eventData.set("result", JSON.valueToTree(result));
            }
            KernelStore.appendEvent(connection, projectId, event, eventData);
            return result;
        });
    }

    synchronized void ensureInstalled() {
        if (!installed) {
            kernel.database().write(connection -> {
                execute(connection, """
                    CREATE TABLE IF NOT EXISTS acceptance_runs (
                        project_id TEXT NOT NULL,
                        run_id TEXT NOT NULL,
                        content TEXT NOT NULL,
                        PRIMARY KEY(project_id, run_id),
                        FOREIGN KEY(project_id, run_id) REFERENCES runs(project_id, id)
                    )
                    """);
                execute(connection, """
                    CREATE TABLE IF NOT EXISTS acceptance_applies (
                        project_id TEXT NOT NULL,
                        run_id TEXT NOT NULL,
                        command_id TEXT NOT NULL,
                        content TEXT NOT NULL,
                        PRIMARY KEY(project_id, run_id, command_id),
                        FOREIGN KEY(project_id, run_id) REFERENCES acceptance_runs(project_id, run_id)
                    )
                    """);
                execute(connection, "CREATE INDEX IF NOT EXISTS acceptance_owner_pending ON acceptance_runs(project_id, run_id, "
                    + PENDING_COLUMNS + ") WHERE " + PENDING_PAIR);
                return null;
            });
            installed = true;
        }
    }

    static void checkCriteria(List<Criterion> criteria) {
        if (criteria == null || criteria.isEmpty()) {
            throw KernelProblem.invalid("At least one mandatory criterion is required");
        }
        var ids = new HashSet<String>();
        for (var item : criteria) {
            if (item == null) {
                throw KernelProblem.invalid("Invalid mandatory criterion");
            }
            requireText(item.id(), "Criterion ID is required");
            requireText(item.expected(), "Expected result is required");
            requireText(item.method(), "Check method is required");
            if (!ids.add(item.id())) {
                throw KernelProblem.invalid("Criterion IDs must be unique");
            }
        }
    }

    static void requireCheckCandidate(Connection c, String project, String run, long patchVersion, Long criteriaVersion)
            throws SQLException {
        requireWritable(currentAttempt(c, project, run));
        var pair = new Pair(patchVersion, criteriaVersion == null ? 0 : criteriaVersion);
        if (!read(c, project, run).pair().equals(pair)) {
            throw KernelProblem.conflict("acceptance_version_conflict", "Patch or criteria changed before verification");
        }
    }

    static void requireCurrentReport(Connection connection, String projectId, String runId, Pair pair,
                                     String criterion, String checkId) throws SQLException {
        var state = read(connection, projectId, runId);
        state.requireCurrent(pair);
        requireWritable(currentAttempt(connection, projectId, runId));
        var latest = state.latestReport(pair, criterion);
        if (latest == null || !checkId.equals(latest.checkId())) {
            throw KernelProblem.conflict("check_superseded", "A later report replaced the reviewed check");
        }
    }

    static void seedCriteria(Connection connection, String projectId, String runId, List<Criterion> criteria)
            throws SQLException {
        var state = read(connection, projectId, runId);
        state.criteria().add(new Criteria(1, List.copyOf(criteria)));
        save(connection, projectId, runId, state);
    }

    private static void save(Connection connection, String projectId, String runId, State state) throws SQLException {
        execute(connection, """
                INSERT INTO acceptance_runs(project_id, run_id, content) VALUES (?, ?, ?)
                ON CONFLICT(project_id, run_id) DO UPDATE SET content = excluded.content
                """, projectId, runId, JSON.writeValueAsString(state));
    }

    private static State read(Connection connection, String projectId, String runId) throws SQLException {
        var existing = one(connection, "SELECT content FROM acceptance_runs WHERE project_id = ? AND run_id = ?",
            row -> JSON.readValue(row.getString(1), State.class), projectId, runId);
        return existing != null ? existing
            : new State(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
    }

    private static void requireEligible(KernelModels.Graph graph, String agentId) {
        boolean eligible = graph.agents().stream().filter(agent -> agentId.equals(agent.path("id").stringValue()))
            .anyMatch(agent -> agent.path("permissions").valueStream().anyMatch(grant -> "vote".equals(grant.stringValue())));
        if (!eligible) {
            throw KernelProblem.conflict("reviewer_ineligible", "Reviewer does not have permission to vote");
        }
    }

    private static List<String> distinctIds(List<String> values, String problem) {
        if (values == null || values.isEmpty()) {
            throw KernelProblem.invalid(problem);
        }
        values.forEach(id -> requireText(id, problem));
        if (new HashSet<>(values).size() != values.size()) {
            throw KernelProblem.invalid("Agent IDs must be unique");
        }
        return List.copyOf(values);
    }

    private static void checkRevision(Long expected, long current) {
        if (expected == null || expected != current) {
            throw KernelProblem.conflict("acceptance_version_conflict", "Acceptance version has changed");
        }
    }

    private static void requireText(String value, String message) {
        if (value == null || value.isBlank()) {
            throw KernelProblem.invalid(message);
        }
    }

    static byte[] patchBytes(String diff, String encoded) {
        if ((diff == null) == (encoded == null)) {
            throw KernelProblem.invalid("Provide exactly one patch representation");
        }
        byte[] bytes;
        if (encoded == null) {
            bytes = diff.getBytes(UTF_8);
        } else {
            if (encoded.length() > (PATCH_LIMIT + 2) / 3 * 4) {
                throw KernelProblem.invalid("Patch exceeds 8 MiB");
            }
            try {
                bytes = Base64.getDecoder().decode(encoded);
            } catch (IllegalArgumentException invalid) {
                throw KernelProblem.invalid("Patch encoding must be Base64");
            }
        }
        if (bytes.length > PATCH_LIMIT) {
            throw KernelProblem.invalid("Patch exceeds 8 MiB");
        }
        return bytes;
    }

    private static Reviewer reviewer(Round round, String sessionId) {
        return round.reviewers().stream().filter(entry -> entry.sessionId().equals(sessionId))
            .findFirst().orElseThrow(() -> KernelProblem.invalid("Vote must come from the assigned review session"));
    }

    private static String contentHash(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static Round withState(Round round, String status) {
        return new Round(round.id(), round.pair(), round.threshold(), round.reviewers(), round.votes(), status);
    }

    private static KernelProblem closedRound() {
        return KernelProblem.conflict("round_closed", "Review round is closed");
    }

    private record RunCommand(String runId, Object command) {}
    private record RoundVote(String roundId, CastVote vote) {}

    @FunctionalInterface
    private interface Mutation<T> {
        T apply(Connection connection, KernelModels.Run run, State state) throws SQLException;
    }

    private record State(List<Criteria> criteria, List<Patch> patches, List<Report> reports, List<Round> rounds) {
        Pair pair() {
            return new Pair(patches.isEmpty() ? 0 : patches.getLast().version(), criteria.isEmpty() ? 0 : criteria.getLast().version());
        }

        void requireCurrent(Pair requested) {
            var current = pair();
            if (!current.equals(requested) || current.patchVersion() == 0 || current.criteriaVersion() == 0) {
                throw KernelProblem.conflict("acceptance_version_conflict", "Patch or criteria version has changed");
            }
        }

        Report latestReport(Pair pair, String criterion) {
            return reports.reversed().stream().filter(r -> pair.equals(r.pair()) && criterion.equals(r.criterionId()))
                .findFirst().orElse(null);
        }

        Snapshot snapshot(Application application, Pair reviewedPair) {
            return new Snapshot(List.copyOf(criteria), List.copyOf(patches), List.copyOf(reports), List.copyOf(rounds),
                admission(), application, reviewedPair);
        }

        String admission() {
            var current = pair();
            if (current.criteriaVersion() == 0 || current.patchVersion() == 0) {
                return "waiting";
            }
            var latest = new HashMap<String, String>();
            reports.stream().filter(report -> current.equals(report.pair()))
                .forEach(report -> latest.put(report.criterionId(), report.status()));
            if (latest.containsValue("failed")) {
                return "changes_required";
            }
            return criteria.getLast().items().stream().allMatch(item -> "passed".equals(latest.get(item.id()))) ? ADMITTED : "waiting";
        }

        Round activeRound() {
            if (rounds.isEmpty()) {
                return null;
            }
            var round = rounds.getLast();
            return round.pair().equals(pair()) && !List.of("invalidated", "replaced").contains(round.state()) ? round : null;
        }

        void invalidateRound() {
            if (!rounds.isEmpty()) {
                var round = rounds.getLast();
                if (OPEN.equals(round.state()) || ACCEPTED.equals(round.state())) {
                    replaceLast(withState(round, "invalidated"));
                }
            }
        }

        void replaceLast(Round round) {
            rounds.set(rounds.size() - 1, round);
        }
    }
}
