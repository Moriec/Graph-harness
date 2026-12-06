package dev.graphharness.kernel;

import static dev.graphharness.kernel.KernelDatabase.execute;
import static dev.graphharness.kernel.KernelDatabase.list;
import static dev.graphharness.kernel.KernelDatabase.one;
import static dev.graphharness.kernel.KernelStore.appendEvent;
import static dev.graphharness.kernel.KernelStore.requireText;
import static java.nio.charset.StandardCharsets.UTF_8;

import dev.graphharness.kernel.KernelModels.AppendMessage;
import dev.graphharness.kernel.KernelModels.Project;
import dev.graphharness.kernel.KernelRouting.Transfer;
import dev.graphharness.kernel.KernelRouting.TransferInput;
import dev.graphharness.turn.TurnLoop.Scope;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
final class OwnerChannel {
    private static final String DELIVERY_WORKER = UUID.randomUUID().toString();
    private static final SecureRandom RANDOM = new SecureRandom();
    private final KernelStore store;
    private final KernelRouting routing;
    private final Clock clock;
    private volatile boolean initialized;

    private final MemoryStore memory;
    private final AcceptanceStore acceptance;
    private final CommandGate gate;

    @Autowired
    OwnerChannel(KernelStore store, KernelRouting routing, MemoryStore memory, AcceptanceStore acceptance, CommandGate gate) {
        this(store, routing, memory, acceptance, gate, Clock.systemUTC());
    }

    OwnerChannel(KernelStore store, KernelRouting routing, MemoryStore memory, AcceptanceStore acceptance, CommandGate gate, Clock clock) {
        this.store = store;
        this.routing = routing;
        this.memory = memory;
        this.acceptance = acceptance;
        this.gate = gate;
        this.clock = clock;
    }

    record Bot(long id, String username, byte[] sealedToken) {}

    Bot bot() {
        initialize();
        return store.database().read(connection -> one(connection,
            "SELECT id, username, sealed_token FROM telegram_bot WHERE slot=1",
            row -> new Bot(row.getLong(1), row.getString(2), row.getBytes(3))));
    }

    void configureBot(long id, String username, byte[] sealedToken, boolean fromHost) {
        initialize();
        store.database().write(connection -> {
            Long previous = one(connection, "SELECT id FROM telegram_bot WHERE slot=1", row -> row.getLong(1));
            if (previous != null && previous != id) {
                throw KernelProblem.conflict("telegram_bot_mismatch", "К этому профилю уже подключён другой бот.");
            }
            if (previous == null && !fromHost && (owner(connection) != null || one(connection,
                    "SELECT 1 FROM telegram_receipts LIMIT 1", row -> row.getInt(1)) != null)) {
                throw KernelProblem.conflict("telegram_legacy_binding",
                    "Сначала запустите службу с прежним файлом токена Telegram, чтобы подтвердить бота этого профиля.");
            }
            execute(connection, """
                INSERT INTO telegram_bot(slot,id,username,sealed_token) VALUES(1,?,?,?)
                ON CONFLICT(slot) DO UPDATE SET username=COALESCE(excluded.username,username),
                    sealed_token=COALESCE(excluded.sealed_token,sealed_token)
                """, id, username, sealedToken);
            return null;
        });
    }

    void replaceBot(long expectedBot, long newBot, String username, byte[] sealedToken) {
        initialize();
        store.database().write(c -> {
            var current = one(c, "SELECT id FROM telegram_bot WHERE slot=1", row -> row.getLong(1));
            if (current == null || current != expectedBot || current == newBot) {
                throw KernelProblem.conflict("telegram_replacement_stale", "Подключённый бот изменился. Проверьте нового бота ещё раз.");
            }
            if (TurnJournal.hasActiveTelegramTurn(c)) {
                throw KernelProblem.conflict("telegram_replacement_busy", "Дождитесь ответа на последнее сообщение в Telegram.");
            }
            // Old forwards, task notifications and replies reference message IDs that are local to the old bot.
            for (var reminder : list(c, "SELECT reminder_id FROM telegram_outbox WHERE state='sending' AND reminder_id IS NOT NULL",
                    row -> row.getString(1))) {
                setReminderState(c, reminder, "outcome_unknown");
            }
            execute(c, "UPDATE telegram_outbox SET state='retired', telegram_message_id=NULL, delivery_worker=NULL WHERE state!='retired'");
            if (KernelRouting.hasTable(c, "project_transfers")) {
                execute(c, """
                    INSERT OR IGNORE INTO telegram_outbox(source_key,chat_id,text,state)
                    SELECT 'task:' || task_id, 0, '', 'retired' FROM project_transfers
                    """);
            }
            for (var reminder : list(c, "SELECT id FROM owner_reminders WHERE status IN ('queued','scheduled')",
                    row -> row.getString(1))) {
                setReminderState(c, reminder, "cancelled");
            }
            execute(c, "DELETE FROM telegram_owner");
            execute(c, "DELETE FROM telegram_receipts");
            execute(c, "UPDATE telegram_bot SET id=?,username=?,sealed_token=?,generation=generation+1 WHERE slot=1",
                newBot, username, sealedToken);
            return null;
        });
    }

    Binding newBinding() {
        initialize();
        byte[] secret = new byte[18];
        RANDOM.nextBytes(secret);
        String code = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        Instant expires = clock.instant().plus(Duration.ofMinutes(10));
        return store.database().write(connection -> {
            if (owner(connection) != null) {
                throw KernelProblem.conflict("telegram_already_bound", "Telegram owner is already bound");
            }
            execute(connection, """
                INSERT INTO telegram_owner (slot, bind_hash, bind_expires) VALUES (1, ?, ?)
                ON CONFLICT(slot) DO UPDATE SET bind_hash = excluded.bind_hash, bind_expires = excluded.bind_expires
                """, digest(code), expires.toEpochMilli());
            return new Binding(code, expires);
        });
    }

    Owner owner() {
        initialize();
        return store.database().read(OwnerChannel::owner);
    }

    long offset() {
        initialize();
        return store.database().read(connection -> {
            var update = one(connection, """
                SELECT update_id, received_at FROM telegram_receipts ORDER BY rowid DESC LIMIT 1
                """, row -> new long[] {row.getLong(1), row.getLong(2)});
            return update == null || clock.instant().minus(Duration.ofDays(7)).toEpochMilli() > update[1]
                ? 0 : update[0] + 1;
        });
    }

    void receive(Incoming incoming) {
        receive(incoming, null);
    }

    void receive(Incoming incoming, PersonalReply personalReply) {
        initialize();
        String updateKey = store.database().read(c -> {
            if (received(c, incoming.updateId())) return null;
            var generation = one(c, "SELECT generation FROM telegram_bot WHERE slot=1", row -> row.getLong(1));
            String id = Long.toString(incoming.updateId());
            return generation == null || generation == 0 ? id : id + ":" + generation;
        });
        if (updateKey == null) return;
        long now = clock.millis();
        if (!incoming.privateChat() || incoming.chatId() == 0 || incoming.userId() == 0
            || incoming.text() == null || incoming.text().isBlank()) {
            record(incoming, updateKey, null, now);
            return;
        }

        Owner owner = owner();
        if (owner == null) {
            store.database().write(connection -> {
                if (received(connection, incoming.updateId())) {
                    return null;
                }
                var challenge = one(connection, "SELECT bind_hash, bind_expires FROM telegram_owner WHERE slot = 1",
                    row -> new Challenge(row.getBytes(1), row.getLong(2)));
                String text = incoming.text().strip();
                if (challenge != null && challenge.digest() != null && now < challenge.expiresAt()
                    && text.startsWith("/bind ") && MessageDigest.isEqual(challenge.digest(), digest(text.substring(6).strip()))) {
                    execute(connection, """
                        UPDATE telegram_owner SET chat_id = ?, user_id = ?, bound_at = ?, bind_hash = NULL, bind_expires = NULL WHERE slot = 1
                        """, incoming.chatId(), incoming.userId(), now);
                    enqueue(connection, "tg:" + updateKey, incoming.chatId(),
                        new Notice("Привязка подтверждена. Команда /projects покажет доступные проекты, /help — действия с поручением.", null), null);
                }
                record(connection, incoming.updateId(), now);
                return null;
            });
            return;
        }
        if (owner.chatId() != incoming.chatId() || owner.userId() != incoming.userId()) {
            record(incoming, updateKey, null, now);
            return;
        }
        Notice notice;
        try {
            notice = process(incoming, updateKey, personalReply);
        } catch (KernelProblem problem) {
            if (problem.status.is5xxServerError()) {
                throw problem;
            }
            notice = new Notice(problem.getMessage(), null);
        }
        record(incoming, updateKey, notice, now);
    }

    private Notice process(Incoming incoming, String updateKey, PersonalReply personalReply) {
        String text = incoming.text().strip();
        String command = "telegram:" + updateKey;
        var personal = store.openPersonal();
        if (text.startsWith("/bind ")) {
            return new Notice("Владелец уже привязан.", null);
        }
        if ("/help".equals(text)) {
            return new Notice("""
                /projects — список проектов
                /project ПРОЕКТ текст — новое поручение
                /status ПОРУЧЕНИЕ — состояние
                /stop ПРОЕКТ ПОРУЧЕНИЕ — остановить запуск
                /finding ПРОЕКТ ПОРУЧЕНИЕ НАХОДКА — прочитать находку и источник
                /review ПРОЕКТ ПОРУЧЕНИЕ — версия патча, раунд и подтверждение
                /command ПРОЕКТ ПОРУЧЕНИЕ КОМАНДА — проверить точное действие
                """.strip(), null);
        }
        if ("/projects".equals(text)) {
            var projects = store.listProjects().stream().filter(project -> "repository".equals(project.kind())).toList();
            return new Notice(projects.isEmpty() ? "Открытых проектов нет."
                : String.join("\n", projects.stream().map(project -> name(project) + " · " + project.id()).toList()), null);
        }
        if (text.startsWith("/project ")) {
            String[] parts = text.split("\\s+", 3);
            if (parts.length != 3 || parts[2].isBlank()) {
                throw KernelProblem.invalid("Укажите проект и поручение. Список проектов доступен через /projects.");
            }
            var target = selectProject(parts[1]);
            var transfer = routing.transfer(personal.id(), personal.personalSessionId(),
                new TransferInput(command, target.id(), parts[2], List.of()));
            return new Notice("Проект " + name(target) + "\nПоручение " + transfer.taskId() + " добавлено на доску.",
                transfer.taskId());
        }
        String[] action = text.split("\\s+");
        if (List.of("/stop", "/finding", "/review", "/apply", "/command", "/approve", "/deny").contains(action[0])) {
            return projectAction(incoming, personal, command, action);
        }
        if (text.startsWith("/status ")) {
            var transfer = routing.transferStatus(personal.id(), personal.personalSessionId(), text.substring(8).strip());
            return statusNotice(transfer);
        }
        if (text.startsWith("/remind ")) {
            String[] parts = text.split("\\s+", 4);
            if (parts.length != 4) {
                throw KernelProblem.invalid("Формат /remind ГГГГ-ММ-ДДTЧЧ:ММ Asia/Zone текст напоминания");
            }
            var reminder = remind(new NewReminder(command, parts[3], parts[1], parts[2]));
            return new Notice("Напомню " + reminder.localTime() + " (" + reminder.zone() + ").", null);
        }
        if (incoming.replyMessageId() != null) {
            String task = store.database().read(connection -> one(connection, """
                SELECT task_id FROM telegram_outbox WHERE chat_id = ? AND telegram_message_id = ? AND state = 'sent'
                """, row -> row.getString(1), incoming.chatId(), incoming.replyMessageId()));
            if (task != null) {
                var transfer = routing.transferStatus(personal.id(), personal.personalSessionId(), task);
                if ("completed".equals(transfer.status()) || "stopped".equals(transfer.status())) {
                    return statusNotice(transfer);
                }
                var session = store.database().read(connection -> KernelBoard.task(connection, transfer.projectId(), task));
                String destination = session.sessionId();
                if (destination == null) {
                    throw KernelProblem.conflict("task_unassigned", "Поручение ещё не принято. Уточнение можно отправить после принятия.");
                }
                store.appendMessage(transfer.projectId(), destination, new AppendMessage(command, "user", text));
                return new Notice("Уточнение доставлено в сессию поручения " + task + ".", task);
            }
        }
        // Bind the update before creating any local transcript or cached schedule answer.
        boolean active = store.database().write(connection -> {
            if (received(connection, incoming.updateId()) || one(connection,
                "SELECT 1 FROM sessions WHERE project_id=? AND id=?", row -> true, personal.id(), personal.personalSessionId()) == null) {
                return false;
            }
            execute(connection, """
                INSERT OR IGNORE INTO telegram_outbox(source_key,chat_id,text,state,source_project_id,source_session_id)
                VALUES (?,?,'','processing',?,?)
                """, "tg:" + updateKey, incoming.chatId(), personal.id(), personal.personalSessionId());
            return true;
        });
        if (!active) return null;
        if (personalReply != null) {
            String answer = personalReply.respond(personal, command, text);
            if (answer != null) {
                return new Notice(answer, null);
            }
        }
        store.appendMessage(personal.id(), personal.personalSessionId(), new AppendMessage(command, "user", text));
        return new Notice("Сохранил сообщение в общей личной сессии.", null);
    }

    private Notice projectAction(Incoming incoming, Project personal, String command, String[] parts) {
        int count = switch (parts[0]) {
            case "/stop", "/review" -> 3;
            case "/apply" -> 6;
            default -> 4;
        };
        if (parts.length != count) throw KernelProblem.invalid("Проверьте проект, поручение и аргументы команды. Форматы приведены в /help.");
        var transfer = scopedTransfer(incoming, personal, parts[1], parts[2]);
        String project = transfer.projectId();
        String run = transfer.runId();
        String task = transfer.taskId();
        String message = switch (parts[0]) {
            case "/stop" -> {
                store.database().write(connection -> {
                    KernelStore.project(connection, project);
                    BoardSessions.stop(connection, project, run);
                    return null;
                });
                yield "Запуск остановлен " + run;
            }
            case "/finding" -> {
                var linked = store.database().read(connection -> KernelBoard.task(connection, project, task));
                String session = linked.sessionId() == null ? store.getRun(project, run).entrySessionId() : linked.sessionId();
                var hit = memory.search(project, session, parts[3], null, null, 1).stream().findFirst()
                    .orElseThrow(() -> KernelProblem.missing("Находка"));
                var finding = hit.finding();
                yield finding.sourceUrl() == null ? finding.text() : finding.text() + "\nИсточник " + finding.sourceUrl();
            }
            case "/review" -> {
                var state = acceptance.snapshot(project, run);
                if (state.rounds().isEmpty()) yield "Для поручения ещё нет раунда проверки изменений.";
                var round = state.rounds().getLast();
                var pair = round.pair();
                yield "Раунд " + round.id() + " · " + round.state() + "\nВерсия патча " + pair.patchVersion()
                    + " · версия критериев " + pair.criteriaVersion() + ("accepted".equals(round.state())
                    ? "\nПрименить эту версию: /apply " + project + " " + task + " " + pair.patchVersion() + " "
                        + pair.criteriaVersion() + " " + round.id() : "");
            }
            case "/apply" -> {
                long patch;
                long criteria;
                try {
                    patch = Long.parseLong(parts[3]);
                    criteria = Long.parseLong(parts[4]);
                } catch (NumberFormatException invalid) {
                    throw KernelProblem.invalid("Укажите номера версий патча и критериев из /review.");
                }
                var result = acceptance.apply(project, run, new AcceptanceModels.ConfirmApply(command,
                    new AcceptanceModels.Pair(patch, criteria), parts[5], true));
                yield "Применение патча " + patch + " · " + result.state();
            }
            default -> commandDecision(incoming, transfer, parts[0], parts[3]);
        };
        return new Notice(message, task);
    }

    private String commandDecision(Incoming incoming, Transfer transfer, String action, String id) {
        var ticket = gate.forOwner(transfer.projectId(), id);
        if (!transfer.runId().equals(ticket.scope().runId()) ||
            (ticket.scope().taskId() != null && !transfer.taskId().equals(ticket.scope().taskId()))) {
            throw KernelProblem.missing("Команда");
        }
        var operation = ticket.operation();
        String arguments = " " + transfer.projectId() + " " + transfer.taskId() + " " + ticket.id();
        String preview = "Команда " + ticket.id() + " · политика " + ticket.policyVersion() + " · граф " + ticket.graphRevision()
            + "\n" + operation.shell() + " · " + operation.cwd() + "\n" + operation.script()
            + "\nДля решения ответьте на это сообщение: /approve" + arguments + " или /deny" + arguments;
        if (!"owner".equals(ticket.state())) return "Состояние команды " + id + " · " + ticket.state();
        if (preview.codePointCount(0, preview.length()) > 4090) {
            throw KernelProblem.invalid("Текст команды не помещается в Telegram. Откройте её в Electron.");
        }
        if ("/command".equals(action)) return preview;
        String shown = incoming.replyMessageId() == null ? null : store.database().read(connection -> one(connection, """
            SELECT text FROM telegram_outbox WHERE chat_id = ? AND telegram_message_id = ? AND task_id = ? AND state = 'sent'
            """, row -> row.getString(1), incoming.chatId(), incoming.replyMessageId(), transfer.taskId()));
        if (!preview.equals(shown)) throw KernelProblem.invalid("Сначала откройте /command" + arguments + " и ответьте на сообщение с точной командой.");
        return "Состояние команды " + id + " · " + gate.decide(transfer.projectId(), id, "/approve".equals(action)).state();
    }

    private Transfer scopedTransfer(Incoming incoming, Project personal, String projectId, String taskId) {
        var transfer = routing.transferStatus(personal.id(), personal.personalSessionId(), taskId);
        if (!projectId.equals(transfer.projectId())) throw KernelProblem.missing("Поручение");
        if (incoming.replyMessageId() != null) {
            String boundTask = store.database().read(connection -> one(connection, """
                SELECT task_id FROM telegram_outbox WHERE chat_id = ? AND telegram_message_id = ? AND state = 'sent'
                """, row -> row.getString(1), incoming.chatId(), incoming.replyMessageId()));
            if (!taskId.equals(boundTask)) throw KernelProblem.missing("Поручение");
        }
        return transfer;
    }

    private Project selectProject(String value) {
        var candidates = store.listProjects().stream().filter(project -> "repository".equals(project.kind())).toList();
        return candidates.stream().filter(project -> project.id().equals(value)).findFirst().orElseGet(() -> {
            var matches = candidates.stream().filter(project -> name(project).equalsIgnoreCase(value)).toList();
            if (matches.size() != 1) {
                throw KernelProblem.conflict("project_selection_required", "Укажите ID проекта из списка /projects.");
            }
            return matches.getFirst();
        });
    }

    private static String name(Project project) {
        return Path.of(project.directory()).getFileName().toString();
    }

    private static Notice statusNotice(Transfer transfer) {
        String status = switch (transfer.status()) {
            case "open" -> "ожидает исполнителя";
            case "accepted" -> "в работе";
            case "completed" -> "завершено";
            case "stopped" -> "остановлено владельцем";
            default -> transfer.status();
        };
        return new Notice("Поручение " + transfer.taskId() + ": " + status
            + (transfer.result() == null ? "" : "\n" + transfer.result()), transfer.taskId());
    }

    Reminder remind(NewReminder input) {
        return remind(input, null);
    }

    Reminder remind(NewReminder input, Scope scope) {
        initialize();
        requireText(input.text(), "Reminder text is required");
        var personal = store.openPersonal();
        return store.command(personal.id(), input.commandId(), "create_reminder", input, Reminder.class,
            (connection, project) -> {
                if (scope != null) {
                    PersonalTools.requireGrant(connection, project, scope, PersonalTools.REMINDERS);
                }
                var owner = owner(connection);
                if (owner == null) {
                    throw KernelProblem.conflict("telegram_not_bound", "Bind Telegram before scheduling a reminder");
                }
                var scheduled = scheduledAt(input.localTime(), input.zone());
                if (!scheduled.isAfter(clock.instant())) {
                    throw KernelProblem.invalid("Reminder time must be in the future");
                }
                var reminder = new Reminder(UUID.randomUUID().toString(), input.text(), input.localTime(), input.zone(),
                    scheduled, "telegram", "scheduled");
                execute(connection, """
                    INSERT INTO owner_reminders (id, project_id, chat_id, text, local_time, zone, due_at, status)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 'scheduled')
                    """, reminder.id(), personal.id(), owner.chatId(), reminder.text(), reminder.localTime(),
                    reminder.zone(), scheduled.toEpochMilli());
                appendEvent(connection, personal.id(), "reminder.scheduled", reminder);
                return reminder;
            });
    }

    Reminder cancelReminder(String id, String commandId) {
        return cancelReminder(id, commandId, null);
    }

    Reminder cancelReminder(String id, String commandId, Scope scope) {
        initialize();
        var personal = store.openPersonal();
        return store.command(personal.id(), commandId, "cancel_reminder", id, Reminder.class, (connection, project) -> {
            if (scope != null) {
                PersonalTools.requireGrant(connection, project, scope, PersonalTools.REMINDERS);
            }
            var existing = one(connection, """
                SELECT id, text, local_time, zone, due_at, status FROM owner_reminders WHERE id = ? AND project_id = ?
                """, OwnerChannel::readReminder, id, personal.id());
            if (existing == null) {
                throw KernelProblem.missing("Reminder");
            }
            if (!"scheduled".equals(existing.status()) && !"queued".equals(existing.status())) {
                throw KernelProblem.conflict("reminder_started", "Reminder can no longer be cancelled");
            }
            var state = one(connection, "SELECT state FROM telegram_outbox WHERE reminder_id = ?",
                row -> row.getString(1), id);
            if (state != null && !"pending".equals(state)) {
                throw KernelProblem.conflict("reminder_started", "Reminder can no longer be cancelled");
            }
            execute(connection, "DELETE FROM telegram_outbox WHERE reminder_id = ? AND state = 'pending'", id);
            setReminderState(connection, id, "cancelled");
            return new Reminder(id, existing.text(), existing.localTime(), existing.zone(), existing.scheduledAt(),
                "telegram", "cancelled");
        });
    }

    List<Reminder> reminders() {
        initialize();
        var personal = store.openPersonal();
        return store.database().read(connection -> list(connection, """
            SELECT id, text, local_time, zone, due_at, status FROM owner_reminders
            WHERE project_id = ? ORDER BY due_at, rowid
            """, OwnerChannel::readReminder, personal.id()));
    }

    void publishReminders() {
        initialize();
        store.database().write(connection -> {
            var due = list(connection, """
                SELECT id, chat_id, text FROM owner_reminders WHERE status = 'scheduled' AND due_at <= ?
                ORDER BY due_at, rowid LIMIT 20
                """, row -> new PendingReminder(row.getString(1), row.getLong(2), row.getString(3)), clock.millis());
            for (var reminder : due) {
                enqueue(connection, "reminder:" + reminder.id(), reminder.chatId(), new Notice(reminder.text(), null), reminder.id());
                setReminderState(connection, reminder.id(), "queued");
            }
            return null;
        });
    }

    void publishCompletedTransfers() {
        initialize();
        var owner = owner();
        if (owner == null) {
            return;
        }
        var personal = store.openPersonal();
        store.database().write(connection -> {
            if (!KernelRouting.hasTable(connection, "project_transfers")) {
                return null;
            }
            var results = list(connection, """
                SELECT t.target_project_id, t.task_id, b.run_id, b.target_agent_id, json_extract(b.content, '$.result')
                FROM project_transfers t
                JOIN active_projects p ON p.id=t.target_project_id
                JOIN board_tasks b ON b.project_id = t.target_project_id AND b.id = t.task_id
                WHERE t.source_project_id = ? AND b.status = 'completed'
                AND NOT EXISTS (SELECT 1 FROM telegram_outbox o WHERE o.source_key = 'task:' || t.task_id)
                LIMIT 20
                """, row -> new Transfer(row.getString(1), row.getString(3), row.getString(2),
                    row.getString(4), "completed", row.getString(5)), personal.id());
            for (var transfer : results) {
                enqueue(connection, "task:" + transfer.taskId(), owner.chatId(), statusNotice(transfer), null);
            }
            return null;
        });
    }

    static boolean sendingProjectNotice(Connection c, String projectId) throws SQLException {
        return KernelRouting.hasTable(c, "telegram_outbox") && KernelRouting.hasTable(c, "project_transfers")
            && KernelDatabase.hasColumn(c, "telegram_outbox", "delivery_worker") && one(c, """
                SELECT 1 FROM project_transfers t JOIN telegram_outbox o ON t.task_id=o.task_id
                WHERE t.target_project_id=? AND o.state='sending' AND o.delivery_worker=? LIMIT 1
                """, row -> true, projectId, DELIVERY_WORKER) != null;
    }

    Delivery reserveDelivery() {
        initialize();
        return store.database().write(connection -> {
            String visible = KernelRouting.hasTable(connection, "project_transfers") ? """
                AND NOT EXISTS (SELECT 1 FROM detached_projects d JOIN project_transfers t
                    ON t.target_project_id=d.project_id WHERE t.task_id=o.task_id)
                """ : "";
            var delivery = one(connection, "SELECT id, chat_id, text FROM telegram_outbox o WHERE state='pending' "
                + visible + " ORDER BY id LIMIT 1", row -> new Delivery(row.getLong(1), row.getLong(2), row.getString(3)));
            if (delivery != null) {
                execute(connection, "UPDATE telegram_outbox SET state = 'sending', delivery_worker=? WHERE id = ?", DELIVERY_WORKER, delivery.id());
            }
            return delivery;
        });
    }

    void sent(long id, long telegramMessageId) {
        deliveryState(id, "sent", telegramMessageId);
    }

    void failed(long id, boolean knownNotSent) {
        deliveryState(id, knownNotSent ? "pending" : "outcome_unknown", null);
    }

    void recoverDeliveries() {
        initialize();
        store.database().write(connection -> {
            var sending = list(connection, "SELECT id, reminder_id FROM telegram_outbox WHERE state = 'sending'",
                row -> new Reserved(row.getLong(1), row.getString(2)));
            for (var reserved : sending) {
                execute(connection, "UPDATE telegram_outbox SET state = 'outcome_unknown' WHERE id = ?", reserved.id());
                if (reserved.reminderId() != null) {
                    setReminderState(connection, reserved.reminderId(), "outcome_unknown");
                }
            }
            return null;
        });
    }

    private void deliveryState(long id, String next, Long telegramMessageId) {
        store.database().write(connection -> {
            var current = one(connection, "SELECT id, reminder_id FROM telegram_outbox WHERE id = ? AND state = 'sending'",
                row -> new Reserved(row.getLong(1), row.getString(2)), id);
            if (current != null) {
                execute(connection, "UPDATE telegram_outbox SET state = ?, telegram_message_id = ? WHERE id = ?",
                    next, telegramMessageId, id);
                if (current.reminderId() != null && !"pending".equals(next)) {
                    setReminderState(connection, current.reminderId(), "sent".equals(next) ? "delivered" : next);
                }
            }
            return null;
        });
    }

    private static void setReminderState(Connection connection, String id, String status) throws SQLException {
        execute(connection, "UPDATE owner_reminders SET status = ? WHERE id = ?", status, id);
        var project = one(connection, "SELECT project_id FROM owner_reminders WHERE id = ?", row -> row.getString(1), id);
        appendEvent(connection, project, "reminder." + status, java.util.Map.of("id", id, "status", status));
    }

    private static Reminder readReminder(java.sql.ResultSet row) throws SQLException {
        return new Reminder(row.getString(1), row.getString(2), row.getString(3), row.getString(4),
            Instant.ofEpochMilli(row.getLong(5)), "telegram", row.getString(6));
    }

    private static Instant scheduledAt(String candidate, String zoneName) {
        requireText(candidate, "Local time is required");
        requireText(zoneName, "Time zone is required");
        try {
            var time = LocalDateTime.parse(candidate);
            var zone = ZoneId.of(zoneName);
            var offsets = zone.getRules().getValidOffsets(time);
            if (offsets.size() != 1) {
                throw KernelProblem.invalid("Local time must have exactly one valid time-zone offset");
            }
            return time.toInstant(offsets.getFirst());
        } catch (DateTimeException exception) {
            throw KernelProblem.invalid("Invalid local time or time zone");
        }
    }

    private void record(Incoming incoming, String updateKey, Notice notice, long now) {
        store.database().write(connection -> {
            if (received(connection, incoming.updateId())) return null;
            record(connection, incoming.updateId(), now);
            if (notice != null) {
                execute(connection, "UPDATE telegram_outbox SET text=?,state='pending' WHERE source_key=? AND state='processing'",
                    notice.text(), "tg:" + updateKey);
                enqueue(connection, "tg:" + updateKey, incoming.chatId(), notice, null);
            }
            return null;
        });
    }

    private static void record(Connection connection, long update, long now) throws SQLException {
        execute(connection, "INSERT OR IGNORE INTO telegram_receipts (update_id, received_at) VALUES (?, ?)", update, now);
    }

    private static boolean received(Connection connection, long update) throws SQLException {
        return one(connection, "SELECT 1 FROM telegram_receipts WHERE update_id = ?", row -> row.getInt(1), update) != null;
    }

    private static Owner owner(Connection connection) throws SQLException {
        return one(connection, "SELECT chat_id, user_id FROM telegram_owner WHERE slot = 1 AND chat_id IS NOT NULL",
            row -> new Owner(row.getLong(1), row.getLong(2)));
    }

    private static void enqueue(Connection connection, String key, long chat, Notice notice, String reminder)
        throws SQLException {
        execute(connection, """
            INSERT OR IGNORE INTO telegram_outbox (source_key, chat_id, text, task_id, reminder_id, state)
            VALUES (?, ?, ?, ?, ?, 'pending')
            """, key, chat, notice.text(), notice.taskId(), reminder);
    }

    private static byte[] digest(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static void forgetConversation(Connection c, String projectId, String sessionId) throws SQLException {
        if (!KernelRouting.hasTable(c, "telegram_outbox")) return;
        migrateConversationOutbox(c);
        if (one(c, """
            SELECT 1 FROM telegram_outbox WHERE source_project_id=? AND source_session_id=?
                AND state='sending' AND delivery_worker=?
            """, r -> true, projectId, sessionId, DELIVERY_WORKER) != null) {
            throw KernelProblem.conflict("session_busy", "Дождитесь завершения отправки ответа в Telegram.");
        }
        execute(c, """
            UPDATE commands SET result='null' WHERE project_id=? AND operation='schedule_reply' AND id IN (
                SELECT 'telegram:' || substr(source_key,4) FROM telegram_outbox WHERE source_project_id=? AND source_session_id=?)
            """, projectId, projectId, sessionId);
        execute(c, """
            INSERT OR IGNORE INTO telegram_receipts(update_id,received_at)
            SELECT CAST(substr(source_key,4) AS INTEGER), ? FROM telegram_outbox
            WHERE source_project_id=? AND source_session_id=? AND state='processing'
            """, System.currentTimeMillis(), projectId, sessionId);
        execute(c, "DELETE FROM telegram_outbox WHERE source_project_id=? AND source_session_id=?", projectId, sessionId);
    }

    private static void migrateConversationOutbox(Connection c) throws SQLException {
        if (KernelDatabase.hasColumn(c, "telegram_outbox", "source_session_id")) return;
        execute(c, "ALTER TABLE telegram_outbox ADD COLUMN source_project_id TEXT");
        execute(c, "ALTER TABLE telegram_outbox ADD COLUMN source_session_id TEXT");
        execute(c, "ALTER TABLE telegram_outbox ADD COLUMN delivery_worker TEXT");
        execute(c, "CREATE INDEX telegram_conversation_outbox ON telegram_outbox(source_project_id,source_session_id)");
        if (KernelRouting.hasTable(c, "session_turns")) {
            execute(c, """
                UPDATE telegram_outbox AS o SET source_project_id=t.project_id, source_session_id=t.session_id
                FROM session_turns t JOIN projects p ON p.id=t.project_id AND p.kind='personal'
                JOIN sessions s ON s.project_id=p.id AND s.id=t.session_id AND s.run_id IS NULL
                WHERE o.source_key='tg:' || substr(t.command_id,10) AND t.command_id LIKE 'telegram:%'
                    AND o.task_id IS NULL AND o.reminder_id IS NULL
                """);
        }
        execute(c, """
            UPDATE telegram_outbox AS o SET source_project_id=m.project_id, source_session_id=m.session_id
            FROM commands cmd JOIN projects p ON p.id=cmd.project_id AND p.kind='personal'
            JOIN messages m ON m.project_id=p.id AND json_extract(m.content,'$.id')=json_extract(cmd.result,'$.id')
            JOIN sessions s ON s.project_id=p.id AND s.id=m.session_id AND s.run_id IS NULL
            WHERE cmd.operation='append_message' AND cmd.id LIKE 'telegram:%'
               AND o.source_key='tg:' || substr(cmd.id,10) AND o.task_id IS NULL AND o.reminder_id IS NULL
            """);
        // Schedule commands used to cache just an answer. Require the exact input fingerprint,
        // its adjacent assistant answer, and a single matching personal conversation.
        var candidates = list(c, """
            SELECT cmd.project_id, cmd.id, cmd.fingerprint, a.session_id, json_extract(u.content,'$.text')
            FROM commands cmd JOIN projects p ON p.id=cmd.project_id AND p.kind='personal'
            JOIN messages a ON a.project_id=p.id AND json_extract(a.content,'$.role')='assistant'
                AND json_extract(a.content,'$.text')=json_extract(cmd.result,'$')
            JOIN sessions s ON s.project_id=a.project_id AND s.id=a.session_id AND s.run_id IS NULL
            JOIN messages u ON u.sequence=a.sequence-1 AND u.project_id=a.project_id AND u.session_id=a.session_id
                AND json_extract(u.content,'$.role')='user'
            WHERE cmd.operation='schedule_reply' AND cmd.id LIKE 'telegram:%'
            """, r -> new LegacySchedule(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5)));
        var matches = candidates.stream().filter(row -> row.fingerprint().equals(KernelStore.fingerprint(row.prompt())))
            .collect(java.util.stream.Collectors.groupingBy(LegacySchedule::command));
        for (var group : matches.values()) {
            var row = group.getFirst();
            if (group.stream().anyMatch(other -> !other.session().equals(row.session()))) continue;
            String key = "tg:" + row.command().substring("telegram:".length());
            execute(c, """
                INSERT OR IGNORE INTO telegram_outbox(source_key,chat_id,text,state,source_project_id,source_session_id)
                SELECT ?,chat_id,'','processing',?,? FROM telegram_owner WHERE slot=1 AND chat_id IS NOT NULL
                """, key, row.project(), row.session());
            execute(c, """
                UPDATE telegram_outbox SET source_project_id=?,source_session_id=?
                WHERE source_key=? AND task_id IS NULL AND reminder_id IS NULL
                """, row.project(), row.session(), key);
        }
    }

    private record LegacySchedule(String project,String command,String fingerprint,String session,String prompt) {}

    private void initialize() {
        if (!initialized) {
            initializeOnce();
        }
    }

    private synchronized void initializeOnce() {
        if (initialized) {
            return;
        }
        store.database().write(connection -> {
            execute(connection, """
                CREATE TABLE IF NOT EXISTS telegram_bot (
                    slot INTEGER PRIMARY KEY CHECK (slot = 1), id INTEGER NOT NULL, username TEXT, sealed_token BLOB
                )
                """);
            execute(connection, """
                CREATE TABLE IF NOT EXISTS telegram_owner (
                    slot INTEGER PRIMARY KEY CHECK (slot = 1), chat_id INTEGER, user_id INTEGER,
                    bind_hash BLOB, bind_expires INTEGER
                )
                """);
            execute(connection, """
                CREATE TABLE IF NOT EXISTS telegram_receipts (
                    sequence INTEGER PRIMARY KEY, update_id INTEGER NOT NULL UNIQUE, received_at INTEGER NOT NULL
                )
                """);
            execute(connection, """
                CREATE TABLE IF NOT EXISTS telegram_outbox (
                    id INTEGER PRIMARY KEY, source_key TEXT NOT NULL UNIQUE, chat_id INTEGER NOT NULL,
                    text TEXT NOT NULL, task_id TEXT, reminder_id TEXT, state TEXT NOT NULL, telegram_message_id INTEGER
                )
                """);
            if (!KernelDatabase.hasColumn(connection, "telegram_bot", "generation")) {
                execute(connection, "ALTER TABLE telegram_bot ADD COLUMN generation INTEGER NOT NULL DEFAULT 0");
            }
            if (!KernelDatabase.hasColumn(connection, "telegram_owner", "bound_at")) {
                execute(connection, "ALTER TABLE telegram_owner ADD COLUMN bound_at INTEGER");
            }
            migrateConversationOutbox(connection);
            execute(connection, """
                CREATE INDEX IF NOT EXISTS telegram_reply_route ON telegram_outbox(chat_id, telegram_message_id)
                """);
            execute(connection, """
                CREATE TABLE IF NOT EXISTS owner_reminders (
                    id TEXT PRIMARY KEY NOT NULL, project_id TEXT NOT NULL REFERENCES projects(id), chat_id INTEGER NOT NULL,
                    text TEXT NOT NULL, local_time TEXT NOT NULL, zone TEXT NOT NULL, due_at INTEGER NOT NULL, status TEXT NOT NULL
                )
                """);
            execute(connection, "CREATE INDEX IF NOT EXISTS due_owner_reminders ON owner_reminders(status, due_at)");
            return null;
        });
        initialized = true;
    }

    record Binding(String code, Instant expiresAt) {}
    record Owner(long chatId, long userId) {}
    record Incoming(long updateId, long chatId, long userId, Long replyMessageId, String text,
                    boolean privateChat) {}
    record Delivery(long id, long chatId, String text) {}
    record NewReminder(String commandId, String text, String localTime, String zone) {}
    record Reminder(String id, String text, String localTime, String zone, Instant scheduledAt, String channel, String status) {}
    private record Challenge(byte[] digest, long expiresAt) {}
    private record Notice(String text, String taskId) {}
    private record PendingReminder(String id, long chatId, String text) {}
    private record Reserved(long id, String reminderId) {}

    @FunctionalInterface
    interface PersonalReply {
        String respond(Project personal, String commandId, String text);
    }
}
