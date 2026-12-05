package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.list;

import dev.graphharness.turn.TurnLoop;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

final class TurnObservationStore {
    private static final String WORKER = UUID.randomUUID().toString();
    private static final JsonMapper JSON = new JsonMapper();
    private static final Logger LOG = LoggerFactory.getLogger(TurnObservationStore.class);
    private static final Set<String> KNOWN_STATES = Set.of(
        "ok", "reply", "completed", "running", "outcome_unknown", "permission_denied", "invalid_response",
        "tool_error", "mcp_unavailable", "mcp_tool_error", "mcp_result_limit", "cancelled", "unsupported_route",
        "deadline_exceeded", "gateway_unavailable", "invalid_request", "context_too_large", "budget_exhausted",
        "budget_policy_missing", "budget_unverifiable", "gateway_busy", "rate_limited", "auth_required",
        "request_in_progress", "id_conflict", "upstream_unavailable", "output_limit", "continuation_unavailable",
        "model_refusal", "turn_limit"
    );
    private final KernelStore store;
    private boolean initialized;

    TurnObservationStore(KernelStore store) {
        this.store = store;
    }

    record Correlation(String traceId, String projectId, String runId, String agentId, String sessionId,
                       String connectionId, String model, Instant startedAt) {}
    record Span(String id, String parentId, String kind, String tool, String state, String dispatch,
                Instant startedAt, long latencyMs, TurnLoop.Telemetry telemetry) {}
    record Trace(Correlation context, String state, Long latencyMs, List<Span> spans) {}
    record GatewaySpan(Correlation context, Span span) {}
    record CheckTrace(long sequence, String checkId, String criterionId, int patchVersion,
                      int criteriaVersion, String state) {}

    private synchronized void initialize() {
        if (initialized) return;
        store.database().write(connection -> {
            execute(connection, """
                CREATE TABLE IF NOT EXISTS observation_traces (
                  id TEXT PRIMARY KEY, project_id TEXT NOT NULL, run_id TEXT NOT NULL,
                  started_ms INTEGER NOT NULL, worker TEXT NOT NULL, context TEXT NOT NULL,
                  state TEXT NOT NULL, latency_ms INTEGER
                )
                """);
            execute(connection, """
                CREATE TABLE IF NOT EXISTS observation_spans (
                  id TEXT PRIMARY KEY, trace_id TEXT NOT NULL REFERENCES observation_traces(id),
                  kind TEXT NOT NULL, content TEXT NOT NULL
                )
                """);
            execute(connection, "CREATE INDEX IF NOT EXISTS trace_run ON observation_traces(project_id, run_id)");
            execute(connection, "CREATE INDEX IF NOT EXISTS span_trace ON observation_spans(trace_id)");
            execute(connection, """
                UPDATE observation_traces SET state='outcome_unknown'
                WHERE worker<>? AND state='running'
                """, WORKER);
            return null;
        });
        initialized = true;
    }

    Correlation begin(TurnLoop.Scope scope, TurnLoop.Route route) {
        initialize();
        var trace = new Correlation(UUID.randomUUID().toString(), scope.projectId(), scope.runId(), scope.agentId(),
            scope.sessionId(), route == null ? null : route.connectionId(), route == null ? null : route.model(),
            Instant.now());
        store.database().write(connection -> {
            execute(connection, """
                INSERT INTO observation_traces(id, project_id, run_id, started_ms, worker, context, state)
                VALUES (?, ?, ?, ?, ?, ?, 'running')
                """, trace.traceId(), trace.projectId(), trace.runId(), trace.startedAt().toEpochMilli(),
                WORKER, JSON.writeValueAsString(trace));
            return null;
        });
        return trace;
    }

    void gateway(Correlation trace, TurnLoop.Trace call) {
        var requestId = call.requestId().toString();
        append(trace, new Span(requestId, trace.traceId(), "gateway", null, safeState(call.state()),
            call.dispatch(), call.startedAt(), call.latencyMs(), call.telemetry()));
    }

    void tool(Correlation trace, TurnLoop.ToolTrace tool) {
        String kind = tool.name() != null && tool.name().startsWith("mcp_") ? "mcp" : "tool";
        append(trace, new Span(UUID.randomUUID().toString(), tool.requestId().toString(), kind,
            tool.name(), safeState(tool.state()), null, tool.startedAt(), tool.latencyMs(), null));
    }

    private void append(Correlation trace, Span span) {
        store.database().write(connection -> {
            execute(connection, """
                INSERT OR IGNORE INTO observation_spans(id, trace_id, kind, content) VALUES (?, ?, ?, ?)
                """, span.id(), trace.traceId(), span.kind(), JSON.writeValueAsString(span));
            return null;
        });
        LOG.atInfo().addKeyValue("trace_id", trace.traceId()).addKeyValue("span_id", span.id())
            .addKeyValue("parent_id", span.parentId()).addKeyValue("project_id", trace.projectId())
            .addKeyValue("run_id", trace.runId()).addKeyValue("session_id", trace.sessionId())
            .addKeyValue("kind", span.kind()).addKeyValue("state", span.state())
            .addKeyValue("latency_ms", span.latencyMs()).log("kernel.span");
    }

    static void finish(Connection connection, Correlation trace, String outcome, long latencyMs) throws SQLException {
        if (trace == null) return;
        execute(connection, "UPDATE observation_traces SET state=?, latency_ms=? WHERE id=?",
            safeState(outcome), latencyMs, trace.traceId());
    }

    static ComparisonModels.TurnTiming measuredTime(Connection c, String projectId, String runId) throws SQLException {
        if (!KernelRouting.hasTable(c, "observation_traces")) return null;
        return KernelDatabase.one(c, """
            SELECT SUM(latency_ms), COUNT(latency_ms), COUNT(*)
            FROM observation_traces WHERE project_id=? AND run_id=?
            HAVING COUNT(latency_ms)>0
            """, row -> new ComparisonModels.TurnTiming(row.getLong(1), row.getLong(2), row.getLong(3)),
            projectId, runId);
    }

    List<Trace> traces(String projectId, String runId) {
        initialize();
        return store.database().read(connection -> {
            KernelStore.run(connection, projectId, runId);
            return list(connection, """
                SELECT context, state, latency_ms FROM observation_traces
                WHERE project_id=? AND run_id=? ORDER BY started_ms
                """, row -> {
                    var context = JSON.readValue(row.getString("context"), Correlation.class);
                    var spans = list(connection, """
                        SELECT content FROM observation_spans WHERE trace_id=? ORDER BY rowid
                        """, span -> JSON.readValue(span.getString(1), Span.class), context.traceId());
                    long latency = row.getLong("latency_ms");
                    Long duration = row.wasNull() ? null : latency;
                    return new Trace(context, row.getString("state"), duration, spans);
                }, projectId, runId);
        });
    }

    List<CheckTrace> checks(String projectId, String runId) {
        return store.database().read(connection -> {
            KernelStore.run(connection, projectId, runId);
            return list(connection, """
                SELECT sequence, content FROM events WHERE project_id=? AND type='acceptance.check_recorded'
                AND json_extract(content,'$.runId')=? ORDER BY sequence
                """, row -> {
                    var report = JSON.readTree(row.getString("content")).path("result").path("report");
                    var pair = report.path("pair");
                    return new CheckTrace(row.getLong("sequence"), report.path("checkId").asString(""),
                        report.path("criterionId").asString(""), pair.path("patchVersion").asInt(),
                        pair.path("criteriaVersion").asInt(), report.path("status").asString(""));
                }, projectId, runId);
        });
    }

    private static String safeState(String state) {
        return state != null && KNOWN_STATES.contains(state) ? state : "error";
    }

    List<GatewaySpan> gatewaySpans() {
        initialize();
        return store.database().read(connection -> list(connection, """
            SELECT t.context, s.content FROM observation_spans s JOIN observation_traces t ON t.id=s.trace_id
            WHERE s.kind='gateway' ORDER BY t.started_ms, s.rowid
            """, row -> new GatewaySpan(JSON.readValue(row.getString(1), Correlation.class),
                JSON.readValue(row.getString(2), Span.class))));
    }
}
