package dev.graphharness.kernel;

import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/kernel/personal")
final class OwnerChannelController {
    private final OwnerChannel channel;
    private final CalendarConnection calendar;
    private final CalendarDrafts drafts;
    private final ScheduleLookup schedule;
    private final TelegramRuntime telegram;

    OwnerChannelController(OwnerChannel channel, CalendarConnection calendar, ScheduleLookup schedule, CalendarDrafts drafts, TelegramRuntime telegram) {
        this.telegram = telegram;
        this.channel = channel;
        this.calendar = calendar;
        this.schedule = schedule;
        this.drafts = drafts;
    }

    @PostMapping("/telegram/bind")
    OwnerChannel.Binding binding() {
        return channel.newBinding();
    }

    @GetMapping("/telegram")
    TelegramRuntime.Status status() {
        return telegram.status();
    }

    @PutMapping("/telegram")
    TelegramRuntime.Status configure(@RequestBody TelegramToken input) {
        return telegram.configure(input.token());
    }

    @PostMapping("/telegram/replacement")
    TelegramRuntime.Replacement preview(@RequestBody TelegramToken input) {
        return telegram.previewReplacement(input.token());
    }

    @PostMapping("/telegram/replacement/confirm")
    TelegramRuntime.Status replace(@RequestBody ReplacementConfirmation input) {
        return telegram.confirmReplacement(input.confirmationId());
    }

    record ReplacementConfirmation(String confirmationId) {}

    @GetMapping("/reminders")
    List<OwnerChannel.Reminder> reminders() {
        return channel.reminders();
    }

    @PostMapping("/reminders")
    @ResponseStatus(HttpStatus.CREATED)
    OwnerChannel.Reminder remind(@RequestBody OwnerChannel.NewReminder input) {
        return channel.remind(input);
    }

    @PostMapping("/reminders/{reminderId}/cancel")
    OwnerChannel.Reminder cancel(@PathVariable String reminderId, @RequestBody Cancel input) {
        return channel.cancelReminder(reminderId, input.commandId());
    }

    @GetMapping("/calendar/external/next")
    ResponseEntity<SpreadsheetSchedule.ClassSlot> nextClass(@RequestParam(required = false) Instant after) {
        var next = schedule.next(after == null ? Instant.now() : after);
        return next == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(next);
    }

    @GetMapping("/calendar/connection")
    CalendarConnection.Status calendarConnection() {
        return calendar.status();
    }

    @PutMapping("/calendar/connection")
    CalendarConnection.Status connectCalendar(@RequestBody CalendarConnection.Credentials credentials) {
        return calendar.connect(credentials);
    }

    @GetMapping("/calendar/events")
    List<OwnerCalendar.CalendarEvent> calendarEvents(@RequestParam String from, @RequestParam String until,
                                                   @RequestParam String zone) {
        return calendar.current().events(new OwnerCalendar.WindowInput(from, until, zone));
    }

    @PostMapping("/calendar/free")
    ResponseEntity<OwnerCalendar.FreeSlot> free(@RequestBody OwnerCalendar.FreeInput input) {
        var slot = calendar.current().free(input);
        return slot == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(slot);
    }

    @PostMapping("/calendar/events")
    @ResponseStatus(HttpStatus.CREATED)
    OwnerCalendar.CalendarEvent createEvent(@RequestBody OwnerCalendar.EventInput input) {
        return calendar.create(input, null, () -> {});
    }

    @GetMapping("/calendar/proposals")
    List<CalendarDrafts.Draft> pendingCalendarEvents(@RequestParam(required = false) String sessionId) {
        return drafts.pending(sessionId);
    }

    @PostMapping("/calendar/proposals/{id}/confirm")
    OwnerCalendar.CalendarEvent confirmCalendarEvent(@PathVariable String id, @RequestParam(required = false) String sessionId) {
        return drafts.confirm(id, sessionId);
    }

    // A JSON parser error can include the credential that failed to parse.
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<KernelController.Problem> unreadableBody() {
        return KernelController.problem(KernelProblem.invalid("Некорректный формат запроса."));
    }

    @ExceptionHandler(KernelProblem.class)
    ResponseEntity<KernelController.Problem> problem(KernelProblem failure) {
        return KernelController.problem(failure);
    }

    record TelegramToken(String token) {
        @Override public String toString() { return "Telegram credential"; }
    }
    record Cancel(String commandId) {}
}
