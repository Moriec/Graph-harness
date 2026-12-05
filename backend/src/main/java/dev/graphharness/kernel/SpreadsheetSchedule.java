package dev.graphharness.kernel;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.Month;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;

final class SpreadsheetSchedule {
    private static final Locale RUSSIAN = Locale.forLanguageTag("ru-RU");
    private static final Pattern TIME = Pattern.compile("([0-2]?\\d)[.:]([0-5]\\d)\\s*[-–—]\\s*([0-2]?\\d)[.:]([0-5]\\d)");
    private static final Pattern WEEK = Pattern.compile("(?<!\\d)(\\d{1,2})(?:\\s*[-–—]\\s*(\\d{1,2}))?\\s*(?:нед(?:еля|ели|ель|\\.)?|н\\.)");
    private static final Map<String, DayOfWeek> DAYS = Map.of(
        "ПОНЕДЕЛЬНИК", DayOfWeek.MONDAY, "ВТОРНИК", DayOfWeek.TUESDAY, "СРЕДА", DayOfWeek.WEDNESDAY,
        "ЧЕТВЕРГ", DayOfWeek.THURSDAY, "ПЯТНИЦА", DayOfWeek.FRIDAY, "СУББОТА", DayOfWeek.SATURDAY,
        "ВОСКРЕСЕНЬЕ", DayOfWeek.SUNDAY);
    private static final List<String> MONTHS = List.of("января", "февраля", "марта", "апреля", "мая", "июня",
        "июля", "августа", "сентября", "октября", "ноября", "декабря");
    private static final Pattern DATE = Pattern.compile("(?<!\\d)([0-3]?\\d)\\s+(" + String.join("|", MONTHS) + ")\\b");

    private SpreadsheetSchedule() {}

    static ClassSlot next(Workbook workbook, Term term, Instant after) {
        if (term.sheetIndex() < 0 || term.sheetIndex() >= workbook.getNumberOfSheets()) {
            throw KernelProblem.invalid("Configured schedule sheet is missing");
        }
        var sheet = workbook.getSheetAt(term.sheetIndex());
        var cells = new DataFormatter(RUSSIAN);
        int groupColumn = groupColumn(sheet, cells, term.group());
        var templates = templates(sheet, cells, groupColumn);
        var anchor = term.firstDay().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        var lastDay = anchor.plusWeeks(term.teachingWeeks()).minusDays(1);
        var local = after.atZone(term.zone()).toLocalDate();
        if (local.isBefore(term.firstDay())) {
            local = term.firstDay();
        }
        for (LocalDate day = local; !day.isAfter(lastDay); day = day.plusDays(1)) {
            int week = Math.toIntExact(ChronoUnit.WEEKS.between(anchor, day)) + 1;
            var options = new ArrayList<Candidate>();
            for (var entry : templates) {
                var date = entry.dateRules();
                boolean matches = date.isEmpty() ? day.getDayOfWeek() == entry.day()
                    : date.contains(new DayMonth(day.getDayOfMonth(), day.getMonth()));
                if (!matches || (!entry.weeks().isEmpty() && entry.weeks().stream().noneMatch(range -> range.contains(week)))) {
                    continue;
                }
                boolean ambiguous = entry.numerator() != null && term.firstWeekNumerator() == null;
                if (!ambiguous && entry.numerator() != null) {
                    boolean numerator = week % 2 == 1 ? term.firstWeekNumerator() : !term.firstWeekNumerator();
                    if (numerator != entry.numerator()) {
                        continue;
                    }
                }
                var start = day.atTime(entry.start()).atZone(term.zone());
                if (start.toInstant().isAfter(after)) {
                    var slot = new ClassSlot(entry.text(), start, day.atTime(entry.end()).atZone(term.zone()));
                    options.add(new Candidate(slot, ambiguous));
                }
            }
            var earliest = options.stream().min(java.util.Comparator.comparing(value -> value.slot().startsAt()));
            if (earliest.isPresent()) {
                if (earliest.get().ambiguous()) {
                    throw KernelProblem.conflict("schedule_week_parity_required", "Schedule needs a confirmed first-week parity");
                }
                return earliest.get().slot();
            }
        }
        return null;
    }

    private static int groupColumn(Sheet sheet, DataFormatter cells, String group) {
        var header = sheet.getRow(1);
        if (header != null) {
            var selected = new ArrayList<Integer>();
            for (var cell : header) {
                if (group.equals(cells.formatCellValue(cell).strip())) {
                    selected.add(cell.getColumnIndex());
                }
            }
            if (selected.size() == 1) {
                return selected.getFirst();
            }
        }
        throw KernelProblem.invalid("Configured group is missing or ambiguous in the schedule header");
    }

    private static List<Template> templates(Sheet sheet, DataFormatter cells, int column) {
        var selected = new ArrayList<Template>();
        DayOfWeek day = null;
        var merges = sheet.getMergedRegions().stream().filter(region ->
            region.getFirstColumn() <= column && region.getLastColumn() >= column).toList();
        for (int row = 2; row <= Math.min(sheet.getLastRowNum(), 4_096); row++) {
            String label = cell(sheet, cells, row, 0).toUpperCase(RUSSIAN).replaceAll("[^А-ЯЁ]", "");
            if (!label.isEmpty()) {
                day = DAYS.entrySet().stream().filter(entry -> label.startsWith(entry.getKey())).map(Map.Entry::getValue)
                    .findFirst().orElse(day);
            }
            var time = TIME.matcher(cell(sheet, cells, row, 1));
            if (day == null || !time.find()) {
                continue;
            }
            int textColumn = column;
            int lastRow = row;
            for (var merge : merges) {
                if (merge.isInRange(row, column)) {
                    textColumn = merge.getFirstColumn();
                    lastRow = merge.getLastRow();
                    if (row != merge.getFirstRow()) {
                        textColumn = -1;
                    }
                    break;
                }
            }
            if (textColumn < 0) {
                continue;
            }
            String text = cell(sheet, cells, row, textColumn);
            if (text.isBlank()) {
                continue;
            }
            var ending = TIME.matcher(cell(sheet, cells, lastRow, 1));
            var endMatch = ending.find() ? ending : time;
            var start = getTime(time, 1);
            var end = getTime(endMatch, 3);
            if (start == null || end == null || !end.isAfter(start)) {
                continue;
            }
            String normalized = text.toLowerCase(RUSSIAN);
            var dates = DATE.matcher(normalized).results().map(match -> new DayMonth(
                Integer.parseInt(match.group(1)), Month.of(MONTHS.indexOf(match.group(2)) + 1))).toList();
            var weeks = WEEK.matcher(normalized).results().map(match -> {
                int first = Integer.parseInt(match.group(1));
                return new WeekRange(first, match.group(2) == null ? first : Integer.parseInt(match.group(2)));
            }).toList();
            boolean saysNumerator = normalized.contains("числит");
            boolean saysDenominator = normalized.contains("знаменат");
            Boolean numerator = saysNumerator == saysDenominator ? null : saysNumerator;
            selected.add(new Template(day, start, end, text, dates, weeks, numerator));
        }
        return selected;
    }

    private static LocalTime getTime(java.util.regex.Matcher match, int hourGroup) {
        int hour = Integer.parseInt(match.group(hourGroup));
        return hour < 24 ? LocalTime.of(hour, Integer.parseInt(match.group(hourGroup + 1))) : null;
    }

    private static String cell(Sheet sheet, DataFormatter cells, int row, int column) {
        var source = sheet.getRow(row);
        return source == null ? "" : cells.formatCellValue(source.getCell(column)).strip();
    }

    record Term(int sheetIndex, String group, ZoneId zone, LocalDate firstDay, int teachingWeeks,
                Boolean firstWeekNumerator) {}
    record ClassSlot(String text, ZonedDateTime startsAt, ZonedDateTime endsAt) {}
    private record Candidate(ClassSlot slot, boolean ambiguous) {}
    private record DayMonth(int day, Month month) {}
    private record WeekRange(int first, int last) {
        boolean contains(int week) {
            return first <= week && week <= last;
        }
    }
    private record Template(DayOfWeek day, LocalTime start, LocalTime end, String text, List<DayMonth> dateRules,
                            List<WeekRange> weeks, Boolean numerator) {}
}
