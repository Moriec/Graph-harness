package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelStore.requireText;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.net.URLEncoder;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
final class OwnerCalendar {
    private static final JsonMapper JSON = new JsonMapper();
    private final String calendarId;
    private final Transport transport;
    private final String target;

    @Autowired
    OwnerCalendar(GoogleCalendarHttp transport, @Value("${HARNESS_GOOGLE_CALENDAR_ID:}") String calendarId) {
        this(calendarId, transport::request);
    }

    OwnerCalendar(String calendarId, Transport transport) {
        this(calendarId, digest(calendarId), transport);
    }

    OwnerCalendar(String calendarId, String target, Transport transport) {
        this.target = target;
        this.calendarId = calendarId;
        this.transport = transport;
    }

    FreeSlot free(FreeInput request) {
        var window = window(request.from(), request.until(), request.zone());
        if (request.durationMinutes() == null || request.durationMinutes() < 1 || request.durationMinutes() > 720) {
            throw KernelProblem.invalid("Duration must be between 1 and 720 minutes");
        }
        var duration = Duration.ofMinutes(request.durationMinutes());
        Instant cursor = window.start();
        for (var interval : busy(window)) {
            if (!cursor.plus(duration).isAfter(interval.start())) {
                return new FreeSlot(cursor, cursor.plus(duration), window.zone().getId());
            }
            if (interval.end().isAfter(cursor)) {
                cursor = interval.end();
            }
        }
        var end = cursor.plus(duration);
        return end.isAfter(window.end()) ? null : new FreeSlot(cursor, end, window.zone().getId());
    }

    List<CalendarEvent> events(WindowInput request) {
        var range = window(request.from(), request.until(), request.zone());
        String path = calendarPath() + "/events?singleEvents=true&orderBy=startTime&maxResults=250&timeMin="
            + encode(range.start().toString()) + "&timeMax=" + encode(range.end().toString());
        String token = null;
        var events = new ArrayList<CalendarEvent>();
        var seen = new HashSet<String>();
        for (int page = 0; page < 4; page++) {
            var response = get("GET", path + (token == null ? "" : "&pageToken=" + encode(token)), null);
            requireSuccess(response);
            var items = response.body().path("items");
            if (!items.isArray()) {
                throw unavailable();
            }
            items.valueStream().map(OwnerCalendar::event).forEach(events::add);
            token = response.body().path("nextPageToken").asString("");
            if (token.isBlank()) {
                return List.copyOf(events);
            }
            if (!seen.add(token)) {
                throw unavailable();
            }
        }
        throw KernelProblem.invalid("Calendar window returned too many pages");
    }

    CalendarEvent create(EventInput request) {
        return create(request, () -> {});
    }

    CalendarEvent create(EventInput request, Runnable beforeWrite) {
        if (!Boolean.TRUE.equals(request.confirmed())) {
            throw KernelProblem.conflict("calendar_confirmation_required", "Confirm the exact calendar event before creating it");
        }
        var validated = validateEvent(request);
        var interval = new Window(Instant.parse(validated.startsAt()), Instant.parse(validated.endsAt()),
            ZoneId.of(validated.zone()));
        String id = digest("graph-harness-event\0" + calendarId + "\0" + request.commandId());
        String fingerprint = digest(JSON.writeValueAsString(List.of(request.summary(),
            interval.start().toString(), interval.end().toString(), interval.zone().getId())));
        String path = calendarPath() + "/events";
        var prior = find(path, id, fingerprint);
        if (prior != null) {
            return prior;
        }
        if (!busy(interval).isEmpty()) {
            var concurrent = find(path, id, fingerprint);
            if (concurrent != null) {
                return concurrent;
            }
            throw KernelProblem.conflict("calendar_slot_busy", "The confirmed calendar slot is no longer free");
        }
        var body = JSON.valueToTree(Map.of("id", id, "summary", request.summary(),
            "start", calendarDate(interval.start(), interval.zone()),
            "end", calendarDate(interval.end(), interval.zone()),
            "extendedProperties", Map.of("private", Map.of("harnessFingerprint", fingerprint))));
        beforeWrite.run();
        var response = get("POST", path + "?sendUpdates=none", body);
        if (response.status() == 409) {
            var concurrent = find(path, id, fingerprint);
            if (concurrent == null) {
                throw unavailable();
            }
            return concurrent;
        }
        requireSuccess(response);
        return verify(response.body(), fingerprint);
    }

    static EventInput validateEvent(EventInput request) {
        requireText(request.commandId(), "Calendar command ID is required");
        requireText(request.summary(), "Calendar event title is required");
        if (request.commandId().length() > 200 || request.summary().length() > 500) {
            throw KernelProblem.invalid("Calendar command ID or title is too long");
        }
        var interval = window(request.startsAt(), request.endsAt(), request.zone());
        return new EventInput(request.commandId(), request.summary(), interval.start().toString(),
            interval.end().toString(), interval.zone().getId(), request.confirmed());
    }

    boolean hasTarget() { return !calendarId.isBlank(); }

    String configuredTarget() {
        requireConfigured();
        return target;
    }

    private CalendarEvent find(String path, String id, String fingerprint) {
        var response = get("GET", path + "/" + id, null);
        if (response.status() == 404) {
            return null;
        }
        requireSuccess(response);
        return verify(response.body(), fingerprint);
    }

    private static CalendarEvent verify(JsonNode body, String fingerprint) {
        if (!fingerprint.equals(body.path("extendedProperties").path("private").path("harnessFingerprint").asString(""))) {
            throw KernelProblem.conflict("calendar_command_conflict", "Calendar command ID already used with different content");
        }
        return event(body);
    }

    private List<Interval> busy(Window window) {
        var body = JSON.valueToTree(Map.of("timeMin", window.start().toString(), "timeMax", window.end().toString(),
            "timeZone", window.zone().getId(), "items", List.of(Map.of("id", calendarId))));
        var response = get("POST", "/freeBusy", body);
        requireSuccess(response);
        var calendar = response.body().path("calendars").path(calendarId);
        if (calendar.isMissingNode() && "primary".equals(calendarId) && response.body().path("calendars").size() == 1) {
            // The provider may resolve "primary" to the account's concrete calendar ID.
            calendar = response.body().path("calendars").valueStream().findFirst().orElse(calendar);
        }
        if (!calendar.path("busy").isArray() || !calendar.path("errors").isEmpty()) {
            throw unavailable();
        }
        try {
            return calendar.path("busy").valueStream().map(item -> new Interval(Instant.parse(item.path("start").asString()),
                Instant.parse(item.path("end").asString()))).filter(value ->
                    value.end().isAfter(window.start()) && value.start().isBefore(window.end()))
                .sorted(Comparator.comparing(Interval::start)).toList();
        } catch (DateTimeException error) {
            throw unavailable();
        }
    }

    private String calendarPath() {
        requireConfigured();
        return "/calendars/" + encode(calendarId);
    }

    private Response get(String method, String path, JsonNode body) {
        requireConfigured();
        return transport.request(method, path, body);
    }

    private void requireConfigured() {
        if (calendarId.isBlank()) {
            throw new KernelProblem(HttpStatus.SERVICE_UNAVAILABLE, "calendar_not_configured", "Личный Google Calendar не настроен для службы.");
        }
    }

    private static Window window(String from, String until, String zone) {
        requireText(from, "Calendar start time is required");
        requireText(until, "Calendar end time is required");
        requireText(zone, "Calendar time zone is required");
        try {
            var start = Instant.parse(from);
            var end = Instant.parse(until);
            if (!end.isAfter(start) || end.isAfter(start.plus(Duration.ofDays(31)))) {
                throw KernelProblem.invalid("Calendar time window must be positive and no longer than 31 days");
            }
            return new Window(start, end, ZoneId.of(zone));
        } catch (DateTimeException error) {
            throw KernelProblem.invalid("Invalid calendar dates or time zone");
        }
    }

    private static Map<String, String> calendarDate(Instant instant, ZoneId zone) {
        return Map.of("dateTime", DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(instant.atZone(zone)), "timeZone", zone.getId());
    }

    private static CalendarEvent event(JsonNode json) {
        var start = json.path("start");
        var end = json.path("end");
        return new CalendarEvent(json.path("id").asString(), json.path("summary").asString(""),
            start.path("dateTime").asString(start.path("date").asString("")),
            end.path("dateTime").asString(end.path("date").asString("")),
            start.path("timeZone").asString(null));
    }

    static String encode(String value) {
        return URLEncoder.encode(value, UTF_8).replace("+", "%20");
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void requireSuccess(Response response) {
        if (response.status() < 200 || response.status() >= 300 || response.body() == null) {
            throw unavailable();
        }
    }

    static KernelProblem unavailable() {
        return new KernelProblem(HttpStatus.SERVICE_UNAVAILABLE, "calendar_unavailable", "Личный Google Calendar недоступен. Проверьте подключение службы.");
    }

    record WindowInput(String from, String until, String zone) {}
    record FreeInput(String from, String until, String zone, Integer durationMinutes) {}
    record FreeSlot(Instant startsAt, Instant endsAt, String zone) {}
    record EventInput(String commandId, String summary, String startsAt, String endsAt, String zone, Boolean confirmed) {}
    record CalendarEvent(String id, String summary, String start, String end, String zone) {}
    record Response(int status, JsonNode body) {}
    private record Interval(Instant start, Instant end) {}
    private record Window(Instant start, Instant end, ZoneId zone) {}

    @FunctionalInterface
    interface Transport {
        Response request(String method, String path, JsonNode body);
    }
}
