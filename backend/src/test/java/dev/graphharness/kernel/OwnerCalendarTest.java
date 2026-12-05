package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class OwnerCalendarTest {
    private static final JsonMapper JSON = new JsonMapper();

    @Test
    void findsTheFirstContinuousFreeSlot() {
        var calendar = new OwnerCalendar("fixture-calendar", (method, path, body) -> {
            assertThat(path).isEqualTo("/freeBusy");
            return new OwnerCalendar.Response(200, JSON.readTree("""
                {"calendars":{"fixture-calendar":{"busy":[
                  {"start":"2026-12-06T09:00:00Z","end":"2026-12-06T10:00:00Z"},
                  {"start":"2026-12-06T10:15:00Z","end":"2026-12-06T11:00:00Z"}
                ]}}}
                """));
        });
        var slot = calendar.free(new OwnerCalendar.FreeInput("2026-12-06T08:30:00Z",
            "2026-12-06T13:00:00Z", "Europe/Moscow", 45));
        assertThat(slot.startsAt()).isEqualTo(Instant.parse("2026-12-06T11:00:00Z"));
        assertThat(slot.endsAt()).isEqualTo(Instant.parse("2026-12-06T11:45:00Z"));
    }

    @Test
    void stopsOnARepeatedTokenEvenWhenTheProviderReturnsEmptyPages() {
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        var calendar = new OwnerCalendar("fixture-calendar", (method, path, body) -> {
            if (requests.incrementAndGet() > 2) {
                throw new AssertionError("Calendar repeated the same page");
            }
            return new OwnerCalendar.Response(200, JSON.readTree("""
                {"items":[],"nextPageToken":"same-token"}
                """));
        });
        assertThatThrownBy(() -> calendar.events(new OwnerCalendar.WindowInput("2026-12-06T08:30:00Z",
            "2026-12-06T13:00:00Z", "Europe/Moscow"))).isInstanceOf(KernelProblem.class);
        assertThat(requests).hasValue(2);
    }

    @Test
    void writesOnlyConfirmedEventAndReplaysUsingItsStableExternalId() {
        var sent = new ArrayList<String>();
        var events = new HashMap<String, JsonNode>();
        var calendar = new OwnerCalendar("fixture-calendar", (method, path, body) -> {
            sent.add(method + " " + path);
            if (path.equals("/freeBusy")) {
                return new OwnerCalendar.Response(200, JSON.readTree("""
                    {"calendars":{"fixture-calendar":{"busy":[]}}}
                    """));
            }
            if (method.equals("GET")) {
                var event = events.get(path.substring(path.lastIndexOf('/') + 1));
                return new OwnerCalendar.Response(event == null ? 404 : 200, event);
            }
            assertThat(path).isEqualTo("/calendars/fixture-calendar/events?sendUpdates=none");
            assertThat(body.has("attendees")).isFalse();
            var id = body.path("id").asString();
            assertThat(id).matches("[a-f0-9]{64}");
            events.put(id, body);
            return new OwnerCalendar.Response(200, body);
        });
        var unconfirmed = new OwnerCalendar.EventInput("event", "Example", "2026-12-06T08:30:00Z",
            "2026-12-06T09:00:00Z", "Europe/Moscow", false);
        assertThatThrownBy(() -> calendar.create(unconfirmed)).hasMessage("Confirm the exact calendar event before creating it");
        assertThat(sent).isEmpty();

        var confirmed = new OwnerCalendar.EventInput("event", "Example", "2026-12-06T08:30:00Z",
            "2026-12-06T09:00:00Z", "Europe/Moscow", true);
        var created = calendar.create(confirmed);
        assertThat(calendar.create(confirmed)).isEqualTo(created);
        assertThat(sent.stream().filter(call -> call.contains("/events?"))).hasSize(1);
        assertThatThrownBy(() -> calendar.create(new OwnerCalendar.EventInput("event", "Changed",
            "2026-12-06T08:30:00Z", "2026-12-06T09:00:00Z", "Europe/Moscow", true)))
            .hasMessage("Calendar command ID already used with different content");
        assertThat(events).hasSize(1);
    }
}
