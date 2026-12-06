package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.list;
import static dev.graphharness.kernel.KernelDatabase.one;
import static dev.graphharness.kernel.KernelStore.appendEvent;
import static dev.graphharness.kernel.PersonalTools.CALENDAR_PROPOSE;

import dev.graphharness.turn.TurnLoop.Scope;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
final class CalendarDrafts {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Duration LIFETIME = Duration.ofMinutes(30);
    private final KernelStore store;
    private final OwnerCalendar calendar;

    CalendarDrafts(KernelStore store, OwnerCalendar calendar) {
        this.store = store;
        this.calendar = calendar;
    }

    Draft propose(Scope scope, String id, String summary, String start, String end, String zone) {
        String target = calendar.configuredTarget();
        var input = OwnerCalendar.validateEvent(new OwnerCalendar.EventInput(id, summary, start, end, zone, false));
        return store.command(scope.projectId(), id, "propose_calendar_event", input, Draft.class, (connection, project) -> {
            var graph = PersonalTools.requireGrant(connection, project, scope, CALENDAR_PROPOSE);
            var expires = Instant.now().plus(LIFETIME).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
            execute(connection, """
                INSERT INTO owner_calendar_drafts (id, project_id, session_id, agent_id, graph_revision,
                    calendar_target, expires_at, input)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, id, project.id(), scope.sessionId(), scope.agentId(), graph.revision(), target, expires.toEpochMilli(),
                JSON.writeValueAsString(input));
            appendEvent(connection, project.id(), "calendar.event_proposed", Map.of(
                "id", id, "sessionId", scope.sessionId()));
            return view(input, expires);
        });
    }

    List<Draft> pending(String requestedSession) {
        var personal = store.openPersonal();
        String session = requestedSession == null ? personal.personalSessionId() : requestedSession;
        return store.database().read(connection -> list(connection, """
            SELECT input, expires_at FROM owner_calendar_drafts
            WHERE project_id = ? AND session_id = ? AND result IS NULL AND expires_at > ?
            ORDER BY expires_at DESC LIMIT 20
            """, row -> view(input(row), Instant.ofEpochMilli(row.getLong("expires_at"))),
            personal.id(), session, Instant.now().toEpochMilli()));
    }

    synchronized OwnerCalendar.CalendarEvent confirm(String id, String requestedSession) {
        var personal = store.openPersonal();
        String session = requestedSession == null ? personal.personalSessionId() : requestedSession;
        var stored = store.database().read(connection -> read(connection, personal.id(), session, id));
        if (stored.result() != null) {
            return stored.result();
        }
        check(personal, session, stored);
        var input = stored.input();
        var event = calendar.create(new OwnerCalendar.EventInput(input.commandId(), input.summary(), input.startsAt(),
            input.endsAt(), input.zone(), true), () -> check(personal, session, stored));
        return store.database().write(connection -> {
            execute(connection, "UPDATE owner_calendar_drafts SET result = ? WHERE project_id = ? AND id = ?",
                JSON.writeValueAsString(event), personal.id(), id);
            appendEvent(connection, personal.id(), "calendar.event_created", Map.of(
                "id", id, "sessionId", session));
            return event;
        });
    }

    private void check(KernelModels.Project personal, String session, Stored stored) {
        if (!stored.expiresAt().isAfter(Instant.now())) {
            throw KernelProblem.conflict("calendar_proposal_expired", "Срок предложения истёк. Попросите создать новый черновик.");
        }
        var allowed = store.database().read(connection -> {
            var scope = new Scope(personal.id(), null, stored.agentId(), session, null);
            try {
                return PersonalTools.requireGrant(connection, personal, scope, CALENDAR_PROPOSE).revision()
                    == stored.graphRevision();
            } catch (SecurityException denied) {
                return false;
            }
        });
        if (!allowed || !calendar.configuredTarget().equals(stored.target())) {
            throw KernelProblem.conflict("calendar_proposal_stale",
                "Граф или календарь изменился. Проверьте права вершины и попросите создать новый черновик.");
        }
    }

    private static Stored read(Connection connection, String projectId, String session, String id) throws SQLException {
        var stored = one(connection, """
            SELECT agent_id, graph_revision, calendar_target, expires_at, input, result FROM owner_calendar_drafts
            WHERE project_id = ? AND session_id = ? AND id = ?
            """, row -> new Stored(row.getString("agent_id"), row.getLong("graph_revision"), row.getString("calendar_target"),
                Instant.ofEpochMilli(row.getLong("expires_at")), input(row),
                row.getString("result") == null ? null : JSON.readValue(row.getString("result"), OwnerCalendar.CalendarEvent.class)),
            projectId, session, id);
        if (stored == null) {
            throw KernelProblem.missing("Calendar proposal");
        }
        return stored;
    }

    private static OwnerCalendar.EventInput input(ResultSet row) throws SQLException {
        return JSON.readValue(row.getString("input"), OwnerCalendar.EventInput.class);
    }

    private static Draft view(OwnerCalendar.EventInput input, Instant expires) {
        var zone = ZoneId.of(input.zone());
        return new Draft(input.commandId(), input.summary(), localTime(input.startsAt(), zone),
            localTime(input.endsAt(), zone), input.zone(), expires, "waiting_for_owner");
    }

    private static String localTime(String instant, ZoneId zone) {
        return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(Instant.parse(instant).atZone(zone));
    }

    record Draft(String id, String summary, String startsAt, String endsAt, String zone, Instant expiresAt, String state) {}
    private record Stored(String agentId, long graphRevision, String target, Instant expiresAt,
                          OwnerCalendar.EventInput input, OwnerCalendar.CalendarEvent result) {}
}
