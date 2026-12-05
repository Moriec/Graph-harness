package dev.graphharness.kernel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

class SpreadsheetScheduleTest {
    private static final ZoneId MOSCOW = ZoneId.of("Europe/Moscow");

    @Test
    void followsMergedGroupCellsAndUsesConfiguredWeekParity() throws Exception {
        try (var workbook = workbook()) {
            var next = SpreadsheetSchedule.next(workbook, term(true), Instant.parse("2026-09-07T04:30:00Z"));
            assertThat(next.text()).isEqualTo("Merged class");
            assertThat(next.startsAt().toInstant()).isEqualTo(Instant.parse("2026-09-07T07:10:00Z"));
            assertThat(next.startsAt().getZone()).isEqualTo(MOSCOW);
        }
    }

    @Test
    void refusesToGuessWhetherAnEarlierAlternatingClassApplies() throws Exception {
        try (var workbook = workbook()) {
            assertThatThrownBy(() -> SpreadsheetSchedule.next(workbook, term(null),
                Instant.parse("2026-09-07T04:30:00Z")))
                .isInstanceOf(KernelProblem.class).hasMessage("Schedule needs a confirmed first-week parity");
        }
    }

    @Test
    void usesAnExplicitDateAndStopsAtTheConfirmedTermEnd() throws Exception {
        try (var workbook = workbook()) {
            var next = SpreadsheetSchedule.next(workbook, term(true), Instant.parse("2026-09-11T20:00:00Z"));
            assertThat(next.text()).contains("12 сентября");
            assertThat(next.startsAt().toLocalDate()).isEqualTo(LocalDate.parse("2026-09-12"));
            assertThat(SpreadsheetSchedule.next(workbook, term(true), Instant.parse("2026-09-28T00:00:00Z"))).isNull();
        }
    }

    @Test
    void unreadableWorkbookDoesNotPreventTheNextLookup() throws Exception {
        var after = Instant.parse("2026-09-07T04:30:00Z");
        assertThatThrownBy(() -> ScheduleLookup.readWorkbook(new byte[0], term(true), after))
            .isInstanceOf(KernelProblem.class).hasMessage("Не удалось прочитать внешнее расписание");
        try (var workbook = workbook(); var output = new java.io.ByteArrayOutputStream()) {
            workbook.write(output);
            assertThat(ScheduleLookup.readWorkbook(output.toByteArray(), term(true), after).text())
                .isEqualTo("Merged class");
        }
        assertThat(ScheduleLookup.handles("Когда ближайшая пара?")).isTrue();
    }

    private static SpreadsheetSchedule.Term term(Boolean numerator) {
        return new SpreadsheetSchedule.Term(0, "test-group", MOSCOW, LocalDate.parse("2026-09-01"), 4, numerator);
    }

    private static XSSFWorkbook workbook() {
        var workbook = new XSSFWorkbook();
        var sheet = workbook.createSheet("Schedule");
        sheet.createRow(1).createCell(3).setCellValue("test-group ");
        var morning = sheet.createRow(2);
        morning.createCell(0).setCellValue("* П О Н Е Д Е Л Ь Н И К *");
        morning.createCell(1).setCellValue("08.30-\n10.00");
        morning.createCell(3).setCellValue("Alternating class по числителю");
        var merged = sheet.createRow(3);
        merged.createCell(1).setCellValue("10.10-\n11.40");
        merged.createCell(2).setCellValue("Merged class");
        sheet.addMergedRegion(new CellRangeAddress(3, 3, 2, 3));
        var exception = sheet.createRow(4);
        exception.createCell(0).setCellValue("* С У Б Б О Т А *");
        exception.createCell(1).setCellValue("08:30 — 10:00");
        exception.createCell(3).setCellValue("Special class 12 сентября");
        return workbook;
    }
}
