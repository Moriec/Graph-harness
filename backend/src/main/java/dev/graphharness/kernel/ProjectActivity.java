package dev.graphharness.kernel;

import java.sql.Connection;
import java.sql.SQLException;

final class ProjectActivity {
    private ProjectActivity() {}

    // All reservations and the detach decision take the SQLite write lock. Rows owned by
    // a previous service process represent interrupted work and cannot still touch the folder.
    static boolean busy(Connection c, String project) throws SQLException {
        return reserved(c, project, "board_sessions", "status='running'", BoardSessions.WORKER)
            || reserved(c, project, "session_turns", "state='running'", TurnJournal.WORKER)
            || reserved(c, project, "run_delegations", "json_extract(content,'$.state') IN ('queued','dispatching','developing','planning_check','awaiting_check_approval','checking','reviewing','collecting','aggregating','voting')",
                RunDelegation.WORKER)
            || reserved(c, project, "command_reviews", "json_extract(content,'$.state') IN ('reviewing','allowed','executing')",
                CommandGate.WORKER)
            || AcceptanceStore.applying(c, project) || OwnerChannel.sendingProjectNotice(c, project);
    }

    private static boolean reserved(Connection c, String project, String table, String condition, String worker)
            throws SQLException {
        return KernelRouting.hasTable(c, table) && KernelDatabase.one(c,
            "SELECT 1 FROM " + table + " WHERE project_id=? AND worker=? AND " + condition + " LIMIT 1",
            row -> true, project, worker) != null;
    }
}
