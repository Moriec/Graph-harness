package dev.graphharness.kernel;

import dev.graphharness.kernel.KernelModels.Project;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.Map;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Component
final class TelegramRuntime {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(TelegramRuntime.class);
    private static final JsonMapper JSON = new JsonMapper();
    private final OwnerChannel channel;
    private final ScheduleLookup schedule;
    private final String tokenFile;
    private final String localToken;
    private final boolean hostUsesModel;
    private final TelegramTokenCipher cipher;
    private final TelegramApi.Factory apiFactory;
    private final String databaseFile;
    private FileChannel workerLock;
    private TelegramApi telegram;
    private HttpClient loopback;
    private Thread polling;
    private Thread delivery;
    private int port;
    private volatile String botUsername;
    private boolean useModel;
    private volatile boolean authenticated;
    private final Object authenticationLock = new Object();
    private boolean recoverOnFirstAuthentication;
    private final ReentrantReadWriteLock exchanges = new ReentrantReadWriteLock();
    private PendingReplacement replacement;

    record Replacement(String confirmationId, String botUsername) {}
    private record PendingReplacement(Replacement preview, long previousBot, byte[] sealedToken, Instant expiresAt) {}
    private record VerifiedBot(TelegramApi api, String username, byte[] sealedToken) {}

    TelegramRuntime(OwnerChannel channel, ScheduleLookup schedule, TelegramTokenCipher cipher, TelegramApi.Factory apiFactory,
                    @Value("${HARNESS_TELEGRAM_TOKEN_FILE:}") String tokenFile,
                    @Value("${HARNESS_KERNEL_DB_FILE:}") String databaseFile,
                    @Value("${harness.api.token}") String localToken,
                    @Value("${HARNESS_TELEGRAM_RUN_TURNS:false}") boolean hostUsesModel) {
        this.channel = channel;
        this.schedule = schedule;
        this.cipher = cipher;
        this.apiFactory = apiFactory;
        this.tokenFile = tokenFile;
        this.databaseFile = databaseFile;
        this.localToken = localToken;
        this.hostUsesModel = hostUsesModel;
    }

    record Status(boolean bound, boolean configured, String botUsername, boolean modelReplies, boolean managedExternally) {}

    synchronized Status status() {
        String name = botUsername;
        if (name == null) {
            var stored = channel.bot();
            if (stored != null) name = stored.username();
        }
        return new Status(channel.owner() != null, authenticated, name, authenticated && useModel, !tokenFile.isBlank());
    }

    @EventListener
    synchronized void start(ApplicationReadyEvent event) {
        port = event.getApplicationContext().getEnvironment().getRequiredProperty("local.server.port", Integer.class);
        if (databaseFile.isBlank()) return;
        try {
            var stored = channel.bot();
            if (!tokenFile.isBlank()) {
                String token = Files.readString(Path.of(tokenFile)).strip();
                tryStart(token, stored, true);
            } else if (stored != null && stored.sealedToken() != null) {
                tryStart(cipher.openTelegramToken(stored.sealedToken()), stored, false);
            }
        } catch (IOException | GeneralSecurityException | IllegalArgumentException | KernelProblem failure) {
            LOG.warn("Telegram channel configuration is unavailable");
        }
    }

    private void tryStart(String token, OwnerChannel.Bot stored, boolean external) {
        var candidate = apiFactory.open(token);
        try {
            acquireWorkerLock();
            if (stored != null && stored.id() != candidate.botId()) {
                throw KernelProblem.conflict("telegram_bot_mismatch", "К этому профилю уже подключён другой бот.");
            }
            startWorkers(candidate, null, !external || hostUsesModel);
        } finally {
            if (telegram != candidate) candidate.close();
            if (telegram == null) releaseWorkerLock();
        }
    }

    synchronized Status configure(String token) {
        var verified = verify(token);
        var candidate = verified.api();
        try {
            acquireWorkerLock();
            channel.configureBot(candidate.botId(), verified.username(), verified.sealedToken(), false);
            replacement = null;
            if (telegram == null) {
                startWorkers(candidate, verified.username(), true);
            } else {
                // In-flight polling, model turns and sends finish normally with the same bot identity.
                telegram.useCredential(candidate);
                confirmAuthentication(verified.username());
            }
            return status();
        } finally {
            if (candidate != telegram) candidate.close();
            if (telegram == null) releaseWorkerLock();
        }
    }

    synchronized Replacement previewReplacement(String token) {
        replacement = null;
        var verified = verify(token);
        try (var candidate = verified.api()) {
            var previous = channel.bot();
            if (previous == null || candidate.botId() == previous.id()) {
                throw KernelProblem.conflict("telegram_replacement_invalid", "Для этого бота используйте сохранение токена.");
            }
            var preview = new Replacement(UUID.randomUUID().toString(), verified.username());
            replacement = new PendingReplacement(preview, previous.id(), verified.sealedToken(), Instant.now().plus(Duration.ofMinutes(5)));
            return preview;
        }
    }

    synchronized Status confirmReplacement(String id) {
        requireWritable();
        var pending = replacement;
        if (pending == null || !pending.preview().confirmationId().equals(id) || !Instant.now().isBefore(pending.expiresAt())) {
            throw KernelProblem.conflict("telegram_replacement_stale", "Подтверждение устарело. Проверьте нового бота ещё раз.");
        }
        VerifiedBot verified;
        try {
            // A revoked credential must not disconnect the working bot.
            verified = verify(cipher.openTelegramToken(pending.sealedToken()));
        } catch (GeneralSecurityException failure) {
            throw storageUnavailable();
        }
        var candidate = verified.api();
        try {
            if (!verified.username().equals(pending.preview().botUsername())) {
                throw KernelProblem.conflict("telegram_replacement_stale", "Имя бота изменилось. Проверьте нового бота ещё раз.");
            }
            acquireWorkerLock();
            var switching = exchanges.writeLock();
            try {
                if (!switching.tryLock(250, TimeUnit.MILLISECONDS)) {
                    throw KernelProblem.conflict("telegram_replacement_busy", "Служба получает или отправляет сообщение. Повторите смену бота.");
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw unavailable("Смена бота прервана.");
            }
            try {
                channel.replaceBot(pending.previousBot(), candidate.botId(), verified.username(), verified.sealedToken());
                stopWorkers();
                startWorkers(candidate, verified.username(), true);
                replacement = null;
                return status();
            } finally {
                switching.unlock();
            }
        } finally {
            if (candidate != telegram) candidate.close();
            if (telegram == null) releaseWorkerLock();
        }
    }

    private void requireWritable() {
        if (!tokenFile.isBlank()) throw KernelProblem.conflict("telegram_managed_externally", "Токен задан в настройках службы.");
        if (port == 0) throw unavailable("Служба ещё не готова.");
    }

    private VerifiedBot verify(String token) {
        requireWritable();
        String credential = token == null ? "" : token.strip();
        TelegramApi candidate;
        try {
            candidate = apiFactory.open(credential);
        } catch (IllegalArgumentException invalid) {
            throw KernelProblem.invalid("Проверьте токен бота Telegram.");
        }
        boolean verified = false;
        try {
            var result = new VerifiedBot(candidate, candidate.username(), cipher.sealTelegramToken(credential));
            verified = true;
            return result;
        } catch (TelegramApi.Failure failure) {
            if (failure.rejected) throw KernelProblem.invalid("Telegram отклонил токен бота.");
            throw unavailable("Не удалось проверить бота в Telegram. Повторите попытку позже.");
        } catch (GeneralSecurityException failure) {
            throw storageUnavailable();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw unavailable("Проверка Telegram прервана.");
        } finally {
            if (!verified) candidate.close();
        }
    }

    private static KernelProblem storageUnavailable() {
        return new KernelProblem(HttpStatus.SERVICE_UNAVAILABLE, "telegram_storage_unavailable",
            "Защищённое хранилище токена Telegram недоступно.");
    }

    private static KernelProblem unavailable(String message) {
        return new KernelProblem(HttpStatus.SERVICE_UNAVAILABLE, "telegram_unavailable", message);
    }

    private void acquireWorkerLock() {
        if (workerLock != null) return;
        if (databaseFile.isBlank()) throw unavailable("Хранилище профиля недоступно.");
        try {
            Path db = Path.of(databaseFile).toRealPath();
            var lock = FileChannel.open(db.resolveSibling(db.getFileName() + ".telegram.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try {
                if (lock.tryLock() == null) throw new OverlappingFileLockException();
                workerLock = lock;
            } finally {
                if (workerLock == null) lock.close();
            }
        } catch (OverlappingFileLockException busy) {
            throw KernelProblem.conflict("telegram_busy", "Telegram уже обслуживается другим процессом этого профиля.");
        } catch (IOException failure) {
            throw unavailable("Не удалось открыть хранилище Telegram.");
        }
    }

    private void releaseWorkerLock() {
        if (workerLock == null) return;
        try {
            workerLock.close();
        } catch (IOException failure) {
            LOG.warn("Could not release Telegram channel lock");
        } finally {
            workerLock = null;
        }
    }

    private void startWorkers(TelegramApi candidate, String username, boolean model) {
        // Called with a verified username on PUT. Recovery from disk verifies asynchronously.
        recoverOnFirstAuthentication = true;
        if (username != null) confirmAuthentication(username);
        useModel = model;
        if (model) loopback = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        telegram = candidate;
        polling = Thread.ofVirtual().name("telegram-updates").start(() -> poll(port));
        delivery = Thread.ofVirtual().name("telegram-outbox").start(this::deliver);
    }

    private void confirmAuthentication(String username) {
        synchronized (authenticationLock) {
            if (recoverOnFirstAuthentication) {
                channel.recoverDeliveries();
                recoverOnFirstAuthentication = false;
            }
            botUsername = username;
            authenticated = true;
        }
    }

    private void poll(int port) {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    if (!authenticated) {
                        String username = telegram.username();
                        channel.configureBot(telegram.botId(), username, null, !tokenFile.isBlank());
                        confirmAuthentication(username);
                    }
                    for (var update : telegram.updates(channel.offset())) {
                        if (Thread.currentThread().isInterrupted()) return;
                        exchanges.readLock().lockInterruptibly();
                        try {
                            channel.receive(update, (project, command, text) -> {
                                if ("/schedule".equalsIgnoreCase(text.strip())
                                        || !useModel && ScheduleLookup.handles(text)) {
                                    return schedule.reply(project, command, text);
                                }
                                return useModel ? modelReply(port, project, command, text) : null;
                            });
                        } finally {
                            exchanges.readLock().unlock();
                        }
                    }
                } catch (TelegramApi.Failure failure) {
                    if (failure.rejected) authenticated = false;
                    LOG.warn("Telegram updates are temporarily unavailable");
                    Thread.sleep(Duration.ofSeconds(Math.max(2, failure.retrySeconds())));
                } catch (KernelProblem failure) {
                    LOG.warn("Telegram update could not be stored");
                    Thread.sleep(Duration.ofSeconds(2));
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    private void deliver() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    if (!authenticated) {
                        Thread.sleep(250);
                        continue;
                    }
                    long delay;
                    exchanges.readLock().lockInterruptibly();
                    try {
                        delay = deliverNext();
                    } finally {
                        exchanges.readLock().unlock();
                    }
                    if (delay > 0) Thread.sleep(delay);
                } catch (KernelProblem failure) {
                    // A send with a lost local acknowledgement remains reserved until restart reconciliation.
                    LOG.warn("Telegram delivery state could not be saved");
                    Thread.sleep(Duration.ofSeconds(2));
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    private long deliverNext() throws InterruptedException {
        channel.publishReminders();
        channel.publishCompletedTransfers();
        var next = channel.reserveDelivery();
        if (next == null) return 500;
        try {
            channel.sent(next.id(), telegram.send(next.chatId(), next.text()));
            return 0;
        } catch (TelegramApi.Failure failure) {
            if (failure.rejected) authenticated = false;
            channel.failed(next.id(), failure.rejected || failure.retrySeconds() > 0);
            return Duration.ofSeconds(Math.max(1, failure.retrySeconds())).toMillis();
        }
    }

    private String modelReply(int port, Project project, String command, String text) {
        var url = URI.create("http://127.0.0.1:" + port + "/api/v1/kernel/projects/" + project.id() + "/sessions/"
            + project.personalSessionId() + "/turns");
        var request = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(95))
            .header("Authorization", "Bearer " + localToken).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("commandId", command, "text", text))))
            .build();
        try {
            var result = loopback.send(request, HttpResponse.BodyHandlers.ofString());
            if (result.statusCode() == 404) {
                return null;
            }
            if (result.statusCode() == 200) {
                var body = JSON.readTree(result.body());
                String reply = body.path("text").asString(null);
                return reply == null || reply.isBlank() ? "Состояние личной сессии: " + body.path("state").asString("unknown") : reply;
            }
        } catch (IOException | JacksonException failure) {
            return "Ответ модели пока не подтверждён. История доступна в личной сессии.";
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            return "Ответ модели пока не подтверждён. История доступна в личной сессии.";
        }
        return "Ответ модели недоступен. Проверьте личную сессию.";
    }

    @PreDestroy
    synchronized void close() {
        stopWorkers();
        releaseWorkerLock();
        port = 0;
    }

    private void stopWorkers() {
        if (telegram == null) return;
        polling.interrupt();
        delivery.interrupt();
        telegram.close();
        if (loopback != null) loopback.shutdownNow();
        boolean interrupted = false;
        for (Thread worker : new Thread[]{polling, delivery}) {
            while (worker.isAlive()) {
                try {
                    worker.join();
                } catch (InterruptedException stopped) {
                    interrupted = true;
                }
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        telegram = null;
        authenticated = false;
        loopback = null;
        botUsername = null;
    }
}
