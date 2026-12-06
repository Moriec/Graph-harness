package dev.graphharness.kernel;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Owner-facing transcript entry derived from recorded evidence, outside the agent's model context. */
final class DelegationReport {
    private static final JsonNode REASONS = new JsonMapper().readTree(Objects.requireNonNull(
        DelegationReport.class.getResourceAsStream("/kernel/delegation-reasons.json")));

    static String describe(Connection c, String project, RunDelegation.Status job, String previousStage) throws SQLException {
        boolean passed = "passed".equals(job.state());
        var lines = new StringBuilder();
        if (passed) {
            lines.append("Поручение выполнено. Готов патч ").append(job.patchVersion()).append(" в рабочей копии.");
            String summary = KernelDatabase.one(c, """
                SELECT json_extract(content,'$.text') FROM messages
                WHERE project_id=? AND session_id=? AND json_extract(content,'$.role')='assistant'
                ORDER BY sequence DESC LIMIT 1
                """, row -> row.getString(1), project, job.sessionId());
            if (summary != null && !summary.isBlank()) lines.append("\nРазработчик: ").append(excerpt(summary, 800));
        } else {
            // A nonzero container result can be finalized after the tester has reviewed it.
            String stage = "check_failed".equals(job.reason()) ? "checking" : previousStage;
            lines.append("Поручение остановилось. Этап — ").append(switch (stage) {
                case "queued" -> "подготовка запуска";
                case "dispatching" -> "распределение работы Диспетчером";
                case "developing" -> "разработка";
                case "planning_check" -> "выбор команды проверки";
                case "awaiting_check_approval" -> "согласование команды владельцем";
                case "checking" -> "проверка в контейнере";
                case "reviewing" -> "ревью Тестировщика";
                default -> stage;
            }).append(".\n").append(REASONS.path(job.reason()).asString("Служба остановила поручение."))
                .append(" (").append(job.reason()).append(')');
        }
        var review = job.team().reviews().stream().filter(r -> Objects.equals(job.patchVersion(), r.patchVersion())
            && Objects.equals(job.criteriaVersion(), r.criteriaVersion())).findFirst();
        if (passed || "tester_revise".equals(job.reason()) || "check_failed".equals(job.reason())) {
            review.ifPresent(r -> lines.append("\nТестировщик: ").append(excerpt(r.review(), 800)));
        }
        if (passed || "check_failed".equals(job.reason()) || "tester_revise".equals(job.reason())) {
            lines.append("\nПроверка в контейнере: ").append(excerpt(job.checkScript(), 240))
                .append("\nРезультат проверки: код выхода ").append(job.exitCode()).append('.');
        }
        return lines.append(job.patchVersion() == null
            ? "\nПодробности — в разделе «Ход поручения»."
            : "\nИзменения и проверку смотрите в разделе «Ход поручения», патч " + job.patchVersion() + ".").toString();
    }

    private static String excerpt(String value, int limit) {
        return value.codePointCount(0, value.length()) <= limit ? value
            : value.substring(0, value.offsetByCodePoints(0, limit)) + "…";
    }
}
