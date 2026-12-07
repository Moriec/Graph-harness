package dev.graphharness.kernel;

import dev.graphharness.turn.TurnLoop.Call;
import dev.graphharness.turn.TurnLoop.Scope;
import dev.graphharness.turn.TurnLoop.Tool;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
final class PersonalTools implements AgentCapability {
    static final String SCHEDULE = "personal_schedule";
    static final String CALENDAR_READ = "personal_calendar_read";
    static final String CALENDAR_PROPOSE = "personal_calendar_propose";
    static final String REMINDERS = "personal_reminders";

    private static final JsonMapper JSON = new JsonMapper();
    private static final Map<String, Object> DATE_TIME = Map.of("type", "string", "format", "date-time");
    private static final Map<String, Object> ZONE = text(100);
    private static final List<PermissionTool> TOOLS = List.of(
        tool(SCHEDULE, "schedule_next", "Read the next class from the configured external timetable. Omit after to start now.",
            Map.of("after", DATE_TIME)),
        tool(CALENDAR_READ, "calendar_events", "Read events from the owner's configured calendar within an exact time window.",
            Map.of("from", DATE_TIME, "until", DATE_TIME, "zone", ZONE), "from", "until", "zone"),
        tool(CALENDAR_READ, "calendar_free_slot", "Find the first free interval on the owner's configured calendar.",
            Map.of("from", DATE_TIME, "until", DATE_TIME, "zone", ZONE,
                "durationMinutes", Map.of("type", "integer", "minimum", 1, "maximum", 720)),
            "from", "until", "zone", "durationMinutes"),
        tool(CALENDAR_PROPOSE, "calendar_propose_event",
            "Prepare an event proposal with the exact title, start, end and time zone. Ask the owner to open their personal conversation in Electron, review the exact draft and confirm it there. This tool only prepares the draft.",
            Map.of("summary", text(500), "startsAt", DATE_TIME, "endsAt", DATE_TIME, "zone", ZONE),
            "summary", "startsAt", "endsAt", "zone"),
        tool(REMINDERS, "reminder_create",
            "Schedule a single reminder in the bound Telegram chat. Supply the owner's exact local time (YYYY-MM-DDTHH:mm) and IANA time zone.",
            Map.of("text", text(1000), "localTime", text(32), "zone", ZONE), "text", "localTime", "zone"),
        tool(REMINDERS, "reminder_list", "List up to 20 pending reminders in the bound Telegram chat.", Map.of()),
        tool(REMINDERS, "reminder_cancel", "Cancel a pending reminder by its exact ID.",
            Map.of("id", text(200)), "id"));

    private final KernelStore store;
    private final ScheduleLookup schedule;
    private final CalendarConnection calendar;
    private final CalendarDrafts drafts;
    private final OwnerChannel channel;

    PersonalTools(KernelStore store, ScheduleLookup schedule, CalendarConnection calendar, CalendarDrafts drafts,
                  OwnerChannel channel) {
        this.store = store;
        this.schedule = schedule;
        this.calendar = calendar;
        this.drafts = drafts;
        this.channel = channel;
    }

    @Override public List<Tool> tools(Context context) {
        // The turn service resolves the project and run from the stored session.
        if (!"personal".equals(context.project().kind()) || context.run() != null) {
            return List.of();
        }
        return TOOLS.stream().filter(tool -> hasGrant(context.agent(), tool.permission()))
            .map(PermissionTool::tool).toList();
    }

    @Override public String execute(Context context, Call call) {
        var tool = TOOLS.stream().filter(candidate -> candidate.tool().name().equals(call.name())).findFirst()
            .orElseThrow(SecurityException::new);
        var scope = context.scope();
        store.database().read(connection -> requireGrant(connection, context.project(), scope, tool.permission()));
        var args = JSON.valueToTree(call.arguments());
        if (!tool.properties().keySet().containsAll(call.arguments().keySet())) {
            throw new IllegalArgumentException("Unexpected personal tool argument");
        }
        for (String required : tool.required()) {
            if (!args.hasNonNull(required)) {
                throw new IllegalArgumentException("Missing personal tool argument");
            }
        }
        try {
            return JSON.writeValueAsString(switch (call.name()) {
                case "schedule_next" -> next(args);
                case "calendar_events" -> calendar.current().events(new OwnerCalendar.WindowInput(
                    text(args, "from", 60), text(args, "until", 60), text(args, "zone", 100)));
                case "calendar_free_slot" -> calendar.current().free(new OwnerCalendar.FreeInput(
                    text(args, "from", 60), text(args, "until", 60), text(args, "zone", 100),
                    duration(args.get("durationMinutes"))));
                case "calendar_propose_event" -> drafts.propose(scope, commandId(scope, call),
                    text(args, "summary", 500), text(args, "startsAt", 60), text(args, "endsAt", 60), text(args, "zone", 100));
                case "reminder_create" -> channel.remind(new OwnerChannel.NewReminder(commandId(scope, call),
                    text(args, "text", 1000), text(args, "localTime", 32), text(args, "zone", 100)), scope);
                case "reminder_list" -> channel.reminders().stream()
                    .filter(reminder -> List.of("scheduled", "queued").contains(reminder.status())).limit(20).toList();
                case "reminder_cancel" -> channel.cancelReminder(text(args, "id", 200), commandId(scope, call), scope);
                default -> throw new SecurityException();
            });
        } catch (KernelProblem problem) {
            return JSON.writeValueAsString(Map.of("code", problem.code, "message", problem.getMessage()));
        } catch (DateTimeException error) {
            throw new IllegalArgumentException("Invalid time", error);
        }
    }

    private Object next(JsonNode args) {
        var after = args.has("after") ? Instant.parse(text(args, "after", 60)) : Instant.now();
        var slot = schedule.next(after);
        return slot == null ? null : Map.of("text", slot.text(),
            "startsAt", DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(slot.startsAt()),
            "endsAt", DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(slot.endsAt()),
            "zone", slot.startsAt().getZone().getId());
    }

    static KernelModels.Graph requireGrant(Connection connection, KernelModels.Project project, Scope scope,
                                           String permission) throws SQLException {
        if (!project.id().equals(scope.projectId())) {
            throw new SecurityException();
        }
        var session = KernelStore.session(connection, project.id(), scope.sessionId());
        if (!session.isPersonalConversation(project) || !session.agentId().equals(scope.agentId())) {
            throw new SecurityException();
        }
        var graph = KernelStore.graph(connection, project.id());
        if (!Objects.equals(graph.entryAgentId(), scope.agentId())
                || graph.agents().stream().noneMatch(agent -> hasGrant(agent, permission))) {
            throw new SecurityException();
        }
        return graph;
    }

    static boolean hasGrant(JsonNode agent, String permission) {
        if (agent == null) return false;
        var permissions = agent.path("permissions");
        return permissions.isArray() && permissions.valueStream().anyMatch(value -> permission.equals(value.asString("")));
    }

    private static String commandId(Scope scope, Call call) {
        return UUID.nameUUIDFromBytes(("personal-tool:" + scope.sessionId() + ":" + call.callId())
            .getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static Map<String, Object> text(int limit) {
        return Map.of("type", "string", "minLength", 1, "maxLength", limit);
    }

    private static String text(JsonNode args, String key, int limit) {
        var value = args.path(key).asString("");
        if (!args.path(key).isString() || value.isBlank() || value.length() > limit) {
            throw new IllegalArgumentException("Invalid personal tool argument " + key);
        }
        return value;
    }

    private static int duration(JsonNode node) {
        if (!node.isInt() || node.intValue() < 1 || node.intValue() > 720) {
            throw new IllegalArgumentException("Invalid duration");
        }
        return node.intValue();
    }

    private static PermissionTool tool(String permission, String name, String description,
                                       Map<String, Object> properties, String... required) {
        var fields = List.of(required);
        return new PermissionTool(permission, new Tool(name, description, Map.of(
            "type", "object", "properties", properties, "required", fields, "additionalProperties", false)),
            properties, fields);
    }

    private record PermissionTool(String permission, Tool tool, Map<String, Object> properties, List<String> required) {}
}
