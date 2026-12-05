package dev.graphharness.kernel;

import dev.graphharness.kernel.KernelModels.Project;
import dev.graphharness.kernel.SpreadsheetSchedule.ClassSlot;
import dev.graphharness.kernel.SpreadsheetSchedule.Term;
import jakarta.annotation.PreDestroy;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
final class ScheduleLookup {
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final Locale RUSSIAN = Locale.forLanguageTag("ru-RU");
    private final KernelStore store;
    private final String spreadsheetId;
    private final String group;
    private final String zone;
    private final String firstDay;
    private final int weeks;
    private final String numerator;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NORMAL).build();

    ScheduleLookup(KernelStore store, @Value("${HARNESS_SCHEDULE_SHEET_ID:}") String spreadsheetId,
                   @Value("${HARNESS_SCHEDULE_GROUP:}") String group, @Value("${HARNESS_SCHEDULE_ZONE:Europe/Moscow}") String zone,
                   @Value("${HARNESS_SCHEDULE_FIRST_DAY:}") String firstDay,
                   @Value("${HARNESS_SCHEDULE_TEACHING_WEEKS:0}") int weeks,
                   @Value("${HARNESS_SCHEDULE_FIRST_WEEK_NUMERATOR:}") String numerator) {
        this.store = store;
        this.spreadsheetId = spreadsheetId;
        this.group = group;
        this.zone = zone;
        this.firstDay = firstDay;
        this.weeks = weeks;
        this.numerator = numerator;
    }

    ClassSlot next(Instant after) {
        if (!spreadsheetId.matches("[A-Za-z0-9_-]+") || group.isBlank() || weeks < 1 || weeks > 30) {
            throw new KernelProblem(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "schedule_not_configured",
                "Расписание и учебные недели должны быть настроены");
        }
        Term term;
        try {
            Boolean firstWeekNumerator = switch (numerator) {
                case "" -> null;
                case "true" -> true;
                case "false" -> false;
                default -> throw KernelProblem.invalid("First-week parity must be true or false");
            };
            term = new Term(0, group.strip(), ZoneId.of(zone), LocalDate.parse(firstDay), weeks, firstWeekNumerator);
        } catch (DateTimeException error) {
            throw KernelProblem.invalid("Invalid schedule dates or time zone");
        }
        var uri = URI.create("https://docs.google.com/spreadsheets/d/" + spreadsheetId + "/export?format=xlsx");
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).GET().build();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var body = response.body()) {
                if (response.statusCode() != 200) {
                    throw unavailable();
                }
                byte[] bytes = body.readNBytes(MAX_BYTES + 1);
                if (bytes.length > MAX_BYTES) {
                    throw unavailable();
                }
                return readWorkbook(bytes, term, after);
            }
        } catch (IOException failure) {
            throw unavailable();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw unavailable();
        }
    }

    static ClassSlot readWorkbook(byte[] bytes, Term term, Instant after) {
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            return SpreadsheetSchedule.next(workbook, term, after);
        } catch (KernelProblem problem) {
            throw problem;
        } catch (IOException | RuntimeException unreadable) {
            throw unavailable();
        }
    }

    static boolean handles(String text) {
        String normalized = text.toLowerCase(RUSSIAN);
        return "/schedule".equals(normalized)
            || (normalized.contains("когда") && (normalized.contains("следующ") || normalized.contains("ближайш")) && normalized.contains("пар"));
    }

    String reply(Project personal, String command, String text) {
        String answer;
        try {
            var slot = next(Instant.now());
            answer = slot == null ? "В расписании на подтверждённый период больше нет занятий."
                : DateTimeFormatter.ofPattern("d MMMM, HH:mm", RUSSIAN).format(slot.startsAt())
                    + " (" + slot.startsAt().getZone() + ")\n" + slot.text();
        } catch (KernelProblem problem) {
            answer = problem.getMessage();
        }
        String proposed = answer;
        return store.command(personal.id(), command, "schedule_reply", text, String.class, (connection, project) -> {
            KernelStore.insertMessage(connection, project.id(), personal.personalSessionId(), "user", text);
            KernelStore.insertMessage(connection, project.id(), personal.personalSessionId(), "assistant", proposed);
            return proposed;
        });
    }

    private static KernelProblem unavailable() {
        return new KernelProblem(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "schedule_unavailable",
            "Не удалось прочитать внешнее расписание");
    }

    @PreDestroy
    void close() {
        http.shutdownNow();
    }
}
