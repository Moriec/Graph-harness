package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.one;

import java.sql.Connection;
import java.sql.SQLException;

/** Cumulative board-state time, with one counter row per participating session. */
final class ComparisonTiming {
    private ComparisonTiming() {}

    record Durations(Long workMs, Long waitMs) {}

    static void initialize(Connection connection) throws SQLException {
        execute(connection, """
            CREATE TABLE IF NOT EXISTS comparison_timing_runs (
                project_id TEXT NOT NULL, run_id TEXT NOT NULL, stopped_ms INTEGER,
                PRIMARY KEY (project_id, run_id),
                FOREIGN KEY (project_id, run_id) REFERENCES runs(project_id, id)
            )
            """);
        execute(connection, """
            CREATE TABLE IF NOT EXISTS comparison_session_times (
                project_id TEXT NOT NULL, run_id TEXT NOT NULL, session_id TEXT NOT NULL,
                status TEXT NOT NULL, since_ms INTEGER NOT NULL,
                work_ms INTEGER DEFAULT 0, wait_ms INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (project_id, run_id, session_id),
                FOREIGN KEY (project_id, run_id) REFERENCES comparison_timing_runs(project_id, run_id)
            )
            """);
    }

    static void start(Connection c, String projectId, String runId) throws SQLException {
        execute(c, "INSERT INTO comparison_timing_runs(project_id, run_id) VALUES (?, ?)", projectId, runId);
    }

    static void stop(Connection c, String projectId, String runId, long now) throws SQLException {
        execute(c, "UPDATE comparison_timing_runs SET stopped_ms=? WHERE project_id=? AND run_id=? AND stopped_ms IS NULL",
            now, projectId, runId);
    }

    static void transition(Connection c, String projectId, String sessionId, String status, long now) throws SQLException {
        execute(c, """
            INSERT INTO comparison_session_times(project_id, run_id, session_id, status, since_ms)
            SELECT s.project_id, s.run_id, s.id, ?, ? FROM sessions s
            JOIN comparison_timing_runs r ON r.project_id=s.project_id AND r.run_id=s.run_id
            WHERE s.project_id=? AND s.id=? AND r.stopped_ms IS NULL
            ON CONFLICT(project_id, run_id, session_id) DO UPDATE SET
                work_ms=CASE
                    WHEN status='running' AND excluded.status='outcome_unknown' THEN NULL
                    WHEN status='running' THEN work_ms + MAX(0, excluded.since_ms - since_ms)
                    ELSE work_ms END,
                wait_ms=wait_ms + CASE WHEN status='waiting' THEN MAX(0, excluded.since_ms - since_ms) ELSE 0 END,
                since_ms=MAX(since_ms, excluded.since_ms), status=excluded.status
            WHERE status<>excluded.status
            """, status, now, projectId, sessionId);
    }

    static Durations read(Connection c, String projectId, String runId, long now) throws SQLException {
        var durations = one(c, """
            SELECT CASE WHEN COUNT(t.session_id)=COUNT(t.work_ms) THEN COALESCE(SUM(t.work_ms +
                      CASE WHEN t.status='running' THEN MAX(0, COALESCE(r.stopped_ms, ?) - t.since_ms) ELSE 0 END), 0)
                   END AS work_ms,
                   COALESCE(SUM(t.wait_ms +
                      CASE WHEN t.status='waiting' THEN MAX(0, COALESCE(r.stopped_ms, ?) - t.since_ms) ELSE 0 END), 0) AS wait_ms
            FROM comparison_timing_runs r LEFT JOIN comparison_session_times t
                ON t.project_id=r.project_id AND t.run_id=r.run_id
            WHERE r.project_id=? AND r.run_id=? GROUP BY r.project_id, r.run_id
            """, row -> {
                long work = row.getLong(1);
                return new Durations(row.wasNull() ? null : work, row.getLong(2));
            }, now, now, projectId, runId);
        return durations == null ? new Durations(null, null) : durations;
    }
}
